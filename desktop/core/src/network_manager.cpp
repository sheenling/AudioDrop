/*
   Copyright 2022-2024 mkckr0 <https://github.com/mkckr0>

   Licensed under the Apache License, Version 2.0 (the "License");
   you may not use this file except in compliance with the License.
   You may obtain a copy of the License at

       http://www.apache.org/licenses/LICENSE-2.0

   Unless required by applicable law or agreed to in writing, software
   distributed under the License is distributed on an "AS IS" BASIS,
   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
   See the License for the specific language governing permissions and
   limitations under the License.
*/

#include "network_manager.hpp"
#include "formatter.hpp"
#include "audio_manager.hpp"

#include <list>
#include <ranges>
#include <coroutine>
#include <sstream>

#ifdef _WINDOWS
#include <iphlpapi.h>
#include <mstcpip.h>
#include <winsock2.h>
#include <ws2tcpip.h>
#pragma comment(lib, "Ws2_32.lib")
#pragma comment(lib, "Iphlpapi.lib")
#endif // _WINDOWS

#ifdef linux
#include <sys/types.h>
#include <ifaddrs.h>
#endif

#include <spdlog/spdlog.h>
#include <fmt/ranges.h>

namespace ip = asio::ip;
using namespace std::chrono_literals;

#ifdef _WINDOWS
/**
 * Stop Windows from reporting ICMP port-unreachable as WSAECONNRESET on the next receive.
 *
 * This socket both receives registrations and sends media. A phone that goes away closes its UDP
 * socket, the next media datagram comes back as an ICMP port-unreachable, and the following
 * receive would fail with WSAECONNRESET — which used to end the registration coroutine, leaving
 * every future connection silent until the server restarted. We never act on that error, so
 * turning off the reporting is the documented fix (SIO_UDP_CONNRESET, Winsock IOCTL reference).
 */
template <typename Socket>
static void disable_udp_connreset(Socket& socket)
{
    BOOL report = FALSE;
    DWORD bytes = 0;
    if (::WSAIoctl((SOCKET)socket.native_handle(), SIO_UDP_CONNRESET, &report, sizeof(report),
                   nullptr, 0, &bytes, nullptr, nullptr) == SOCKET_ERROR) {
        spdlog::warn("WSAIoctl(SIO_UDP_CONNRESET) failed: {}", ::WSAGetLastError());
    }
}
#endif // _WINDOWS

network_manager::network_manager(std::shared_ptr<audio_manager>& audio_manager)
    : _audio_manager(audio_manager)
{
}

std::vector<std::string> network_manager::get_address_list()
{
    std::vector<std::string> address_list;

#ifdef _WINDOWS
    ULONG family = AF_INET;
    ULONG flags = GAA_FLAG_INCLUDE_ALL_INTERFACES;

    ULONG size = 0;
    GetAdaptersAddresses(family, flags, nullptr, nullptr, &size);
    auto pAddresses = (PIP_ADAPTER_ADDRESSES)malloc(size);

    std::vector<std::string> routed;

    // The adapter Windows itself routes internet traffic through is the only one a phone on the
    // same network can reach; host-only virtual adapters (VMware, Hyper-V, VirtualBox) have lower
    // metrics and would otherwise come first.
    DWORD best_if = 0;
    {
        sockaddr_in probe {};
        probe.sin_family = AF_INET;
        probe.sin_port = htons(53);
        inet_pton(AF_INET, "8.8.8.8", &probe.sin_addr);
        DWORD idx = 0;
        if (GetBestInterfaceEx((sockaddr*)&probe, &idx) == NO_ERROR) {
            best_if = idx;
        }
    }

    auto ret = GetAdaptersAddresses(family, flags, nullptr, pAddresses, &size);
    if (ret == ERROR_SUCCESS) {
        for (auto pCurrentAddress = pAddresses; pCurrentAddress; pCurrentAddress = pCurrentAddress->Next) {
            if (pCurrentAddress->OperStatus != IfOperStatusUp || pCurrentAddress->IfType == IF_TYPE_SOFTWARE_LOOPBACK) {
                continue;
            }

            const bool is_best = best_if != 0 && pCurrentAddress->IfIndex == best_if;

            for (auto pUnicast = pCurrentAddress->FirstUnicastAddress; pUnicast; pUnicast = pUnicast->Next) {
                auto sockaddr = (sockaddr_in*)pUnicast->Address.lpSockaddr;
                char buf[50];
                if (!inet_ntop(AF_INET, &sockaddr->sin_addr, buf, sizeof(buf))) {
                    continue;
                }
                // 169.254/16 is an APIPA address: DHCP never answered, nothing else can reach it.
                if (std::string(buf).rfind("169.254.", 0) == 0) {
                    continue;
                }
                if (is_best) {
                    routed.emplace_back(buf);
                } else {
                    address_list.emplace_back(buf);
                }
            }
        }
    }

    free(pAddresses);

    address_list.insert(address_list.begin(), routed.begin(), routed.end());
#endif

#ifdef linux
    struct ifaddrs* ifaddrs;
    if (getifaddrs(&ifaddrs) == -1) {
        return address_list;
    }

    for (auto ifa = ifaddrs; ifa; ifa = ifa->ifa_next) {
        if (!ifa->ifa_addr) {
            continue;
        }
        if (ifa->ifa_addr->sa_family != AF_INET) {
            continue;
        }
        if (ifa->ifa_flags & IFF_LOOPBACK) {
            continue;
        }
        auto sockaddr = (sockaddr_in*)ifa->ifa_addr;
        char buf[50];
        if (inet_ntop(AF_INET, &sockaddr->sin_addr, buf, sizeof(buf))) {
            address_list.emplace_back(buf);
        }
    }

    freeifaddrs(ifaddrs);
#endif

    return address_list;
}

