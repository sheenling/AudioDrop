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

#ifdef _WINDOWS

#include "audio_manager.hpp"
#include "client.pb.h"
#include "network_manager.hpp"

#include <spdlog/spdlog.h>
#include <spdlog/fmt/fmt.h>
#include <wil/com.h>
#include <iostream>
#include <vector>
#include <cstdlib>

#include <initguid.h>
#include <Mmdeviceapi.h>
#include <Functiondiscoverykeys_devpkey.h>
#include <Audioclient.h>
#include <Audiopolicy.h>
#include <timeapi.h>

#pragma comment(lib, "winmm.lib")

using namespace io::github::mkckr0::audio_share_app::pb;

std::string to_string(PWAVEFORMATEX pFormat)
{
    std::ostringstream ss;
    ss << "\twFormatTag: ";
    switch (pFormat->wFormatTag) {
    case WAVE_FORMAT_PCM:
        ss << "WAVE_FORMAT_PCM";
        break;
    case WAVE_FORMAT_IEEE_FLOAT:
        ss << "WAVE_FORMAT_IEEE_FLOAT";
        break;
    case WAVE_FORMAT_EXTENSIBLE:
        ss << "WAVE_FORMAT_EXTENSIBLE";
        break;
    default:
        ss << pFormat->wFormatTag;
        break;
    }
    ss << "\n"
       << "\tnChannels: " << pFormat->nChannels << "\n"
       << "\tnSamplesPerSec: " << pFormat->nSamplesPerSec << "\n"
       << "\tnAvgBytesPerSec: " << pFormat->nAvgBytesPerSec << "\n"
       << "\tnBlockAlign: " << pFormat->nBlockAlign << "\n"
       << "\twBitsPerSample: " << pFormat->wBitsPerSample << "\n"
       << "\tcbSize: " << pFormat->cbSize << "\n";
    if (pFormat->wFormatTag == WAVE_FORMAT_EXTENSIBLE) {
        auto pFormatExt = (PWAVEFORMATEXTENSIBLE)pFormat;
        ss << "\tSamples.wValidBitsPerSample: " << pFormatExt->Samples.wValidBitsPerSample << "\n"
           << "\tSamples.wSamplesPerBlock: " << pFormatExt->Samples.wSamplesPerBlock << "\n"
           << "\tdwChannelMask: " << pFormatExt->dwChannelMask << "\n"
           << "\tSubFormat: ";
        if (pFormatExt->SubFormat == KSDATAFORMAT_SUBTYPE_PCM) {
            ss << "KSDATAFORMAT_SUBTYPE_PCM" << "\n";
        } else if (pFormatExt->SubFormat == KSDATAFORMAT_SUBTYPE_IEEE_FLOAT) {
            ss << "KSDATAFORMAT_SUBTYPE_IEEE_FLOAT" << "\n";
        } else {
            WCHAR lpsz[sizeof(GUID)];
            StringFromGUID2(pFormatExt->SubFormat, lpsz, sizeof(GUID));
            ss << wchars_to_mbs(lpsz) << "\n";
        }
    }
    return ss.str();
}

std::wstring to_wstring(PWAVEFORMATEX pFormat)
{
    return mbs_to_wchars(to_string(pFormat));
}

template <>
struct fmt::formatter<WAVEFORMATEX> : fmt::formatter<std::string_view> {
    auto format(WAVEFORMATEX& wave_format, format_context& ctx) const
    {
        return formatter<std::string_view>::format(to_string(&wave_format), ctx);
    }
};

static void set_format(std::shared_ptr<AudioFormat>& _format, PWAVEFORMATEX pFormat);
static std::string get_device_name(IPropertyStore* pProp);

namespace detail {

audio_manager_impl::audio_manager_impl()
    : _com_initialized(SUCCEEDED(CoInitializeEx(nullptr, COINIT::COINIT_MULTITHREADED)))
{
}

audio_manager_impl::~audio_manager_impl()
{
    if (_com_initialized) {
        CoUninitialize();
    }
}

} // namespace detail

