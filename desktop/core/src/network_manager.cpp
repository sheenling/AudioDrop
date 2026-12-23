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
#include "opus_codec.hpp"

#include <algorithm>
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

#if defined(linux) || defined(__APPLE__)
#include <arpa/inet.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <netinet/in.h>
#include <sys/types.h>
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

std::vector<std::string> network_manager::get_address_list(bool include_link_local)
{
    std::vector<std::string> address_list;

#ifdef _WINDOWS
    ULONG family = AF_INET;
    ULONG flags = GAA_FLAG_INCLUDE_ALL_INTERFACES;

    ULONG size = 0;
    GetAdaptersAddresses(family, flags, nullptr, nullptr, &size);
    auto pAddresses = (PIP_ADAPTER_ADDRESSES)malloc(size);

    std::vector<std::string> routed;
    std::vector<std::string> link_local;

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
                // 169.254/16 is an APIPA address: DHCP never answered, nothing on a routed LAN can
                // reach it. It is still the address of a direct PC-to-PC Ethernet cable, so callers
                // that ask for it (Direct LAN) get it after all routed addresses.
                if (std::string(buf).rfind("169.254.", 0) == 0) {
                    if (include_link_local &&
                        std::find(link_local.begin(), link_local.end(), buf) == link_local.end()) {
                        link_local.emplace_back(buf);
                    }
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
    address_list.insert(address_list.end(), link_local.begin(), link_local.end());
#endif

#if defined(linux) || defined(__APPLE__)
    struct ifaddrs* ifaddrs = nullptr;
    if (getifaddrs(&ifaddrs) != 0) {
        return address_list;
    }

    std::vector<std::string> link_local;
    for (auto ifa = ifaddrs; ifa; ifa = ifa->ifa_next) {
        if (!ifa->ifa_addr || ifa->ifa_addr->sa_family != AF_INET) {
            continue;
        }
        // Only interfaces that are up and running: down adapters (unplugged Ethernet, stale
        // VPN utun) would otherwise be offered to the phone and fail to connect.
        if ((ifa->ifa_flags & IFF_UP) == 0 || (ifa->ifa_flags & IFF_RUNNING) == 0) {
            continue;
        }
        // Loopback and point-to-point tunnels (utun/PPP) are not reachable from another device.
        if (ifa->ifa_flags & (IFF_LOOPBACK | IFF_POINTOPOINT)) {
            continue;
        }
        const auto* sockaddr = reinterpret_cast<const sockaddr_in*>(ifa->ifa_addr);
        const uint32_t host = ntohl(sockaddr->sin_addr.s_addr);
        char buf[INET_ADDRSTRLEN] = {};
        if (!inet_ntop(AF_INET, &sockaddr->sin_addr, buf, sizeof(buf))) {
            continue;
        }
        // Link-local 169.254/16 is not reachable from a phone on the LAN; on macOS several virtual
        // interfaces carry 169.254 addresses. Only Direct LAN asks for them (PC-to-PC cable).
        if ((host & 0xffff0000u) == 0xa9fe0000u) {
            if (include_link_local && std::find(link_local.begin(), link_local.end(), buf) == link_local.end()) {
                link_local.emplace_back(buf);
            }
            continue;
        }
        if (std::find(address_list.begin(), address_list.end(), buf) == address_list.end()) {
            address_list.emplace_back(buf);
        }
    }

    freeifaddrs(ifaddrs);
    address_list.insert(address_list.end(), link_local.begin(), link_local.end());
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

    // RFC 1918 LAN ranges: 10/8, 172.16/12, 192.168/16. Proper masks matter — using the prefix
    // value itself as a mask treated public ranges such as 172.48.x.x as private.
    constexpr uint32_t kPrivatePrefix[] = { 0x0a000000u, 0xac100000u, 0xc0a80000u };
    constexpr uint32_t kPrivateMask[] = { 0xff000000u, 0xfff00000u, 0xffff0000u };
    auto parse = [](const std::string& address, uint32_t& host) {
        in_addr parsed {};
        if (inet_pton(AF_INET, address.c_str(), &parsed) != 1) {
            return false;
        }
        host = ntohl(parsed.s_addr);
        return true;
    };

    for (const auto& address : address_list) {
        uint32_t host = 0;
        if (!parse(address, host)) {
            continue;
        }
        for (size_t i = 0; i < 3; i++) {
            if ((host & kPrivateMask[i]) == kPrivatePrefix[i]) {
                return address;
            }
        }
    }
    for (const auto& address : address_list) {
        uint32_t host = 0;
        if (!parse(address, host) || (host & 0xffff0000u) == 0xa9fe0000u || host == 0) {
            continue;
        }
        return address;
    }
    return {};
}

void network_manager::set_protocol_version(int proto_version)
{
    const int v = proto_version == 1 ? 1 : 2;
    _configured_proto_version.store(v, std::memory_order_release);
    // Live switch: drift control follows the configured version, and the capture loop pushes the
    // same state into the framer so a v1→v2 switch does not leave the phone's drift stats ignored.
    _drift_control_enabled.store(v >= 2, std::memory_order_release);
}

void network_manager::set_negotiation(int proto_version, int codec, int frame_ms_x10)
{
    set_protocol_version(proto_version);
    _configured_codec.store(codec == 1 ? 1 : 0, std::memory_order_release);
    _configured_frame_ms_x10.store(frame_ms_x10 > 0 ? frame_ms_x10 : 75, std::memory_order_release);
}

void network_manager::start_server(const std::string& host, uint16_t port, const audio_manager::capture_config& capture_config)
{
    _base_port = port;
    set_negotiation(capture_config.proto_version,
                    capture_config.codec == audio_manager::codec_t::codec_opus ? 1 : 0,
                    capture_config.frame_ms_x10);
    _drift_ppm.store(0, std::memory_order_relaxed);
    _drift_control_enabled.store(capture_config.proto_version >= 2, std::memory_order_release);
    {
        std::lock_guard<std::mutex> lock(_notice_mutex);
        _codec_notice.clear();
    }
    _pcm_fallback_carry.clear();
    _fb_seq = 0;
    _fb_ts = 0;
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

    // v2 downlink TCP (port + 1) for adb reverse / loopback: same v2 frames, each prefixed by a
    // u16 length. Best-effort: an old phone or plain Wi-Fi never touches it.
    try {
        ip::tcp::endpoint down_endpoint { ip::make_address(host), (uint16_t)(port + 1) };
        tcp_acceptor downlink_acceptor(*_ioc, down_endpoint.protocol());
        downlink_acceptor.set_option(ip::tcp::acceptor::reuse_address(true));
        downlink_acceptor.bind(down_endpoint);
        downlink_acceptor.listen();
        asio::co_spawn(*_ioc, accept_downlink_tcp_loop(std::move(downlink_acceptor)), asio::detached);
        spdlog::info("downlink tcp listen success on {}", down_endpoint);
    } catch (const std::exception& e) {
        spdlog::warn("downlink tcp listen failed (adb reverse downlink unavailable): {}", e.what());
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
        stop_uplink_thread(*info);
        if (info->render) {
            info->render->close();
        }
    }
    _uplink_count.store(0, std::memory_order_relaxed);
    _pcm_fallback_carry.clear();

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
        } else if (cmd == cmd_t::cmd_get_format_v2) {
            // v2 handshake step 1: no request body. Reply cmd(9) + u32 len + AudioFormat(v2).
            // An old PC never reaches here; a new PC with capture not ready answers CMD_ERROR(3).
            if (_configured_proto_version.load(std::memory_order_acquire) == 1) {
                // User forced PCM v1: answer exactly like an old PC (UNKNOWN_COMMAND) so a new
                // phone falls back to CMD_GET_FORMAT + raw PCM on the same connection.
                spdlog::info("{} v1 compatibility mode, asking peer to use legacy protocol", __func__);
                co_await send_error(peer, 0);
                continue;
            }
            const int configured_codec = _configured_codec.load(std::memory_order_acquire);
            const int configured_frame = configured_codec == 1 ? 100
                : _configured_frame_ms_x10.load(std::memory_order_acquire);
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
                spdlog::warn("{} no capture format yet, replying with cmd_error(3)", __func__);
                co_await send_error(peer, 3);
                continue;
            }
            {
                std::shared_ptr<write_state_t> ws;
                {
                    std::lock_guard<std::mutex> lock(_write_states_mutex);
                    if (auto it = _write_states.find(peer); it != _write_states.end()) {
                        ws = it->second;
                    }
                }
                if (ws) {
                    std::lock_guard<std::mutex> state_lock(ws->mutex);
                    ws->proto_version = 2;
                    ws->codec = configured_codec;
                    ws->frame_ms_x10 = configured_frame;
                }
            }
            auto format = _audio_manager->get_format_v2_binary(
                _base_port, configured_codec, configured_frame);
            auto size = (uint32_t)format.size();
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
            spdlog::info("{} v2 format sent to {}", __func__, endpoint_text(*peer));
        } else if (cmd == cmd_t::cmd_client_caps) {
            // v2 handshake step 4: u32 phone capability bits. Final codec = PC configured Opus AND
            // the phone can decode Opus -> Opus, else PCM (per-connection fallback).
            uint32_t caps = 0;
            auto [ec_caps, _caps] = co_await asio::async_read(*peer, asio::buffer(&caps, sizeof(caps)));
            if (ec_caps) {
                close_session(peer);
                break;
            }
            constexpr uint32_t kCapOpusDecode = 1u << 1;
            const int configured_codec = _configured_codec.load(std::memory_order_acquire);
            const int configured_frame = configured_codec == 1 ? 100
                : _configured_frame_ms_x10.load(std::memory_order_acquire);
            int final_codec = (configured_codec == 1 && (caps & kCapOpusDecode)) ? 1 : 0;
            int final_frame = final_codec == 1 ? 100 : configured_frame;
            int final_encoding = -1;
            if (configured_codec == 1 && final_codec == 0) {
                // Opus fallback: broadcast_v2_frame rebuilds 7.5 ms 16-bit PCM frames from the
                // Opus framer's 16-bit PCM payload, so advertise exactly that regardless of the
                // configured bit depth/frame length.
                final_frame = 75;
                final_encoding = (int)audio_manager::encoding_t::encoding_s16;
                {
                    std::lock_guard<std::mutex> lock(_notice_mutex);
                    _codec_notice = "手机不支持 Opus，已改用 PCM / Phone does not support Opus, using PCM";
                }
                spdlog::warn("{} phone lacks Opus decode, falling back to PCM", __func__);
            }
            {
                std::shared_ptr<write_state_t> ws;
                {
                    std::lock_guard<std::mutex> lock(_write_states_mutex);
                    if (auto it = _write_states.find(peer); it != _write_states.end()) {
                        ws = it->second;
                    }
                }
                if (ws) {
                    std::lock_guard<std::mutex> state_lock(ws->mutex);
                    ws->peer_caps = caps;
                    ws->proto_version = 2;
                    ws->codec = final_codec;
                    ws->frame_ms_x10 = final_frame;
                }
            }
            auto format = _audio_manager->get_format_v2_binary(_base_port, final_codec, final_frame,
                                                                final_encoding);
            auto size = (uint32_t)format.size();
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
            spdlog::info("{} caps=0x{:x} final codec={} frame_ms_x10={} encoding={}", __func__, caps,
                         final_codec, final_frame, final_encoding);
        } else if (cmd == cmd_t::cmd_stats_report) {
            // Phone -> PC, 6 x u32 little-endian, no reply. Updated about once per second.
            uint32_t stats[6]{};
            auto [ec_stats, _stats] = co_await asio::async_read(*peer, asio::buffer(stats, sizeof(stats)));
            if (ec_stats) {
                close_session(peer);
                break;
            }
            {
                std::shared_ptr<write_state_t> ws;
                {
                    std::lock_guard<std::mutex> lock(_write_states_mutex);
                    if (auto it = _write_states.find(peer); it != _write_states.end()) {
                        ws = it->second;
                    }
                }
                if (ws) {
                    std::lock_guard<std::mutex> state_lock(ws->mutex);
                    std::memcpy(ws->last_stats, stats, sizeof(stats));
                }
            }
            if (auto it = _playing_peer_list.find(peer); it != _playing_peer_list.end()) {
                std::memcpy(it->second->stats, stats, sizeof(stats));
            }
            {
                std::lock_guard<std::mutex> lock(_notice_mutex);
                std::memcpy(_peer_stats_cache, stats, sizeof(stats));
            }
            update_drift_feedback(stats);
            continue;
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

            // v2 extension (6 bytes) is only present when this control connection negotiated v2.
            // An old phone never sends it, and a new phone only sends it after CMD_GET_FORMAT_V2
            // succeeded, so the control stream stays aligned in every mixed-version pairing.
            int peer_proto = 1;
            {
                std::shared_ptr<write_state_t> ws;
                {
                    std::lock_guard<std::mutex> lock(_write_states_mutex);
                    if (auto it = _write_states.find(peer); it != _write_states.end()) {
                        ws = it->second;
                    }
                }
                if (ws) {
                    std::lock_guard<std::mutex> state_lock(ws->mutex);
                    peer_proto = ws->proto_version;
                }
            }
            int up_flags = 0;
            int up_frame_ms = 100;
            int up_codec = 0;
            if (peer_proto >= 2) {
                uint8_t ext[6]{};
                auto [ec_ext, _ext] = co_await asio::async_read(*peer, asio::buffer(ext, sizeof(ext)));
                if (ec_ext) {
                    close_session(peer);
                    break;
                }
                const uint8_t ver = ext[0];
                up_flags = ext[1];
                up_frame_ms = ext[2];
                up_codec = ext[3];
                if (ver != 2 || up_codec > 1 || (up_frame_ms != 100 && up_frame_ms != 75 && up_frame_ms != 50)) {
                    spdlog::warn("{} bad uplink v2 ext ver={} flags={} frame_ms_x10={} codec={}",
                                 __func__, (int)ver, up_flags, up_frame_ms, up_codec);
                    co_await send_error(peer, 2);
                    continue;
                }
                // PCM mono 10 ms / stereo 7.5 ms; Opus always 10 ms.
                if (up_frame_ms == 100 && channels == 2 && up_codec == 0) {
                    up_frame_ms = 75; // 10 ms stereo PCM exceeds one datagram
                }
            }

            int id = add_uplink_peer(channels, source, {}, peer_proto, up_flags, up_frame_ms, up_codec);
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
            bool owned = false;
            {
                std::lock_guard<std::mutex> lock(_uplink_mutex);
                auto it = _uplink_id_of_peer.find(peer);
                if (it != _uplink_id_of_peer.end()) {
                    owned = std::find(it->second.begin(), it->second.end(), id) != it->second.end();
                }
            }
            if (!owned) {
                // Ids are small sequential integers, so without this check any control connection
                // could stop another phone's lane by guessing the id.
                spdlog::warn("{} ignored id:{} from {} (not owned by this connection)", __func__, id,
                             endpoint_text(*peer));
                co_await send_error(peer, 0);
                continue;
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
    if (auto pit = _playing_peer_list.find(peer); pit != _playing_peer_list.end()) {
        auto& info = pit->second;
        std::lock_guard<std::mutex> dlock(info->downlink_mutex);
        if (info->downlink_sock) {
            std::error_code ignore;
            info->downlink_sock->shutdown(ip::tcp::socket::shutdown_both, ignore);
            ignore.clear();
            info->downlink_sock->close(ignore);
            info->downlink_sock.reset();
        }
        info->downlink_tcp = false;
        info->downlink_queue.clear();
    }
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
    // Snapshot the handshake negotiation for this peer: v2 fields only exist when cmd_get_format_v2
    // + cmd_client_caps ran on this connection; an old phone leaves proto_version at 1.
    {
        std::shared_ptr<write_state_t> ws;
        {
            std::lock_guard<std::mutex> lock(_write_states_mutex);
            if (auto sit = _write_states.find(peer); sit != _write_states.end()) {
                ws = sit->second;
            }
        }
        if (ws) {
            std::lock_guard<std::mutex> state_lock(ws->mutex);
            info->proto_version = ws->proto_version;
            info->codec = ws->codec;
            info->frame_ms_x10 = ws->frame_ms_x10;
        }
    }
    info->need_reset_flag = true;
    // A new phone may have a different clock; start drift compensation from neutral.
    _drift_ppm.store(0, std::memory_order_relaxed);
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

    const bool changed = it->second->udp_peer != udp_peer;
    it->second->udp_peer = udp_peer;
    if (changed && it->second->proto_version >= 2) {
        // The transport (or its endpoint) just appeared/changed: the next frame on it must carry
        // FLAG_RESET, even if an earlier frame consumed the flag while nothing was ready yet.
        std::lock_guard<std::mutex> lock(it->second->downlink_mutex);
        it->second->need_reset_flag = true;
    }
    // Compat with old apps: they never send cmd_play / cmd_pause. The UDP registration is the
    // discriminator — new v1 apps send cmd_pause right after the handshake, long before this
    // point; anything still silent here is a legacy client. v2 apps also send registration, but
    // they always state their intent explicitly with cmd_play / cmd_pause, and the registration
    // can race ahead of that command on a different socket — never start v2 playback from it.
    if (it->second->proto_version < 2 && !it->second->saw_play_cmd) {
        it->second->playing = true;
    }
    if (changed) {
        spdlog::info("{} fill udp peer id:{} tcp://{} udp://{}", __func__, id, endpoint_text(*it->first), udp_peer);
    } else {
        // v2 phones repeat the registration until the first datagram arrives; don't fill the log.
        spdlog::trace("{} refresh udp peer id:{} udp://{}", __func__, id, udp_peer);
    }
}

// ---------------------------------------------------------------- uplink

std::shared_ptr<network_manager::uplink_peer_t> network_manager::find_uplink(int id)
{
    std::lock_guard<std::mutex> lock(_uplink_mutex);
    auto it = _uplink_peer_list.find(id);
    return it == _uplink_peer_list.end() ? nullptr : it->second;
}

int network_manager::add_uplink_peer(int channels, uint8_t source, asio::ip::udp::endpoint udp_peer,
                                     int proto_version, int flags, int frame_ms_x10, int codec)
{
    (void)flags;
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
    info->proto_version = proto_version;

    if (proto_version >= 2) {
        // Uplink jitter buffer + PLC live on the PC side; the phone only keeps a short send queue.
        const int samples = codec == 1 ? 480 : std::max(1, 48000 * (frame_ms_x10 > 0 ? frame_ms_x10 : 100) / 10000);
        info->codec = codec;
        info->frame_ms_x10 = frame_ms_x10;
        info->frame_samples = samples;
        info->jitter = std::make_shared<uplink_jitter>();
        info->jitter->configure(48000, channels, samples, 25, 80);
        if (codec == 1) {
            info->opus_dec = std::make_shared<opus_decoder>();
            if (!info->opus_dec->create(48000, channels)) {
                spdlog::error("{} opus decoder create failed (upsink lane id {})", __func__, info->id);
                info->opus_dec.reset();
                info->render->close();
                return 0;
            }
        }
    }

    {
        // Insertion must be mutually exclusive with the UI's get_uplink_summary().
        std::lock_guard<std::mutex> lock(_uplink_mutex);
        _uplink_peer_list[info->id] = info;
    }
    _uplink_count.fetch_add(1, std::memory_order_relaxed);

    if (proto_version >= 2 && info->jitter) {
        info->jitter_running.store(true, std::memory_order_release);
        auto self = shared_from_this();
        info->jitter_thread = std::thread([self, info] {
            std::vector<int16_t> buf((size_t)info->frame_samples * info->channels);
            while (info->jitter_running.load(std::memory_order_acquire)) {
                bool plc = false;
                if (!info->jitter->pop(buf.data(), (size_t)info->frame_samples, plc)) {
                    continue; // 50 ms timeout / stop; loop re-checks the flag
                }
                if (!info->jitter_running.load(std::memory_order_acquire)) {
                    break;
                }
                float scale;
                {
                    std::lock_guard<std::mutex> lock(self->_uplink_cfg_mutex);
                    scale = self->_uplink_volume[info->source] * self->_uplink_gain[info->source];
                }
                if (scale != 1.0f) {
                    for (auto& s : buf) {
                        int32_t v = (int32_t)(s * scale);
                        s = (int16_t)std::clamp(v, -32768, 32767);
                    }
                }
                if (info->render) {
                    info->render->write(reinterpret_cast<const uint8_t*>(buf.data()), buf.size() * 2);
                }
            }
        });
    }

    spdlog::info("{} add id:{} channels:{} source:{} device:{} proto:{} codec:{} frame_samples:{}",
                 __func__, info->id, channels, (int)source, device.empty() ? "default" : device,
                 proto_version, codec, info->frame_samples);
    return info->id;
}

void network_manager::stop_uplink_thread(uplink_peer_t& info)
{
    if (info.jitter) {
        info.jitter->request_stop();
    }
    info.jitter_running.store(false, std::memory_order_release);
    if (info.jitter_thread.joinable()) {
        info.jitter_thread.join();
    }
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
    // Join the jitter consumer before closing the renderer: it calls render->write().
    stop_uplink_thread(*info);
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

    // ---- v2 uplink: parse the 14-byte header, decode Opus if needed, push PCM into the jitter buffer.
    // The network thread only does the light decode/enqueue; jitter pop + PLC + render->write run on
    // the lane's own jitter thread.
    if (up->proto_version >= 2 && up->jitter) {
        pcm_v2::header h;
        if (!pcm_v2::parse_header(data, bytes, h)) {
            spdlog::trace("uplink v2 malformed frame id:{} len:{}", id, bytes);
            return;
        }
        if (h.flags & pcm_v2::kFlagReset) {
            // The phone marks the first frame of every new uplink stream (fresh sequence numbering
            // from 0). A restarted lane can reuse the id it already had on the PC, so an existing
            // jitter buffer may still be anchored to the previous, much higher sequence: without
            // this reset the new stream is rejected as "late" for a few frames before the
            // empty-buffer re-anchor in uplink_jitter::push catches up.
            up->jitter->reset();
        }
        const uint8_t* payload = data + pcm_v2::kHeaderSize;
        const size_t payload_len = h.payload_len;
        const size_t expected = (size_t)up->frame_samples * up->channels * 2;
        if (h.flags & pcm_v2::kFlagOpus) {
            if (!up->opus_dec || payload_len == 0) {
                return;
            }
            std::vector<int16_t> decoded((size_t)up->frame_samples * up->channels);
            const int n = up->opus_dec->decode(payload, (int)payload_len, decoded.data(), up->frame_samples);
            if (n <= 0) {
                return;
            }
            up->jitter->push(h.seq, reinterpret_cast<const uint8_t*>(decoded.data()), (size_t)n * up->channels * 2);
        } else {
            if (payload_len != expected) {
                spdlog::trace("uplink v2 payload_len {} != expected {} id:{}", payload_len, expected, id);
                return;
            }
            up->jitter->push(h.seq, payload, payload_len);
        }
        return;
    }

    // ---- v1 fallback (old phone): bare PCM straight to the renderer.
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
        if (info->proto_version >= 2 && info->jitter) {
            const jitter_stats st = info->jitter->stats();
            os << "  buf " << info->jitter->buffered_ms() << "ms"
               << "  late " << st.late
               << "  plc " << st.plc
               << "  lost " << st.missing
               << "  drop " << st.dropped;
        }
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
                    const bool first = up->udp_peer.port() == 0;
                    up->udp_peer = from;
                    up->last_tick = std::chrono::steady_clock::now();
                    // The phone repeats this registration every 2 s by design (NAT rebind healing):
                    // log the first one at info and the repeats at trace, or a live uplink lane
                    // writes ~1,800 info lines per hour into audiodrop.log.
                    if (first) {
                        spdlog::info("{} registered id:{} udp://{}", __func__, id, from);
                    } else {
                        spdlog::trace("{} re-registered id:{} udp://{}", __func__, id, from);
                    }
                } else {
                    // The phone re-sends this registration every 2 s from its current socket so a
                    // NAT rebind or Wi-Fi path change heals. Accept the new endpoint once the old
                    // one has gone quiet: a stray 4-byte block must not steal a live lane, but a
                    // dead endpoint that keeps rejecting the new registration would silence the
                    // lane forever.
                    const auto idle_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                                             std::chrono::steady_clock::now() - up->last_tick)
                                             .count();
                    if (idle_ms >= 1500) {
                        spdlog::info("{} re-registered id:{} udp://{} -> udp://{} (old endpoint idle {} ms)",
                                     __func__, id, up->udp_peer, from, idle_ms);
                        up->udp_peer = from;
                        up->last_tick = std::chrono::steady_clock::now();
                    } else {
                        spdlog::warn("{} ignored registration for id:{} from udp://{} (already udp://{}, active {} ms ago)",
                                     __func__, id, from, up->udp_peer, idle_ms);
                    }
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

// ---------------------------------------------------------------- v2 downlink (UDP + TCP port+1)

asio::awaitable<void> network_manager::accept_downlink_tcp_loop(tcp_acceptor acceptor)
{
    while (true) {
        auto sock = std::make_shared<tcp_socket>(acceptor.get_executor());
        auto [ec] = co_await acceptor.async_accept(*sock);
        if (ec) {
            if (ec != asio::error::operation_aborted) {
                spdlog::info("{} {}", __func__, ec);
            }
            co_return;
        }
        std::error_code nd_ec;
        sock->set_option(ip::tcp::no_delay(true), nd_ec);
        spdlog::info("downlink tcp accept {}", endpoint_text(*sock));
        asio::co_spawn(*_ioc, handle_downlink_tcp(sock), asio::detached);
    }
}

asio::awaitable<void> network_manager::handle_downlink_tcp(std::shared_ptr<tcp_socket> sock)
{
    uint32_t playback_id = 0;
    auto [ec, n] = co_await asio::async_read(*sock, asio::buffer(&playback_id, sizeof(playback_id)));
    if (ec || n != sizeof(playback_id)) {
        std::error_code ignore;
        sock->close(ignore);
        co_return;
    }

    std::shared_ptr<peer_info_t> found;
    for (auto& [control, info] : _playing_peer_list) {
        if (info->id == (int)playback_id) {
            found = info;
            break;
        }
    }
    if (!found) {
        spdlog::warn("{} unknown playback id {} from {}", __func__, playback_id, endpoint_text(*sock));
        std::error_code ignore;
        sock->close(ignore);
        co_return;
    }

    {
        std::lock_guard<std::mutex> lock(found->downlink_mutex);
        if (found->downlink_sock) {
            std::error_code ignore;
            found->downlink_sock->shutdown(ip::tcp::socket::shutdown_both, ignore);
            ignore.clear();
            found->downlink_sock->close(ignore);
        }
        found->downlink_sock = sock;
        found->downlink_tcp = true;
        found->downlink_gen++;
        found->downlink_queue.clear();
        // The old drain (if any) belongs to the previous generation; the next send starts a fresh
        // one for this socket.
        found->downlink_writing = false;
        found->need_reset_flag = true;
    }
    spdlog::info("{} downlink tcp attached playback id:{} {}", __func__, playback_id, endpoint_text(*sock));
    asio::co_spawn(*_ioc, watch_downlink_tcp(sock, found), asio::detached);
    co_return;
}

asio::awaitable<void> network_manager::watch_downlink_tcp(std::shared_ptr<tcp_socket> sock, std::shared_ptr<peer_info_t> info)
{
    // Wait for the phone to close the downlink TCP connection (it never sends bytes on it).
    char byte = 0;
    auto [ec, n] = co_await asio::async_read(*sock, asio::buffer(&byte, 1));
    (void)n;
    (void)ec;
    {
        std::lock_guard<std::mutex> lock(info->downlink_mutex);
        if (info->downlink_sock == sock) {
            info->downlink_sock.reset();
            info->downlink_tcp = false;
            info->downlink_queue.clear();
        }
    }
    std::error_code ignore;
    sock->close(ignore);
    spdlog::info("{} downlink tcp detached", __func__);
}

asio::awaitable<void> network_manager::drain_downlink_tcp(std::shared_ptr<peer_info_t> info)
{
    uint64_t my_gen = 0;
    {
        std::lock_guard<std::mutex> lock(info->downlink_mutex);
        my_gen = info->downlink_gen;
    }
    while (true) {
        std::shared_ptr<std::vector<uint8_t>> frame;
        std::shared_ptr<tcp_socket> sock;
        {
            std::lock_guard<std::mutex> lock(info->downlink_mutex);
            if (info->downlink_gen != my_gen) {
                // The socket was replaced by a newer attachment; that generation owns the state.
                co_return;
            }
            if (!info->downlink_tcp || !info->downlink_sock || info->downlink_queue.empty()) {
                info->downlink_writing = false;
                co_return;
            }
            frame = info->downlink_queue.front();
            info->downlink_queue.pop_front();
            sock = info->downlink_sock;
        }
        const size_t len = frame->size();
        std::vector<uint8_t> packet(2 + len);
        const uint16_t prefix = (uint16_t)len;
        std::memcpy(packet.data(), &prefix, 2);
        std::memcpy(packet.data() + 2, frame->data(), len);
        auto [ec, written] = co_await asio::async_write(*sock, asio::buffer(packet));
        (void)written;
        if (ec) {
            std::lock_guard<std::mutex> lock(info->downlink_mutex);
            if (info->downlink_gen == my_gen) {
                info->downlink_queue.clear();
                info->downlink_sock.reset();
                info->downlink_tcp = false;
                info->downlink_writing = false;
            }
            spdlog::trace("{} {}", __func__, ec);
            co_return;
        }
    }
}

void network_manager::send_v2_frame_to_peer(const std::shared_ptr<peer_info_t>& info,
                                             const std::shared_ptr<std::vector<uint8_t>>& frame)
{
    if (!info || !frame || frame->size() < pcm_v2::kHeaderSize || !_ioc) {
        return;
    }

    std::shared_ptr<std::vector<uint8_t>> out;
    bool queued_tcp = false;
    bool start_drain = false;
    bool send_udp = false;
    {
        std::lock_guard<std::mutex> lock(info->downlink_mutex);
        const bool tcp_ready = info->downlink_tcp && info->downlink_sock && info->downlink_sock->is_open();
        const bool udp_ready = info->udp_peer.port() != 0 && _udp_server != nullptr;
        if (!tcp_ready && !udp_ready) {
            // No transport is ready yet (UDP registration or TCP attach still in flight). Keep the
            // reset flag armed so the first frame that can actually be delivered carries it.
            return;
        }
        out = frame;
        if (info->need_reset_flag) {
            out = std::make_shared<std::vector<uint8_t>>(*frame);
            (*out)[3] |= pcm_v2::kFlagReset;
            info->need_reset_flag = false;
        }
        if (tcp_ready) {
            info->downlink_queue.push_back(out);
            // Cap the queue at ~0.5 s; drop the oldest frame rather than grow latency, but never
            // evict a pending FLAG_RESET frame while another frame can be dropped instead.
            while (info->downlink_queue.size() > 64) {
                auto victim = info->downlink_queue.begin();
                if (info->downlink_queue.size() > 1 &&
                    (victim->get()->at(3) & pcm_v2::kFlagReset) != 0) {
                    ++victim;
                }
                info->downlink_queue.erase(victim);
            }
            queued_tcp = true;
            if (!info->downlink_writing) {
                info->downlink_writing = true;
                start_drain = true;
            }
        } else {
            send_udp = true;
        }
    }
    if (queued_tcp) {
        if (start_drain) {
            asio::co_spawn(*_ioc, drain_downlink_tcp(info), asio::detached);
        }
        return;
    }
    if (send_udp && _udp_server) {
        _udp_server->async_send_to(
            asio::buffer(*out), info->udp_peer,
            [out](const asio::error_code& ec, std::size_t /*bytes*/) {
                if (ec && ec != asio::error::would_block) {
                    spdlog::trace("udp v2 send failed: {}", ec.message());
                }
            });
    }
}

void network_manager::send_udp_chunks_to_peer(const std::shared_ptr<peer_info_t>& info,
                                               const std::shared_ptr<std::vector<uint8_t>>& data,
                                               size_t offset, size_t length)
{
    if (!info || !data || !_ioc || !_udp_server || offset > data->size() ||
        length == 0 || length > data->size() - offset) {
        return;
    }
    if (info->udp_peer.port() == 0) {
        return;
    }
    constexpr size_t max_seg = 1464; // aligned to 16-bit stereo (4 B)
    for (size_t pos = 0; pos < length; pos += max_seg) {
        const size_t n = std::min(max_seg, length - pos);
        auto chunk = std::make_shared<std::vector<uint8_t>>(
            data->begin() + offset + pos, data->begin() + offset + pos + n);
        _udp_server->async_send_to(
            asio::buffer(*chunk), info->udp_peer,
            [chunk](const asio::error_code& ec, std::size_t /*bytes*/) {
                if (ec && ec != asio::error::would_block) {
                    spdlog::trace("udp v1 send failed: {}", ec.message());
                }
            });
    }
}

void network_manager::set_v2_frame_tap(v2_frame_tap_t tap)
{
    std::shared_ptr<v2_frame_tap_t> holder;
    if (tap) {
        holder = std::make_shared<v2_frame_tap_t>(std::move(tap));
    }
    std::lock_guard<std::mutex> lock(_v2_tap_mutex);
    _v2_tap = std::move(holder);
}

void network_manager::broadcast_v2_frame(const uint8_t* frame, size_t frame_len,
                                         const uint8_t* pcm, size_t pcm_len, uint8_t flags)
{
    // Cloud-relay tap: runs first, on the capture thread, before the LAN fan-out. The callback
    // only enqueues into a bounded queue (no network I/O) and must never throw into the capture
    // thread. Null by default: no behaviour change.
    if (frame && frame_len >= pcm_v2::kHeaderSize) {
        std::shared_ptr<v2_frame_tap_t> tap;
        {
            std::lock_guard<std::mutex> lock(_v2_tap_mutex);
            tap = _v2_tap;
        }
        if (tap && *tap) {
            try {
                (*tap)(frame, frame_len, flags);
            } catch (...) {
                // A misbehaving tap must never disturb LAN capture.
            }
        }
    }
    if (!_ioc || !frame || frame_len < pcm_v2::kHeaderSize) {
        return;
    }
    const bool is_opus = (flags & pcm_v2::kFlagOpus) != 0;
    auto frame_copy = std::make_shared<std::vector<uint8_t>>(frame, frame + frame_len);
    // PCM frames already carry their payload inside frame_copy (header + payload), so v1 peers
    // can be fed from that shared copy. Only Opus frames need a separate 16-bit PCM copy for the
    // Opus->PCM fallback and legacy v1 datagrams.
    std::shared_ptr<std::vector<uint8_t>> pcm_copy;
    if (is_opus && pcm && pcm_len > 0) {
        pcm_copy = std::make_shared<std::vector<uint8_t>>(pcm, pcm + pcm_len);
    }

    asio::post(*_ioc, [self = shared_from_this(), frame_copy, pcm_copy, flags, is_opus] {
        if (!self->_ioc) {
            return;
        }

        // If the PC is encoding Opus but a v2 peer negotiated PCM (phone lacks Opus), rebuild the
        // same audio as 7.5 ms PCM v2 frames from the Opus frame's PCM payload. The 480-frame PCM
        // blocks accumulate in a carry so every frame is a full 360-frame / 1440-byte payload.
        std::vector<std::shared_ptr<std::vector<uint8_t>>> fallback_frames;
        bool need_pcm_fallback = false;
        if (is_opus) {
            for (auto& [peer, info] : self->_playing_peer_list) {
                if (info->playing && info->proto_version >= 2 && info->codec == 0) {
                    need_pcm_fallback = true;
                    break;
                }
            }
        }
        if (is_opus && pcm_copy && need_pcm_fallback) {
            self->_pcm_fallback_carry.insert(self->_pcm_fallback_carry.end(), pcm_copy->begin(), pcm_copy->end());
            constexpr size_t kFrames = 360;
            constexpr size_t kFrameBytes = kFrames * 2 * 2;
            while (self->_pcm_fallback_carry.size() >= kFrameBytes) {
                bool all_zero = true;
                for (size_t i = 0; i < kFrameBytes; i++) {
                    if (self->_pcm_fallback_carry[i] != 0) {
                        all_zero = false;
                        break;
                    }
                }
                auto f = std::make_shared<std::vector<uint8_t>>(pcm_v2::kHeaderSize + kFrameBytes);
                pcm_v2::write_header(f->data(), self->_fb_seq, self->_fb_ts,
                                     all_zero ? (uint8_t)pcm_v2::kFlagSilence : (uint8_t)0,
                                     (uint16_t)kFrameBytes);
                std::memcpy(f->data() + pcm_v2::kHeaderSize, self->_pcm_fallback_carry.data(), kFrameBytes);
                self->_fb_seq++;
                self->_fb_ts += (uint32_t)kFrames;
                self->_pcm_fallback_carry.erase(self->_pcm_fallback_carry.begin(),
                                                self->_pcm_fallback_carry.begin() + kFrameBytes);
                fallback_frames.push_back(std::move(f));
            }
        }

        for (auto& [peer, info] : self->_playing_peer_list) {
            if (!info->playing) {
                continue;
            }
            if (info->proto_version >= 2) {
                if ((!is_opus && info->codec == 0) || (is_opus && info->codec == 1)) {
                    self->send_v2_frame_to_peer(info, frame_copy);
                } else if (info->codec == 0) {
                    for (const auto& ff : fallback_frames) {
                        self->send_v2_frame_to_peer(info, ff);
                    }
                }
            } else {
                // Old phone (v1): bare PCM split into 1464 B datagrams. Opus frames use the
                // decoded 16-bit PCM payload; PCM frames use the payload inside frame_copy.
                if (is_opus) {
                    if (pcm_copy) {
                        self->send_udp_chunks_to_peer(info, pcm_copy, 0, pcm_copy->size());
                    }
                } else if (frame_copy->size() > pcm_v2::kHeaderSize) {
                    self->send_udp_chunks_to_peer(info, frame_copy, pcm_v2::kHeaderSize,
                                                  frame_copy->size() - pcm_v2::kHeaderSize);
                }
            }
        }
    });
}

std::string network_manager::get_codec_notice() const
{
    std::lock_guard<std::mutex> lock(_notice_mutex);
    return _codec_notice;
}

uint32_t network_manager::get_peer_stats(int which) const
{
    if (which < 0 || which > 5) {
        return 0;
    }
    std::lock_guard<std::mutex> lock(_notice_mutex);
    return _peer_stats_cache[which];
}

void network_manager::update_drift_feedback(const uint32_t stats[6])
{
    if (!_drift_control_enabled.load(std::memory_order_acquire)) {
        return; // capture framer has no variable-rate resampler in this server run
    }
    // New v2 phones send: [0] buffered_tenths_ms, [5] jitter target ms. Old phones leave [5]=0,
    // which disables drift control (and keeps the old [0] meaning untouched).
    const int target_ms = (int)stats[5];
    if (target_ms < 5 || target_ms > 80) {
        return;
    }
    const double buffered_ms = (double)stats[0] / 10.0;
    const double err = buffered_ms - (double)target_ms;
    int drift = _drift_ppm.load(std::memory_order_relaxed);
    const int before = drift;
    if (err > 1.5) {
        drift += (int)std::clamp(err * 2.0, 1.0, 12.0);
    } else if (err < -1.5) {
        drift += (int)std::clamp(err * 2.0, -12.0, -1.0);
    }
    drift = std::clamp(drift, -300, 300);
    if (drift != before) {
        _drift_ppm.store(drift, std::memory_order_relaxed);
        spdlog::debug("{} buffered={:.1f}ms target={}ms -> drift_ppm={}", __func__, buffered_ms,
                      target_ms, drift);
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