std::string network_manager::get_default_address()
{
    return select_default_address(get_address_list());
}

std::string network_manager::select_default_address(const std::vector<std::string>& address_list)
{
    if (address_list.empty()) {
        return {};
    }

    auto is_private_address = [](const std::string& address) {
        constexpr uint32_t private_addr_list[] = {
            0x0a000000,
            0xac100000,
            0xc0a80000,
        };

        uint32_t addr;
        inet_pton(AF_INET, address.c_str(), &addr);
        addr = ntohl(addr);
        for (auto&& private_addr : private_addr_list) {
            if ((addr & private_addr) == private_addr) {
                return true;
            }
        }

        return false;
    };

    for (auto&& address : address_list) {
        if (is_private_address(address)) {
            return address;
        }
    }
    return address_list.front();
}

void network_manager::start_server(const std::string& host, uint16_t port, const audio_manager::capture_config& capture_config)
{
    _ioc = std::make_shared<asio::io_context>();
    try {
    {
        ip::tcp::endpoint endpoint { ip::make_address(host), port };

        ip::tcp::acceptor acceptor(*_ioc, endpoint.protocol());
        acceptor.set_option(ip::tcp::acceptor::reuse_address(true));
        acceptor.bind(endpoint);
        acceptor.listen();

        asio::co_spawn(*_ioc, accept_tcp_loop(std::move(acceptor)), asio::detached);

        // start tcp success
        spdlog::info("tcp listen success on {}", endpoint);
    }

    {
        ip::udp::endpoint endpoint { ip::make_address(host), port };
        _udp_server = std::make_unique<udp_socket>(*_ioc, endpoint.protocol());
        // Downlink is a continuous stream: 48 kHz stereo 16-bit is ~192 KB/s, so a 1464 B datagram
        // lasts 7.6 ms. Windows' default SO_SNDBUF (~64 KB ≈ 0.3 s) drops packets as soon as the
        // network thread is descheduled — the phone hears random clicks. 1 MB costs only memory,
        // no latency; failure to set it is non-fatal.
        {
            std::error_code ec;
            _udp_server->set_option(asio::socket_base::send_buffer_size(1024 * 1024), ec);
            if (ec) {
                spdlog::warn("udp send buffer 1 MB refused ({}), using system default", ec.message());
            }
        }
        _udp_server->bind(endpoint);
#ifdef _WINDOWS
        disable_udp_connreset(*_udp_server);
#endif
        asio::co_spawn(*_ioc, accept_udp_loop(), asio::detached);

        // start udp success
        spdlog::info("udp listen success on {}", endpoint);
    }

    // Uplink listeners. A failure here must not take down playback, so both are best-effort and
    // report through the log and the UI rather than aborting startup.
    try {
        ip::udp::endpoint up_endpoint { ip::make_address(host), (uint16_t)(port + 2) };
        _uplink_udp = std::make_unique<udp_socket>(*_ioc, up_endpoint.protocol());
        // Uplink is the phone continuously pushing PCM (same ~192 KB/s). With a small receive
        // buffer, any descheduling of the network thread makes the kernel drop datagrams —
        // choppy audio on the PC with no error on the phone. 1 MB ≈ 5 s of headroom, memory only.
        {
            std::error_code ec;
            _uplink_udp->set_option(asio::socket_base::receive_buffer_size(1024 * 1024), ec);
            if (ec) {
                spdlog::warn("uplink udp receive buffer 1 MB refused ({}), using system default", ec.message());
            }
        }
        _uplink_udp->bind(up_endpoint);
#ifdef _WINDOWS
        disable_udp_connreset(*_uplink_udp);
#endif
        asio::co_spawn(*_ioc, accept_uplink_udp_loop(), asio::detached);
        spdlog::info("uplink udp listen success on {}", up_endpoint);
    } catch (const std::exception& e) {
        _uplink_udp.reset();
        spdlog::warn("uplink udp bind failed (uplink UDP unavailable): {}", e.what());
    }

    try {
        ip::tcp::endpoint up_endpoint { ip::make_address(host), (uint16_t)(port + 2) };
        tcp_acceptor uplink_acceptor(*_ioc, up_endpoint.protocol());
        uplink_acceptor.set_option(ip::tcp::acceptor::reuse_address(true));
        uplink_acceptor.bind(up_endpoint);
        uplink_acceptor.listen();
        // Moved, not copied: the acceptor is not copyable, and the coroutine frame owns it from
        // here on (same pattern as accept_tcp_loop above).
        asio::co_spawn(*_ioc, accept_uplink_tcp_loop(std::move(uplink_acceptor)), asio::detached);
        spdlog::info("uplink tcp listen success on {}", up_endpoint);
    } catch (const std::exception& e) {
        spdlog::warn("uplink tcp listen failed (adb reverse uplink unavailable): {}", e.what());
    }

    asio::co_spawn(*_ioc, uplink_guard_loop(), asio::detached);

    // Capture starts only after both sockets are bound. Starting it first meant that a UDP bind
    // failure (port already taken by another process) left a capture thread running and the UI
    // showed "failed" while the device was still being read.
    _audio_manager->start_loopback_recording(shared_from_this(), capture_config);

    // A previous round that skipped stop_server() (exception / early return) can leave a
    // joinable thread; overwriting it would terminate in std::thread's destructor.
    if (_net_thread.joinable()) {
        _ioc->stop();
        _net_thread.join();
    }
    _net_thread = std::thread([self = shared_from_this()] {
        self->_ioc->run();
    });

    spdlog::info("server started");
    }
    catch (...) {
        _audio_manager->stop();
        if (_net_thread.joinable()) {
            _ioc->stop();
            _net_thread.join();
        }
        _udp_server.reset();
        _uplink_udp.reset();
        _ioc.reset();
        spdlog::error("server failed to start");
        throw;
    }
}