void audio_manager::do_loopback_recording(std::shared_ptr<network_manager> network_manager, const capture_config& config)
{
    spdlog::info("endpoint_id: {}", config.endpoint_id);
    spdlog::info("capture source: {}", config.loopback ? "render endpoint (loopback)" : "recording endpoint (input)");

    HRESULT hr;

    const EDataFlow data_flow = config.loopback ? eRender : eCapture;
    const DWORD stream_flags = config.loopback ? AUDCLNT_STREAMFLAGS_LOOPBACK : 0;

    auto pEnumerator = wil::CoCreateInstance<MMDeviceEnumerator, IMMDeviceEnumerator>();

    wil::com_ptr<IMMDevice> pEndpoint;
    if (config.endpoint_id.empty() || config.endpoint_id == "default") {
        hr = pEnumerator->GetDefaultAudioEndpoint(data_flow, eConsole, &pEndpoint);
        if (FAILED(hr)) {
            spdlog::error("GetDefaultAudioEndpoint failed hr={} error={}", hr, str_win_err(HRESULT_CODE(hr)));
            set_capture_error(config.loopback ? "no default playback device is available"
                                              : "no default recording device is available");
            return;
        }
    } else {
        hr = pEnumerator->GetDevice(mbs_to_wchars(config.endpoint_id).c_str(), &pEndpoint);
        if (FAILED(hr)) {
            spdlog::error("GetDevice failed hr={} error={}", hr, str_win_err(HRESULT_CODE(hr)));
            set_capture_error("the selected audio device is no longer available");
            return;
        }
    }

    wil::com_ptr<IPropertyStore> pProps;
    hr = pEndpoint->OpenPropertyStore(STGM_READ, &pProps);
    if (FAILED(hr)) {
        spdlog::warn("OpenPropertyStore failed hr={}; using the endpoint id as its name", hr);
        pProps = nullptr;
    }
    auto device_name = pProps ? get_device_name(pProps.get()) : config.endpoint_id;
    spdlog::info("select audio endpoint: {}", device_name);

    wil::com_ptr<IAudioClient> pAudioClient;
    hr = pEndpoint->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr, (void**)&pAudioClient);
    if (FAILED(hr)) {
        spdlog::error("IAudioClient::Activate failed hr={} error={}", hr, str_win_err(HRESULT_CODE(hr)));
        set_capture_error("the audio device could not be opened");
        return;
    }

    wil::unique_cotaskmem_ptr<WAVEFORMATEX> pMixFormat;
    hr = pAudioClient->GetMixFormat(wil::out_param(pMixFormat));
    if (FAILED(hr) || !pMixFormat) {
        // The mix format is the starting point for every following step, so this one is fatal to the
        // session — but it is reported through the UI, not by terminating the process.
        spdlog::error("GetMixFormat failed hr={} error={}", hr, str_win_err(HRESULT_CODE(hr)));
        set_capture_error("the audio device did not report a usable format");
        return;
    }
    spdlog::info("default mix format:\n{}", *pMixFormat);

    wil::unique_cotaskmem_ptr<WAVEFORMATEX> pCaptureFormat;
    if (pMixFormat->wFormatTag == WAVE_FORMAT_EXTENSIBLE) {
        pCaptureFormat.reset((PWAVEFORMATEX)CoTaskMemAlloc(sizeof(WAVEFORMATEXTENSIBLE)));
        std::memcpy(pCaptureFormat.get(), pMixFormat.get(), sizeof(WAVEFORMATEXTENSIBLE));
    } else {
        pCaptureFormat = wil::make_unique_cotaskmem<WAVEFORMATEX>(*pMixFormat);
    }
    
    if (config.encoding == encoding_t::encoding_invalid) {
        spdlog::error("invalid encoding");
        set_capture_error("the requested sample format is not valid");
        return;
    } else if (config.encoding != encoding_t::encoding_default) {
        if (pCaptureFormat->wFormatTag == WAVE_FORMAT_EXTENSIBLE) {
            ((PWAVEFORMATEXTENSIBLE)pCaptureFormat.get())->SubFormat = config.encoding == encoding_t::encoding_f32 ? KSDATAFORMAT_SUBTYPE_IEEE_FLOAT : KSDATAFORMAT_SUBTYPE_PCM;
        } else {
            pCaptureFormat->wFormatTag = config.encoding == encoding_t::encoding_f32 ? WAVE_FORMAT_IEEE_FLOAT : WAVE_FORMAT_PCM;
        }
        switch (config.encoding) {
        case encoding_t::encoding_f32:
            pCaptureFormat->wBitsPerSample = 32;
            break;
        case encoding_t::encoding_s8:
            pCaptureFormat->wBitsPerSample = 8;
            break;
        case encoding_t::encoding_s16:
            pCaptureFormat->wBitsPerSample = 16;
            break;
        case encoding_t::encoding_s24:
            pCaptureFormat->wBitsPerSample = 24;
            break;
        case encoding_t::encoding_s32:
            pCaptureFormat->wBitsPerSample = 32;
            break;
        default:
            break;
        }
        if (pCaptureFormat->wFormatTag == WAVE_FORMAT_EXTENSIBLE) {
            ((PWAVEFORMATEXTENSIBLE)pCaptureFormat.get())->Samples.wValidBitsPerSample = pCaptureFormat->wBitsPerSample;
        }
    }
    if (config.channels) {
        pCaptureFormat->nChannels = config.channels;
    }
    pCaptureFormat->nBlockAlign = pCaptureFormat->wBitsPerSample * pCaptureFormat->nChannels / 8;
    if (config.sample_rate) {
        pCaptureFormat->nSamplesPerSec = config.sample_rate;
    }
    pCaptureFormat->nAvgBytesPerSec = pCaptureFormat->nSamplesPerSec * pCaptureFormat->nBlockAlign;

    spdlog::info("request capture format:\n{}", *pCaptureFormat);

    // Recorded for the UI when the device rejects the explicitly selected encoding/channels/rate.
    // WASAPI shared-mode loopback only accepts the device mix format (system limit); without
    // this note the fallback would be silent and look like a bug.
    std::string requested_note;
    if (config.encoding != encoding_t::encoding_default || config.channels || config.sample_rate) {
        std::string channels_text = std::to_string(pCaptureFormat->nChannels) + "ch";
        if (pCaptureFormat->nChannels == 1) {
            channels_text = "mono";
        } else if (pCaptureFormat->nChannels == 2) {
            channels_text = "stereo";
        }
        requested_note = fmt::format("{} Hz / {} / {} bit",
            pCaptureFormat->nSamplesPerSec, channels_text, pCaptureFormat->wBitsPerSample);
    }
    if (requested_note.empty()) {
        // Everything set to "follow device" should not reach the fallback branch; avoid empty parens if it does.
        requested_note = fmt::format("{} Hz / {} ch / {} bit",
            pCaptureFormat->nSamplesPerSec, pCaptureFormat->nChannels, pCaptureFormat->wBitsPerSample);
    }

    // check format is valid
    wil::unique_cotaskmem_ptr<WAVEFORMATEX> pClosestMatchFormat;
    hr = pAudioClient->IsFormatSupported(AUDCLNT_SHAREMODE_SHARED, pCaptureFormat.get(), wil::out_param(pClosestMatchFormat));
    if (hr == AUDCLNT_E_UNSUPPORTED_FORMAT) {
        // Shared mode always accepts the endpoint's mix format, but it may reject a converted one —
        // microphones in particular only offer their native format. Falling back keeps the capture
        // thread alive; returning here used to look like "running but no audio" in the UI.
        spdlog::warn("the requested capture format is not supported, using the device mix format");
        if (pMixFormat->wFormatTag == WAVE_FORMAT_EXTENSIBLE) {
            pCaptureFormat.reset((PWAVEFORMATEX)CoTaskMemAlloc(sizeof(WAVEFORMATEXTENSIBLE)));
            std::memcpy(pCaptureFormat.get(), pMixFormat.get(), sizeof(WAVEFORMATEXTENSIBLE));
        } else {
            pCaptureFormat = wil::make_unique_cotaskmem<WAVEFORMATEX>(*pMixFormat);
        }
        {
            // Keep the network/UI threads from Serializing a half-written format mid-set.
            std::lock_guard<std::mutex> lock(_format_mutex);
            set_format(_format, pCaptureFormat.get());
        }
        set_format_notice(fmt::format(
            "The requested format ({}) is not supported in shared mode; using the device mix format ({} Hz / {} ch / {} bit)",
            requested_note, pCaptureFormat->nSamplesPerSec, pCaptureFormat->nChannels, pCaptureFormat->wBitsPerSample));
    }
    else if (hr == S_FALSE) {
        spdlog::warn("the specified capture format is not supported, using a similar format");
        pCaptureFormat = std::move(pClosestMatchFormat);
        set_format_notice(fmt::format(
            "The requested format ({}) is not supported exactly; using the closest match ({} Hz / {} ch / {} bit)",
            requested_note, pCaptureFormat->nSamplesPerSec, pCaptureFormat->nChannels, pCaptureFormat->wBitsPerSample));
    }
    else if (hr == S_OK) {
        spdlog::info("the specified capture format is supported");
    }
    else {
        spdlog::error("IsFormatSupported failed hr={} error={}", hr, str_win_err(HRESULT_CODE(hr)));
        set_capture_error(str_win_err(HRESULT_CODE(hr)));
        return;
    }

    {
        std::lock_guard<std::mutex> lock(_format_mutex);
        set_format(_format, pCaptureFormat.get());
    }
    // Deliberately NOT setting _format_ready here: the negotiated format is only a request and
    // the device may still reject Initialize (exclusive mode, unplugged). Setting it early lets
    // the phone build a track, send cmd_start_play, and receive zero bytes — connected but
    // silent. Only a successful Start() sets it (see bottom of file).

    constexpr int REFTIMES_PER_MILLISEC = 10000;

    REFERENCE_TIME hnsDefaultDevicePeriod = 0;
    REFERENCE_TIME hnsMinimumDevicePeriod = 0;
    hr = pAudioClient->GetDevicePeriod(&hnsDefaultDevicePeriod, &hnsMinimumDevicePeriod);
    if (FAILED(hr)) {
        spdlog::error("GetDevicePeriod failed hr={} error={}", hr, str_win_err(HRESULT_CODE(hr)));
        set_capture_error(str_win_err(HRESULT_CODE(hr)));
        return;
    }

    // In shared mode the engine hands out one packet per default device period. Poll at exactly
    // that rate: polling faster only adds wake-ups (the old code polled at the 3 ms minimum and
    // often found nothing), polling slower clumps packets. Clamp pathological values so a broken
    // driver cannot make the poll 50 ms or 1 ms.
    REFERENCE_TIME hnsPollPeriod = hnsDefaultDevicePeriod;
    if (hnsPollPeriod <= 0 || hnsPollPeriod < hnsMinimumDevicePeriod) {
        hnsPollPeriod = hnsMinimumDevicePeriod;
    }
    if (hnsPollPeriod > 10 * REFTIMES_PER_MILLISEC) {
        hnsPollPeriod = 10 * REFTIMES_PER_MILLISEC;
    }
    // A driver that reports 0 for both periods would otherwise make duration == 0 below: the
    // timer would be re-armed with a deadline in the past and the loop would spin at 100 % of a
    // core — the opposite of what this clamp is here for.
    if (hnsPollPeriod < REFTIMES_PER_MILLISEC) {
        hnsPollPeriod = REFTIMES_PER_MILLISEC;
    }

    // Keep at least three poll periods of buffer, and never less than four minimum periods (the
    // previous size). The loop drains every ready packet every poll, so this buffer is slack
    // against a late wake — it is not added latency. At 48 kHz / 16-bit stereo three periods is
    // a few kilobytes, and a one-second buffer (what this replaced) let the engine overwrite
    // audio nobody had read yet.
    REFERENCE_TIME hnsRequestedDuration = hnsMinimumDevicePeriod * 4;
    if (hnsRequestedDuration < hnsPollPeriod * 3) {
        hnsRequestedDuration = hnsPollPeriod * 3;
    }
    hr = pAudioClient->Initialize(AUDCLNT_SHAREMODE_SHARED, stream_flags, hnsRequestedDuration, 0, pCaptureFormat.get(), nullptr);
    if (FAILED(hr)) {
        // AUDCLNT_E_DEVICE_IN_USE is the common one here: another app holds the endpoint in
        // exclusive mode. It used to kill the process.
        spdlog::error("IAudioClient::Initialize failed hr={} error={}", hr, str_win_err(HRESULT_CODE(hr)));
        set_capture_error(hr == AUDCLNT_E_DEVICE_IN_USE
                              ? "the audio device is in use by another application"
                              : str_win_err(HRESULT_CODE(hr)));
        return;
    }

    UINT32 bufferFrameCount {};
    hr = pAudioClient->GetBufferSize(&bufferFrameCount);
    if (FAILED(hr)) {
        // Failure here is not fatal; the value is only logged. Calling exit(-1) from the capture
        // thread killed the process from a place the UI could not even report.
        spdlog::warn("GetBufferSize failed hr={} error={}", hr, str_win_err(HRESULT_CODE(hr)));
    }

    spdlog::info("buffer size: {}", bufferFrameCount);

    wil::com_ptr<IAudioCaptureClient> pCaptureClient;
    hr = pAudioClient->GetService(__uuidof(IAudioCaptureClient), (void**)&pCaptureClient);
    if (FAILED(hr)) {
        spdlog::error("GetService(IAudioCaptureClient) failed hr={} error={}", hr, str_win_err(HRESULT_CODE(hr)));
        set_capture_error(str_win_err(HRESULT_CODE(hr)));
        return;
    }

    hr = pAudioClient->Start();
    if (FAILED(hr)) {
        spdlog::error("IAudioClient::Start failed hr={} error={}", hr, str_win_err(HRESULT_CODE(hr)));
        set_capture_error(str_win_err(HRESULT_CODE(hr)));
        return;
    }
    // The device is actually producing data now: only from here on can format requests be
    // answered, avoiding "connected but receiving zero bytes".
    _format_ready.store(true, std::memory_order_release);

    const std::chrono::milliseconds duration { hnsPollPeriod / REFTIMES_PER_MILLISEC };
    spdlog::info("device period: {}ms poll ({}ms default, {}ms minimum)",
                 duration.count(), hnsDefaultDevicePeriod / REFTIMES_PER_MILLISEC,
                 hnsMinimumDevicePeriod / REFTIMES_PER_MILLISEC);

    // Asio's waitable timer is still rounded to the system timer quantum, which is ~15.6 ms by
    // default. On Windows 10+ this request only affects our own process. Without it every poll
    // overslept by up to 15.6 ms, so 10 ms audio arrived in clumps — the measured p99 packet gap
    // was 16.3 ms. With 1 ms resolution the wait ends on the engine period instead.
    timeBeginPeriod(1);