void network_manager::stop_server()
{
    if (_ioc) {
        _ioc->stop();
    }
    if (_net_thread.joinable()) {
        _net_thread.join();
    }
    _audio_manager->stop();

    // Release every renderer before the io_context goes away: their threads hold device handles,
    // and leaving one open keeps the endpoint busy for the next start.
    // close() joins renderer threads, so do it outside the lock: move out first, close one by one.
    std::vector<std::shared_ptr<uplink_peer_t>> uplinks;
    {
        std::lock_guard<std::mutex> lock(_uplink_mutex);
        uplinks.reserve(_uplink_peer_list.size());
        for (auto& [id, info] : _uplink_peer_list) {
            uplinks.push_back(info);
        }
        _uplink_peer_list.clear();
        _uplink_id_of_peer.clear();
    }
    for (auto& info : uplinks) {
        if (info->render) {
            info->render->close();
        }
    }
    _uplink_count.store(0, std::memory_order_relaxed);

    _playing_peer_list.clear();
    _peer_count.store(0, std::memory_order_relaxed);

    // The io thread is joined; no drain coroutine will pull these queues anymore. Drop the
    // state so stale socket keys don't pin memory until the next start.
    {
        std::lock_guard<std::mutex> lock(_write_states_mutex);
        for (auto& [peer, state] : _write_states) {
            std::lock_guard<std::mutex> state_lock(state->mutex);
            state->open = false;
            state->queue.clear();
        }
        _write_states.clear();
    }

    _udp_server = nullptr;
    _uplink_udp = nullptr;
    _ioc = nullptr;
    spdlog::info("server stopped");
}

void network_manager::wait_server()
{
    if (_net_thread.joinable()) {
        _net_thread.join();
    }
}

bool network_manager::is_running() const
{
    return _ioc != nullptr;
}

/**
 * `remote_endpoint()` and `shutdown()` both throw once the socket is closed, and every caller here
 * runs inside a `co_spawn(..., asio::detached)` coroutine: an escaping exception reaches
 * `io_context::run()` on the network thread, is rethrown there, and terminates the process. Two
 * coroutines (read_loop and heartbeat_loop) routinely reach teardown for the same peer, so "already
 * closed" is the normal case — the phone dropping the link must not close the whole app.
 *
 * A template because the sockets are `as_tuple`-wrapped (`as_default_on_t<basic_stream_socket>`),
 * a distinct type from `asio::ip::tcp::socket`.
 */
template <typename Socket>
static std::string endpoint_text(const Socket& peer)
{
    std::error_code ec;
    auto endpoint = peer.remote_endpoint(ec);
    if (ec) {
        return "<closed>";
    }
    std::ostringstream os;
    os << endpoint;
    return os.str();
}

asio::awaitable<void> network_manager::read_loop(std::shared_ptr<tcp_socket> peer)
{
    while (true) {
        cmd_t cmd = cmd_t::cmd_none;
        auto [ec, _] = co_await asio::async_read(*peer, asio::buffer(&cmd, sizeof(cmd)));
        if (ec) {
            close_session(peer);
            spdlog::trace("{} {}", __func__, ec);
            break;
        }

        spdlog::trace("cmd {}", (uint32_t)cmd);

        if (cmd == cmd_t::cmd_get_format) {
            // The phone can connect and ask for the format right after bind, before the capture
            // thread has negotiated one; an empty format makes it build a 0 Hz AudioTrack that
            // fails ("connected but silent"). Wait up to 3 s for the format before replying.
            for (int i = 0; i < 30 && !_audio_manager->has_format(); ++i) {
                steady_timer wait_timer(*_ioc);
                wait_timer.expires_after(100ms);
                std::error_code wait_ec;
                std::tie(wait_ec) = co_await wait_timer.async_wait();
                if (wait_ec) {
                    break;
                }
            }
            if (!_audio_manager->has_format()) {
                // Don't reply with an empty format: 0 Hz / 0 channels sends the phone into
                // "format unsupported" → failPlayback → reconnect churn. Reply cmd_error
                // (reason 3 = capture not ready) instead; the user just reconnects once the
                // format is up.
                spdlog::warn("{} no capture format yet, replying with cmd_error", __func__);
                co_await send_error(peer, 3);
                continue;
            }
            auto format = _audio_manager->get_format_binary();
            auto size = (uint32_t)format.size();
            // Queue the whole reply (cmd + length + protobuf) as one frame: a heartbeat must not slip in between.
            std::vector<uint8_t> reply(sizeof(cmd) + sizeof(size) + format.size());
            size_t off = 0;
            std::memcpy(reply.data() + off, &cmd, sizeof(cmd));
            off += sizeof(cmd);
            std::memcpy(reply.data() + off, &size, sizeof(size));
            off += sizeof(size);
            std::memcpy(reply.data() + off, format.data(), format.size());
            if (!enqueue_write(peer, std::move(reply))) {
                close_session(peer);
                break;
            }
        } else if (cmd == cmd_t::cmd_start_play) {
            int id = add_playing_peer(peer);
            if (id <= 0) {
                spdlog::error("{} id error", __func__);
                close_session(peer);
                spdlog::trace("{} {}", __func__, ec);
                break;
            }
            std::vector<uint8_t> reply(sizeof(cmd) + sizeof(id));
            std::memcpy(reply.data(), &cmd, sizeof(cmd));
            std::memcpy(reply.data() + sizeof(cmd), &id, sizeof(id));
            if (!enqueue_write(peer, std::move(reply))) {
                close_session(peer);
                break;
            }
            asio::co_spawn(*_ioc, heartbeat_loop(peer), asio::detached);
        } else if (cmd == cmd_t::cmd_play) {
            // Connection still up, just re-requesting audio; no need to resend the play id — the phone kept it.
            if (auto it = _playing_peer_list.find(peer); it != _playing_peer_list.end()) {
                it->second->playing = true;
                it->second->saw_play_cmd = true;
                it->second->last_tick = std::chrono::steady_clock::now();
            }
        } else if (cmd == cmd_t::cmd_pause) {
            // Stop pushing but keep the peer registered: heartbeats continue, so a later cmd_play needs no reconnect.
            if (auto it = _playing_peer_list.find(peer); it != _playing_peer_list.end()) {
                it->second->playing = false;
                it->second->saw_play_cmd = true;
                it->second->last_tick = std::chrono::steady_clock::now();
            }
        } else if (cmd == cmd_t::cmd_heartbeat) {
            auto it = _playing_peer_list.find(peer);
            if (it != _playing_peer_list.end()) {
                it->second->last_tick = std::chrono::steady_clock::now();
            }
        } else if (cmd == cmd_t::cmd_uplink_start) {
            // The phone reports the channel count it actually opened: mono when the device allows
            // it, stereo after the fallback. The PC has no other way to know, and guessing wrong
            // plays the stream at double speed.
            uint16_t channels = 1;
            auto [ec2, _2] = co_await asio::async_read(*peer, asio::buffer(&channels, sizeof(channels)));
            if (ec2) {
                close_session(peer);
                break;
            }

            // Which of the phone's two lanes this is: 0 = its microphone, 1 = its own output. They
            // are separate sessions on purpose — the user may route them to different devices.
            uint8_t source = 0;
            auto [ec4, _4] = co_await asio::async_read(*peer, asio::buffer(&source, sizeof(source)));
            if (ec4) {
                close_session(peer);
                break;
            }

            if (channels != 1 && channels != 2) {
                co_await send_error(peer, 2);
                continue;
            }
            if (source > 1) {
                co_await send_error(peer, 2);
                continue;
            }

            int id = add_uplink_peer(channels, source, {});
            if (id <= 0) {
                co_await send_error(peer, 2);
                continue;
            }
            {
                std::lock_guard<std::mutex> lock(_uplink_mutex);
                _uplink_id_of_peer[peer].push_back(id);
            }

            std::vector<uint8_t> reply(sizeof(cmd) + sizeof(id));
            std::memcpy(reply.data(), &cmd, sizeof(cmd));
            std::memcpy(reply.data() + sizeof(cmd), &id, sizeof(id));
            if (!enqueue_write(peer, std::move(reply))) {
                close_session(peer);
                break;
            }
            spdlog::info("{} uplink started id:{} channels:{} source:{}", __func__, id, channels, (int)source);
        } else if (cmd == cmd_t::cmd_uplink_stop) {
            // The id, not the connection, decides which lane stops: one control connection carries
            // both the microphone and the output lane, so "stop the uplink on this peer" would stop
            // whichever one happened to be registered last.
            int32_t id = 0;
            auto [ec5, _5] = co_await asio::async_read(*peer, asio::buffer(&id, sizeof(id)));
            if (ec5) {
                close_session(peer);
                break;
            }
            remove_uplink(id);
            std::vector<uint8_t> ack(sizeof(cmd));
            std::memcpy(ack.data(), &cmd, sizeof(cmd));
            if (!enqueue_write(peer, std::move(ack))) {
                close_session(peer);
                break;
            }
        } else {
            // Unknown command: answer with an error instead of hanging up. A new phone talking to
            // an old PC used to drop the whole session here, which also killed playback the user
            // was not trying to stop.
            spdlog::warn("{} unknown cmd:{} from {}", __func__, (uint32_t)cmd, endpoint_text(*peer));
            co_await send_error(peer, 0);
            continue;
        }
    }
    spdlog::trace("stop {}", __func__);
}

/**
 * Queue bytes on the peer's outbound queue, spawning the drain coroutine if needed.
 *
 * Why: read_loop and heartbeat_loop are separate coroutines writing one TCP stream; asio's
 * `async_write` is a composed operation, and two overlapping calls interleave bytes on the wire
 * (a strand serializes handlers, not whole writes). A heartbeat landing between "cmd + payload"
 * makes the phone read misaligned lengths. A single writer + queue serializes the writes.
 */
bool network_manager::enqueue_write(std::shared_ptr<tcp_socket> peer, std::vector<uint8_t> bytes)
{
    std::shared_ptr<write_state_t> state;
    {
        std::lock_guard<std::mutex> lock(_write_states_mutex);
        auto it = _write_states.find(peer);
        if (it == _write_states.end()) {
            return false;   // connection already closed (close_session removed it)
        }
        state = it->second;
    }

    bool need_drain = false;
    {
        std::lock_guard<std::mutex> lock(state->mutex);
        if (!state->open) {
            return false;
        }
        state->queue.push_back(std::move(bytes));
        if (!state->writing) {
            state->writing = true;
            need_drain = true;
        }
    }

    if (need_drain) {
        asio::co_spawn(*_ioc, drain_writes(peer), asio::detached);
    }
    return true;
}

/**
 * The single write coroutine: writes the head frame whole (`async_write` sends it as one piece),
 * takes the next; exits and resets writing once the queue empties.
 */