#ifdef DEBUG
    UINT32 frame_count = 0;
    int seconds {};
#endif

    using namespace std::chrono_literals;
    asio::steady_timer timer(*network_manager->_ioc);
    std::error_code ec;

    // Advance the deadline by exactly one period and drain everything that is ready. Re-arming
    // from the expired deadline (the old `expiry() + duration`) let a missed period fire a burst
    // of immediate waits and busy-poll GetNextPacketSize; `expires_after(now + duration)` would
    // instead add the processing time on every wake and slowly fall behind the engine. Resyncing
    // only after a full missed period keeps the long-term rate exact without either failure mode.
    auto next_poll = std::chrono::steady_clock::now() + duration;

    do {
        timer.expires_at(next_poll);
        timer.wait(ec);
        if (ec) {
            break;
        }

        bool capture_failed = false;
        for (;;) {
            UINT32 next_packet_size = 0;
            hr = pCaptureClient->GetNextPacketSize(&next_packet_size);
            if (FAILED(hr)) {
                // AUDCLNT_E_DEVICE_INVALIDATED means the endpoint was unplugged, disabled or the audio
                // service restarted. Microsoft documents this as recoverable, and killing the process
                // here meant "unplug the headphones" closed the whole app. Report it and stop the
                // capture thread; the user restarts from the UI.
                spdlog::error("GetNextPacketSize failed hr={} error={}", hr, str_win_err(HRESULT_CODE(hr)));
                set_capture_error(hr == AUDCLNT_E_DEVICE_INVALIDATED
                                      ? "capture device was unplugged or disabled"
                                      : str_win_err(HRESULT_CODE(hr)));
                capture_failed = true;
                break;
            }

            if (next_packet_size == 0) {
                break;
            }

            BYTE* pData {};
            UINT32 numFramesAvailable {};
            DWORD dwFlags {};

            hr = pCaptureClient->GetBuffer(&pData, &numFramesAvailable, &dwFlags, nullptr, nullptr);
            if (FAILED(hr)) {
                spdlog::error("GetBuffer failed hr={} error={}", hr, str_win_err(HRESULT_CODE(hr)));
                set_capture_error(hr == AUDCLNT_E_DEVICE_INVALIDATED
                                      ? "capture device was unplugged or disabled"
                                      : str_win_err(HRESULT_CODE(hr)));
                capture_failed = true;
                break;
            }

            int bytes_per_frame = pCaptureFormat->nBlockAlign;
            size_t count = numFramesAvailable * bytes_per_frame;

            // AUDCLNT_BUFFERFLAGS_SILENT means the buffer contents are undefined. Forwarding them
            // sends whatever was left in the engine's memory (a click, or a DC step in 8-bit);
            // dropping the block lets the phone's 40 ms starvation path write true silence instead.
            if (numFramesAvailable > 0 && !(dwFlags & AUDCLNT_BUFFERFLAGS_SILENT)) {
                network_manager->broadcast_audio_data((const char*)pData, count, pCaptureFormat->nBlockAlign);
            }

#ifdef DEBUG
            frame_count += numFramesAvailable;
            seconds = frame_count / pCaptureFormat->nSamplesPerSec;
            // spdlog::trace("numFramesAvailable: {}, seconds: {}", numFramesAvailable, seconds);
#endif // DEBUG

            hr = pCaptureClient->ReleaseBuffer(numFramesAvailable);
            if (FAILED(hr)) {
                spdlog::error("ReleaseBuffer failed hr={} error={}", hr, str_win_err(HRESULT_CODE(hr)));
                set_capture_error(hr == AUDCLNT_E_DEVICE_INVALIDATED
                                      ? "capture device was unplugged or disabled"
                                      : str_win_err(HRESULT_CODE(hr)));
                capture_failed = true;
                break;
            }
        }
        if (capture_failed) {
            break;
        }

        next_poll += duration;
        auto now = std::chrono::steady_clock::now();
        if (next_poll <= now) {
            next_poll = now + duration;
        }
    } while (!_stopped);

    timeEndPeriod(1);

    // Capture ended (error or stop). Revoke format availability so the phone can't request a
    // format that no longer produces data; it then gets the explicit "PC is not capturing yet" notice.
    _format_ready.store(false, std::memory_order_release);
}

static audio_manager::endpoint_list_t enum_endpoints(EDataFlow flow)
{
    HRESULT hr {};

    audio_manager::endpoint_list_t endpoint_list;

    auto pEnumerator = wil::CoCreateInstance<MMDeviceEnumerator, IMMDeviceEnumerator>();

    wil::com_ptr<IMMDeviceCollection> pCollection;
    hr = pEnumerator->EnumAudioEndpoints(flow, DEVICE_STATE_ACTIVE, &pCollection);
    if (FAILED(hr)) {
        // Enumeration is a UI action (refresh / startup), so it must degrade to "no devices" instead of
        // calling exit(-1). A misbehaving driver or an unplugged USB sound card used to close the app.
        spdlog::error("EnumAudioEndpoints failed hr={} error={}", hr, str_win_err(HRESULT_CODE(hr)));
        // Free function, so there is no capture-error slot to write; the UI simply gets an empty
        // list and the reason lands in the log.
        return endpoint_list;
    }

    UINT count {};
    hr = pCollection->GetCount(&count);
    if (FAILED(hr)) {
        spdlog::error("GetCount failed hr={} error={}", hr, str_win_err(HRESULT_CODE(hr)));
        return endpoint_list;
    }

    for (UINT i = 0; i < count; ++i) {
        wil::com_ptr<IMMDevice> pEndpoint;
        if (FAILED(pCollection->Item(i, &pEndpoint))) {
            continue;   // one bad endpoint must not hide the others
        }

        wil::unique_cotaskmem_ptr<WCHAR> pwszID;
        if (FAILED(pEndpoint->GetId(wil::out_param(pwszID)))) {
            continue;
        }
        auto endpoint_id = wchars_to_mbs((LPWSTR)pwszID.get());

        wil::com_ptr<IPropertyStore> pProps;
        if (FAILED(pEndpoint->OpenPropertyStore(STGM_READ, &pProps))) {
            // The id is still usable; only the pretty name is missing.
            endpoint_list.emplace_back(endpoint_id, endpoint_id);
            continue;
        }

        auto name = get_device_name(pProps.get());

        endpoint_list.emplace_back(endpoint_id, name);
    }

    return endpoint_list;
}