asio::awaitable<void> network_manager::drain_writes(std::shared_ptr<tcp_socket> peer)
{
    // Grab the state once and hold it: close_session may erase the map entry mid-flight, and
    // open / writing still need to be touched, so key lookup alone is not enough.
    std::shared_ptr<write_state_t> state;
    {
        std::lock_guard<std::mutex> lock(_write_states_mutex);
        auto it = _write_states.find(peer);
        if (it == _write_states.end()) {
            co_return;
        }
        state = it->second;
    }

    while (true) {
        std::vector<uint8_t> chunk;
        {
            std::lock_guard<std::mutex> lock(state->mutex);
            if (!state->open || state->queue.empty()) {
                state->writing = false;
                co_return;
            }
            chunk = std::move(state->queue.front());
            state->queue.pop_front();
        }

        auto [ec, _] = co_await asio::async_write(*peer, asio::buffer(chunk));
        if (ec) {
            // Write failed: the connection is dead. Clear the queue and reset the flag; close_session cleans up.
            std::lock_guard<std::mutex> lock(state->mutex);
            state->queue.clear();
            state->open = false;
            state->writing = false;
            spdlog::trace("{} {}", __func__, ec);
            co_return;
        }
    }
}

/**
 * Writes cmd_error + reason. Goes through the queue to avoid interleaving with heartbeat writes.
 * Callers `continue` the read loop: an unsupported request must not cost the user their audio
 * session.
 */
asio::awaitable<void> network_manager::send_error(std::shared_ptr<tcp_socket> peer, uint32_t reason)
{
    uint32_t err = static_cast<uint32_t>(cmd_t::cmd_error);
    std::vector<uint8_t> bytes(sizeof(err) + sizeof(reason));
    std::memcpy(bytes.data(), &err, sizeof(err));
    std::memcpy(bytes.data() + sizeof(err), &reason, sizeof(reason));
    enqueue_write(peer, std::move(bytes));
    co_return;
}

asio::awaitable<void> network_manager::heartbeat_loop(std::shared_ptr<tcp_socket> peer)
{
    std::error_code ec;
    size_t _;

    steady_timer timer(*_ioc);
    while (true) {
        timer.expires_after(3s);
        std::tie(ec) = co_await timer.async_wait();
        if (ec) {
            break;
        }

        if (!peer->is_open()) {
            break;
        }

        auto it = _playing_peer_list.find(peer);
        if (it == _playing_peer_list.end()) {
            spdlog::trace("{} it == _playing_peer_list.end()", __func__);
            close_session(peer);
            break;
        }
        if (std::chrono::steady_clock::now() - it->second->last_tick > _heartbeat_timeout) {
            spdlog::info("{} timeout", endpoint_text(*peer));
            close_session(peer);
            break;
        }

        // Heartbeats go through the queue too: a direct write would interleave with read_loop replies on the same socket (see write_state_t).
        auto cmd = cmd_t::cmd_heartbeat;
        std::vector<uint8_t> beat(sizeof(cmd));
        std::memcpy(beat.data(), &cmd, sizeof(cmd));
        if (!enqueue_write(peer, std::move(beat))) {
            close_session(peer);
            break;
        }
    }
    spdlog::trace("stop {}", __func__);
}

asio::awaitable<void> network_manager::accept_tcp_loop(tcp_acceptor acceptor)
{
    while (true) {
        auto peer = std::make_shared<tcp_socket>(acceptor.get_executor());
        auto [ec] = co_await acceptor.async_accept(*peer);
        if (ec) {
            spdlog::error("{} {}", __func__, ec);
            co_return;
        }

        spdlog::info("accept {}", endpoint_text(*peer));

        // No-Delay
        peer->set_option(ip::tcp::no_delay(true), ec);
        if (ec) {
            spdlog::info("{} {}", __func__, ec);
        }

        // Write state is created with the connection, before any command: the first handshake
        // reply (cmd_get_format) must already be queueable, or it gets dropped and the phone
        // sees "connect then instantly disconnect".
        {
            auto state = std::make_shared<write_state_t>();
            std::lock_guard<std::mutex> lock(_write_states_mutex);
            _write_states[peer] = std::move(state);
        }

        asio::co_spawn(acceptor.get_executor(), read_loop(peer), asio::detached);
    }
}

asio::awaitable<void> network_manager::accept_udp_loop()
{
    while (true) {
        int id = 0;
        ip::udp::endpoint udp_peer;
        auto [ec, _] = co_await _udp_server->async_receive_from(asio::buffer(&id, sizeof(id)), udp_peer);
        if (ec) {
            if (ec == asio::error::operation_aborted || ec == asio::error::bad_descriptor) {
                co_return;
            }
            // Never let one transient receive error end this coroutine: it is the only way a
            // phone's media endpoint is ever learned, so dying here silences every reconnect
            // while is_running() stays true.
            spdlog::warn("{} {} (continuing)", __func__, ec);
            continue;
        }

        fill_udp_peer(id, udp_peer);
    }
}

/**
 * Closing a peer must never throw: every caller runs in a detached coroutine, where an exception
 * terminates the process. Both operations take an error_code overload for exactly this reason.
 */
auto network_manager::close_session(std::shared_ptr<tcp_socket>& peer) -> playing_peer_list_t::iterator
{
    std::error_code ec;
    spdlog::info("close {}", endpoint_text(*peer));
    // A dropped control connection also owns an uplink (if any). Both removals are idempotent, and
    // read_loop / heartbeat_loop routinely both land here for the same peer.
    remove_uplink_by_peer(peer);
    auto it = remove_playing_peer(peer);

    // Close the outbound queue before the socket: a drain coroutine still in flight sees
    // open == false and exits instead of writing to a destroyed socket.
    {
        std::lock_guard<std::mutex> lock(_write_states_mutex);
        if (auto ws = _write_states.find(peer); ws != _write_states.end()) {
            {
                std::lock_guard<std::mutex> state_lock(ws->second->mutex);
                ws->second->open = false;
                ws->second->queue.clear();
            }
            _write_states.erase(ws);
        }
    }

    peer->shutdown(ip::tcp::socket::shutdown_both, ec);
    ec.clear();
    peer->close(ec);
    return it;
}