static std::string default_endpoint_id(EDataFlow flow)
{
    HRESULT hr {};

    auto pEnumerator = wil::CoCreateInstance<MMDeviceEnumerator, IMMDeviceEnumerator>();

    wil::com_ptr<IMMDevice> pEndpoint;
    hr = pEnumerator->GetDefaultAudioEndpoint(flow, eConsole, &pEndpoint);
    if (FAILED(hr)) {
        // ERROR_NOT_FOUND (no such device) is the ordinary case on a machine without a mic; any
        // other HRESULT is also handled here rather than ending the process.
        spdlog::info("GetDefaultAudioEndpoint failed hr={}", hr);
        return {};
    }

    wil::unique_cotaskmem_ptr<WCHAR> pwszID;
    hr = pEndpoint->GetId(wil::out_param(pwszID));
    if (FAILED(hr)) {
        spdlog::error("GetId failed hr={} error={}", hr, str_win_err(HRESULT_CODE(hr)));
        return {};
    }

    return wchars_to_mbs((LPWSTR)pwszID.get());
}

audio_manager::endpoint_list_t audio_manager::get_endpoint_list()
{
    return enum_endpoints(eRender);
}

audio_manager::endpoint_list_t audio_manager::get_input_endpoint_list()
{
    return enum_endpoints(eCapture);
}