int network_manager::add_playing_peer(std::shared_ptr<tcp_socket>& peer)
{
    if (_playing_peer_list.contains(peer)) {
        spdlog::error("{} repeat add tcp://{}", __func__, endpoint_text(*peer));
        return 0;
    }

    auto info = _playing_peer_list[peer] = std::make_shared<peer_info_t>();
    static int g_id = 0;
    info->id = ++g_id;
    info->last_tick = std::chrono::steady_clock::now();
    // Handshake complete != playing: right after getting its id the phone states its intent with
    // cmd_play / cmd_pause. Hold audio until then, or the instant "Connect" is pressed sound
    // starts while the phone still shows "not receiving".
    info->playing = false;
    _peer_count.fetch_add(1, std::memory_order_relaxed);

    spdlog::trace("{} add id:{} tcp://{}", __func__, info->id, endpoint_text(*peer));
    return info->id;
}

auto network_manager::remove_playing_peer(std::shared_ptr<tcp_socket>& peer) -> playing_peer_list_t::iterator
{
    auto it = _playing_peer_list.find(peer);
    if (it == _playing_peer_list.end()) {
        // Expected, not an error: read_loop and heartbeat_loop both tear a dead peer down, and the
        // second one finds the entry already erased.
        spdlog::trace("{} already removed tcp://{}", __func__, endpoint_text(*peer));
        return it;
    }

    it = _playing_peer_list.erase(it);
    _peer_count.fetch_sub(1, std::memory_order_relaxed);
    spdlog::trace("{} remove tcp://{}", __func__, endpoint_text(*peer));
    return it;
}

void network_manager::fill_udp_peer(int id, asio::ip::udp::endpoint udp_peer)
{
    // This socket only ever carries playback registrations: an uplink registers on its own socket
    // at port+2 (see accept_uplink_udp_loop). Playback and uplink ids come from independent
    // counters that both start at 1, so consulting the uplink map here would hand a playback
    // registration to an unrelated mic lane — the lane's endpoint would be overwritten and the
    // playback peer would never get one, silencing both sides until the session is rebuilt.
    auto it = std::find_if(_playing_peer_list.begin(), _playing_peer_list.end(), [id](const playing_peer_list_t::value_type& e) {
        return e.second->id == id;
    });

    if (it == _playing_peer_list.cend()) {
        spdlog::error("{} no tcp peer id:{} udp://{}", __func__, id, udp_peer);
        return;
    }

    it->second->udp_peer = udp_peer;
    // Compat with old apps: they never send cmd_play / cmd_pause. The UDP registration is the
    // discriminator — new apps send cmd_pause right after the handshake, long before this point;
    // anything still silent here is a legacy client.
    if (!it->second->saw_play_cmd) {
        it->second->playing = true;
    }
    spdlog::info("{} fill udp peer id:{} tcp://{} udp://{}", __func__, id, endpoint_text(*it->first), udp_peer);
}

// ---------------------------------------------------------------- uplink

std::shared_ptr<network_manager::uplink_peer_t> network_manager::find_uplink(int id)
{
    std::lock_guard<std::mutex> lock(_uplink_mutex);
    auto it = _uplink_peer_list.find(id);
    return it == _uplink_peer_list.end() ? nullptr : it->second;
}

int network_manager::add_uplink_peer(int channels, uint8_t source, asio::ip::udp::endpoint udp_peer)
{
    // Its own counter: reusing add_playing_peer's `g_id` would hand out ids that already identify a
    // playback peer, and fill_udp_peer looks up by id.
    static int g_uplink_id = 0;

    // The two lanes have their own target device so the user can, for example, send the phone's
    // microphone into a virtual cable while its own output is played on the speakers. An empty
    // second device means "same as the microphone lane".
    // These strings are written by the UI thread's set_uplink_device; copy them out so open() doesn't read a dangling buffer.
    std::string device;
    {
        std::lock_guard<std::mutex> lock(_uplink_cfg_mutex);
        device = source == 1 && !_uplink_playback_device_id.empty()
                     ? _uplink_playback_device_id
                     : _uplink_device_id;
    }

    auto render = render_manager::create();
    render_manager::config cfg;
    cfg.device_id = device;
    cfg.sample_rate = 48000;
    cfg.channels = channels;
    if (!render->open(cfg)) {
        spdlog::error("{} render open failed: {}", __func__, render->get_error());
        return 0;
    }

    auto info = std::make_shared<uplink_peer_t>();
    info->id = ++g_uplink_id;
    info->channels = channels;
    info->source = source;
    info->udp_peer = udp_peer;
    info->last_tick = std::chrono::steady_clock::now();
    info->render = render;

    {
        // Insertion must be mutually exclusive with the UI's get_uplink_summary().
        std::lock_guard<std::mutex> lock(_uplink_mutex);
        _uplink_peer_list[info->id] = info;
    }
    _uplink_count.fetch_add(1, std::memory_order_relaxed);
    spdlog::info("{} add id:{} channels:{} source:{} device:{}", __func__, info->id, channels, (int)source,
                 device.empty() ? "default" : device);
    return info->id;
}

void network_manager::remove_uplink(int id)
{
    std::shared_ptr<uplink_peer_t> info;
    {
        std::lock_guard<std::mutex> lock(_uplink_mutex);
        auto it = _uplink_peer_list.find(id);
        if (it == _uplink_peer_list.end()) {
            return;   // idempotent: stop, timeout and session close all race here
        }
        info = it->second;
        _uplink_peer_list.erase(it);
        _uplink_count.fetch_sub(1, std::memory_order_relaxed);

        for (auto p = _uplink_id_of_peer.begin(); p != _uplink_id_of_peer.end();) {
            auto& ids = p->second;
            std::erase(ids, id);
            if (ids.empty()) {
                p = _uplink_id_of_peer.erase(p);
            } else {
                ++p;
            }
        }
    }
    // close() outside the lock: it joins the renderer thread (tens of ms) and must not block UI refresh.
    if (info->render) {
        info->render->close();
    }
    spdlog::info("{} remove id:{} bytes:{}", __func__, id, info->bytes.load());
}

void network_manager::remove_uplink_by_peer(std::shared_ptr<tcp_socket>& peer)
{
    std::vector<int> ids;
    {
        std::lock_guard<std::mutex> lock(_uplink_mutex);
        auto it = _uplink_id_of_peer.find(peer);
        if (it == _uplink_id_of_peer.end()) {
            return;
        }
        ids = it->second;
        _uplink_id_of_peer.erase(it);
    }
    // remove_uplink() takes the lock itself; must be called outside the lock.
    for (int id : ids) {
        remove_uplink(id);
    }
}

void network_manager::feed_uplink(int id, const uint8_t* data, size_t bytes)
{
    auto up = find_uplink(id);
    if (!up) {
        return;
    }
    up->last_tick = std::chrono::steady_clock::now();
    up->bytes.fetch_add(bytes, std::memory_order_relaxed);

    // Volume and gain are per lane, applied to the 16-bit samples on the way in. With both at
    // 100 % this is a straight copy: no rounding, no clamp, nothing to hear.
    float scale;
    {
        // The UI thread writes these while a slider is dragged, concurrently with this read.
        std::lock_guard<std::mutex> lock(_uplink_cfg_mutex);
        scale = _uplink_volume[up->source] * _uplink_gain[up->source];
    }
    if (scale == 1.0f || bytes < 2) {
        up->render->write(data, bytes);
        return;
    }

    // Copy before scaling: the caller's datagram buffer is reused by the read loop.
    _scale_buf.resize(bytes);
    const size_t samples = bytes / 2;
    const auto* src = reinterpret_cast<const int16_t*>(data);
    auto* dst = reinterpret_cast<int16_t*>(_scale_buf.data());
    for (size_t i = 0; i < samples; i++) {
        // Clamp, do not wrap: an overflowing int16 cast turns loud audio into loud noise.
        int32_t v = (int32_t)(src[i] * scale);
        dst[i] = (int16_t)std::clamp(v, -32768, 32767);
    }
    // A trailing odd byte can only be a broken frame; forward it untouched rather than drop it.
    if (bytes % 2 != 0) {
        _scale_buf[bytes - 1] = data[bytes - 1];
    }
    up->render->write(_scale_buf.data(), bytes);
}

std::vector<std::pair<int, std::string>> network_manager::get_uplink_summary() const
{
    std::vector<std::pair<int, std::string>> out;
    // Called on the UI thread; the network thread concurrently add/remove_uplink. Unlocked map
    // iteration once hit an erased node when a phone dropped mid-refresh.
    std::lock_guard<std::mutex> lock(_uplink_mutex);
    for (auto& [id, info] : _uplink_peer_list) {
        std::ostringstream os;
        // Which lane it is matters to the user: the same phone can appear twice, once for its
        // microphone and once for its output.
        os << (info->source == 1 ? "out " : "mic ") << info->channels << "ch  "
           << static_cast<double>(info->bytes.load()) / (1024.0 * 1024.0) << " MB";
        out.emplace_back(id, os.str());
    }
    return out;
}

/**
 * UDP path: the first datagram is the registration (4-byte id), everything after it is PCM.
 *
 * This is a dedicated socket at port+2, separate from the playback socket. Registration is
 * idempotent: the phone repeats it while audio flows (see NetClient.rawSendUplink), so a lost
 * first datagram heals by itself.
 */
asio::awaitable<void> network_manager::accept_uplink_udp_loop()
{
    // 2048 bytes: an uplink audio datagram is one MTU-sized PCM block (1464 B at most). The
    // registration is a separate 4-byte datagram — it carries no header.
    std::vector<uint8_t> buffer(2048);
    while (true) {
        asio::ip::udp::endpoint from;
        auto [ec, n] = co_await _uplink_udp->async_receive_from(asio::buffer(buffer), from);
        if (ec) {
            if (ec == asio::error::operation_aborted || ec == asio::error::bad_descriptor) {
                co_return;
            }
            // Same reasoning as accept_udp_loop: a transient error must not disable the uplink
            // for the rest of the process.
            spdlog::warn("{} {} (continuing)", __func__, ec);
            continue;
        }
        if (n <= 0) {
            continue;
        }

        // Registration datagrams are exactly 4 bytes; anything larger carries audio.
        if (n == (int)sizeof(int)) {
            int id = 0;
            std::memcpy(&id, buffer.data(), sizeof(id));
            if (auto up = find_uplink(id)) {
                // Refresh only from the endpoint already registered. The phone re-sends this from
                // the same socket, so a genuine retry always matches; a stray 4-byte PCM block
                // (a short read is valid audio) must not re-point a different lane's endpoint.
                if (up->udp_peer.port() == 0 || up->udp_peer == from) {
                    up->udp_peer = from;
                    up->last_tick = std::chrono::steady_clock::now();
                    spdlog::info("{} registered id:{} udp://{}", __func__, id, from);
                } else {
                    spdlog::warn("{} ignored registration for id:{} from udp://{} (already udp://{})",
                                 __func__, id, from, up->udp_peer);
                }
            } else {
                spdlog::warn("{} unknown uplink id:{} udp://{}", __func__, id, from);
            }
            continue;
        }

        auto up = std::find_if(_uplink_peer_list.begin(), _uplink_peer_list.end(), [&from](const uplink_peer_list_t::value_type& e) {
            return e.second->udp_peer == from;
        });
        if (up == _uplink_peer_list.end()) {
            continue;   // audio before registration, or from someone we never accepted
        }
        feed_uplink(up->second->id, buffer.data(), (size_t)n);
    }
}