std::string audio_manager::get_default_endpoint()
{
    return default_endpoint_id(eRender);
}

std::string audio_manager::get_input_default_endpoint()
{
    return default_endpoint_id(eCapture);
}


static void set_format(std::shared_ptr<AudioFormat>& _format, PWAVEFORMATEX pFormat)
{
    auto encoding = AudioFormat_Encoding_ENCODING_INVALID;
    if (pFormat->wFormatTag == WAVE_FORMAT_PCM || pFormat->wFormatTag == WAVE_FORMAT_EXTENSIBLE && PWAVEFORMATEXTENSIBLE(pFormat)->SubFormat == KSDATAFORMAT_SUBTYPE_PCM) {
        switch (pFormat->wBitsPerSample) {
        case 8:
            encoding = AudioFormat_Encoding_ENCODING_PCM_8BIT;
            break;
        case 16:
            encoding = AudioFormat_Encoding_ENCODING_PCM_16BIT;
            break;
        case 24:
            encoding = AudioFormat_Encoding_ENCODING_PCM_24BIT;
            break;
        case 32:
            encoding = AudioFormat_Encoding_ENCODING_PCM_32BIT;
            break;
        }
        _format->set_encoding(encoding);
    }
    if (pFormat->wFormatTag == WAVE_FORMAT_IEEE_FLOAT || pFormat->wFormatTag == WAVE_FORMAT_EXTENSIBLE && PWAVEFORMATEXTENSIBLE(pFormat)->SubFormat == KSDATAFORMAT_SUBTYPE_IEEE_FLOAT) {
        encoding = AudioFormat_Encoding_ENCODING_PCM_FLOAT;
    }
    _format->set_encoding(encoding);
    _format->set_channels(pFormat->nChannels);
    _format->set_sample_rate((int32_t)pFormat->nSamplesPerSec);

    spdlog::info("result capture format:\n{}", *pFormat);
    spdlog::info("AudioFormat:\n{}", _format->DebugString());
}

static std::string get_device_name(IPropertyStore* pProp)
{
    std::string name = "[Speakers]";
    if (!pProp) {
        return name;
    }
    wil::unique_prop_variant varName;
    if (FAILED(pProp->GetValue(PKEY_Device_FriendlyName, &varName))) {
        return name;
    }
    if (varName.vt == VT_LPWSTR) {
        name = wchars_to_mbs(varName.pwszVal);
    }
    return name;
}


std::string wchars_to_mbs(const std::wstring& src)
{
    UINT cp = GetACP();
    int n = WideCharToMultiByte(cp, 0, src.data(), (int)src.size(), nullptr, 0, nullptr, nullptr);

    std::vector<char> buf(n);
    WideCharToMultiByte(cp, 0, src.data(), (int)src.size(), buf.data(), (int)buf.size(), nullptr, nullptr);
    std::string dst(buf.data(), buf.size());
    return dst;
}

std::string wchars_to_utf8(const std::wstring& src)
{
    UINT cp = CP_UTF8;
    int n = WideCharToMultiByte(cp, 0, src.data(), (int)src.size(), nullptr, 0, nullptr, nullptr);

    std::vector<char> buf(n);
    WideCharToMultiByte(cp, 0, src.data(), (int)src.size(), buf.data(), (int)buf.size(), nullptr, nullptr);
    std::string dst(buf.data(), buf.size());
    return dst;
}