/**
 * TCP path for `adb reverse`, which cannot forward UDP.
 *
 * Framing: [u32 uplink_id] once, then repeated [u16 len][PCM]. The length prefix is mandatory —
 * TCP is a byte stream, so without it the reader cannot tell where one block ends.
 */
asio::awaitable<void> network_manager::accept_uplink_tcp_loop(tcp_acceptor acceptor)
{
    while (true) {
        auto peer = std::make_shared<tcp_socket>(acceptor.get_executor());
        auto [ec] = co_await acceptor.async_accept(*peer);
        if (ec) {
            spdlog::info("{} {}", __func__, ec);
            co_return;
        }

        int id = 0;
        auto [ec2, n2] = co_await asio::async_read(*peer, asio::buffer(&id, sizeof(id)));
        if (ec2 || n2 != sizeof(id)) {
            std::error_code ignore;
            peer->close(ignore);
            continue;
        }
        if (!find_uplink(id)) {
            spdlog::warn("{} unknown uplink id:{} {}", __func__, id, endpoint_text(*peer));
            std::error_code ignore;
            peer->close(ignore);
            continue;
        }

        spdlog::info("{} uplink tcp attached id:{} {}", __func__, id, endpoint_text(*peer));
        asio::co_spawn(acceptor.get_executor(), uplink_tcp_read_loop(peer, id), asio::detached);
    }
}

asio::awaitable<void> network_manager::uplink_tcp_read_loop(std::shared_ptr<tcp_socket> peer, int id)
{
    std::vector<uint8_t> frame;
    while (true) {
        uint16_t len = 0;
        auto [ec, n] = co_await asio::async_read(*peer, asio::buffer(&len, sizeof(len)));
        if (ec || n != sizeof(len)) {
            break;
        }
        if (len == 0 || len > 4096) {
            spdlog::warn("{} bad frame length {} id:{}", __func__, len, id);
            break;
        }
        frame.resize(len);
        auto [ec2, n2] = co_await asio::async_read(*peer, asio::buffer(frame));
        if (ec2 || n2 != len) {
            break;
        }
        feed_uplink(id, frame.data(), frame.size());
    }

    std::error_code ignore;
    peer->close(ignore);
    spdlog::info("{} uplink tcp detached id:{}", __func__, id);
}

/**
 * Liveness for the uplink. The playback heartbeat only starts after `cmd_start_play`, so a phone
 * that only sends its microphone would never refresh anything: this loop is the only watchman.
 */
asio::awaitable<void> network_manager::uplink_guard_loop()
{
    steady_timer timer(*_ioc);
    std::error_code ec;
    while (true) {
        timer.expires_after(std::chrono::seconds(1));
        std::tie(ec) = co_await timer.async_wait();
        if (ec) {
            co_return;
        }

        std::vector<int> dead;
        auto now = std::chrono::steady_clock::now();
        {
            std::lock_guard<std::mutex> lock(_uplink_mutex);
            for (auto& [id, info] : _uplink_peer_list) {
                if (now - info->last_tick > _uplink_timeout) {
                    dead.push_back(id);
                }
            }
        }
        for (int id : dead) {
            spdlog::info("{} timeout id:{}", __func__, id);
            remove_uplink(id);
        }
    }
}

void network_manager::broadcast_audio_data(const char* data, size_t count, int block_align)
{
    if (count <= 0) {
        return;
    }
    // spdlog::trace("broadcast_audio_data count: {}", count);

    // divide udp frame
    constexpr int mtu = 1492;
    int max_seg_size = mtu - 20 - 8;
    // block_align comes from WAVEFORMATEX.nBlockAlign; normally never 0, but a malformed device
    // format (e.g. 8-bit + odd channel count truncated) makes the modulo an integer division by
    // zero and crashes the audio thread. Falling back to 1 = no segment alignment: the phone
    // drops the last frame instead of the process dying.
    if (block_align <= 0) {
        block_align = 1;
    }
    max_seg_size -= max_seg_size % block_align; // one single sample can't be divided

    std::list<std::shared_ptr<std::vector<uint8_t>>> seg_list;

    for (int begin_pos = 0; begin_pos < count;) {
        const int real_seg_size = std::min((int)count - begin_pos, max_seg_size);
        auto seg = std::make_shared<std::vector<uint8_t>>(real_seg_size);
        std::copy((const uint8_t*)data + begin_pos, (const uint8_t*)data + begin_pos + real_seg_size, seg->begin());
        seg_list.push_back(seg);
        begin_pos += real_seg_size;
    }

    asio::post(*_ioc, [seg_list = std::move(seg_list), self = shared_from_this()] {
        for (const auto& seg : seg_list) {
            for (auto& [peer, info] : self->_playing_peer_list) {
                // Connected but the phone turned Receive off: skip this peer, keep the connection untouched.
                if (!info->playing) {
                    continue;
                }
                // A peer that completed the TCP handshake but never sent its UDP id has an unset
                // endpoint. Sending there means 0.0.0.0:0, which either fails silently or throws on
                // some Winsock builds — and the exception would escape this lambda into asio and
                // terminate the io thread.
                if (info->udp_peer.port() == 0) {
                    continue;
                }
                self->_udp_server->async_send_to(
                    asio::buffer(*seg), info->udp_peer,
                    [seg](const asio::error_code& ec, std::size_t /*bytes*/) {
                        if (ec && ec != asio::error::would_block) {
                            // Trace only: a single dropped datagram is normal on Wi-Fi, and logging
                            // every one of them at warn would flood the file during a bad minute.
                            spdlog::trace("udp send failed: {}", ec.message());
                        }
                    });
            }
        }
    });
}