std::wstring mbs_to_wchars(const std::string& src)
{
    UINT cp = GetACP();
    int n = MultiByteToWideChar(cp, 0, src.data(), (int)src.size(), nullptr, 0);

    std::vector<wchar_t> buf(n);
    MultiByteToWideChar(cp, 0, src.data(), (int)src.size(), buf.data(), (int)buf.size());
    std::wstring dst(buf.data(), buf.size());
    return dst;
}

std::string str_win_err(int err)
{
    LPSTR buf = nullptr;
    FormatMessageA(
        FORMAT_MESSAGE_FROM_SYSTEM | FORMAT_MESSAGE_ALLOCATE_BUFFER,
        nullptr,
        err,
        0,
        (LPSTR)&buf,
        0,
        nullptr);
    std::string msg;
    if (buf) {
        msg.assign(buf);
        LocalFree(buf);
    }
    return msg;
}

std::wstring wstr_win_err(int err)
{
    LPWSTR buf = nullptr;
    FormatMessageW(
        FORMAT_MESSAGE_FROM_SYSTEM | FORMAT_MESSAGE_ALLOCATE_BUFFER,
        nullptr,
        err,
        0,
        (LPWSTR)&buf,
        0,
        nullptr);
    std::wstring msg;
    if (buf) {
        msg.assign(buf);
        LocalFree(buf);
    }
    return msg;
}

#endif // _WINDOWS
