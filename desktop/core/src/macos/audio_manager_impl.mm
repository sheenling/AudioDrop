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

// macOS capture backend for AudioDrop (desktop/core audio_manager).
//
// Two sources, matching the Windows WASAPI backend's two modes:
//   * loopback == true  ("system sound"): ScreenCaptureKit audio-only stream (macOS 13+).
//     The stream asks for 48 kHz / stereo float32, excludes this process's own output
//     (excludesCurrentProcessAudio) so the uplink playback is never fed back, and is given a
//     2x2 px / 1 fps video configuration because ScreenCaptureKit always runs a display
//     pipeline next to the audio tap. Needs the Screen Recording (Screen & System Audio
//     Recording) TCC permission. macOS 12 has no ScreenCaptureKit audio capture: the stream
//     fails to start there with a readable message and microphone mode keeps working.
//   * loopback == false (microphone / line-in): AUHAL input unit on the selected device
//     (or the default input). The unit's client format is set to interleaved float32 at the
//     device's nominal rate with the device's channel count, so the shared pcm_v2::framer does
//     all conversion (channel map, resample to 48 kHz, bit depth, Opus).
//
// Both paths feed the same `pcm_v2::framer` the Windows backend uses and call
// network_manager::broadcast_v2_frame from the framer callback, so the wire format, protocol
// negotiation, Opus fallback and drift control are identical to the Windows build.

#ifdef __APPLE__

#include "audio_manager.hpp"
#include "network_manager.hpp"
#include "pcm_v2.hpp"

#import <AVFoundation/AVFoundation.h>
#import <AudioToolbox/AudioToolbox.h>
#import <AudioUnit/AudioUnit.h>
#import <CoreAudio/CoreAudio.h>
#import <CoreFoundation/CoreFoundation.h>
#import <CoreMedia/CoreMedia.h>
#import <Foundation/Foundation.h>
#include <dispatch/dispatch.h>

#if __has_include(<ScreenCaptureKit/ScreenCaptureKit.h>)
#import <ScreenCaptureKit/ScreenCaptureKit.h>
#define AD_HAVE_SCREEN_CAPTURE_KIT 1
#endif

#include <spdlog/fmt/fmt.h>
#include <spdlog/spdlog.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

using namespace io::github::mkckr0::audio_share_app::pb;

namespace detail {

audio_manager_impl::audio_manager_impl() = default;
audio_manager_impl::~audio_manager_impl() = default;

} // namespace detail

namespace {

// ---------------------------------------------------------------- CoreAudio helpers

std::string cf_to_utf8(CFStringRef s)
{
    if (!s) {
        return {};
    }
    const CFIndex len = CFStringGetLength(s);
    const CFIndex max_size = CFStringGetMaximumSizeForEncoding(len, kCFStringEncodingUTF8) + 1;
    if (max_size <= 1) {
        return {};
    }
    std::string out((size_t)max_size, '\0');
    if (!CFStringGetCString(s, out.data(), max_size, kCFStringEncodingUTF8)) {
        return {};
    }
    out.resize(std::strlen(out.c_str()));
    return out;
}

std::string device_uid(AudioDeviceID dev)
{
    CFStringRef uid = nullptr;
    UInt32 size = sizeof(uid);
    AudioObjectPropertyAddress addr { kAudioDevicePropertyDeviceUID, kAudioObjectPropertyScopeGlobal,
                                      kAudioObjectPropertyElementMain };
    if (AudioObjectGetPropertyData(dev, &addr, 0, nullptr, &size, &uid) != noErr || !uid) {
        return {};
    }
    std::string out = cf_to_utf8(uid);
    CFRelease(uid);
    return out;
}

std::string device_name(AudioDeviceID dev)
{
    CFStringRef name = nullptr;
    UInt32 size = sizeof(name);
    AudioObjectPropertyAddress addr { kAudioObjectPropertyName, kAudioObjectPropertyScopeGlobal,
                                      kAudioObjectPropertyElementMain };
    if (AudioObjectGetPropertyData(dev, &addr, 0, nullptr, &size, &name) == noErr && name) {
        std::string out = cf_to_utf8(name);
        CFRelease(name);
        if (!out.empty()) {
            return out;
        }
    }
    name = nullptr;
    size = sizeof(name);
    addr.mSelector = kAudioDevicePropertyDeviceNameCFString;
    if (AudioObjectGetPropertyData(dev, &addr, 0, nullptr, &size, &name) == noErr && name) {
        std::string out = cf_to_utf8(name);
        CFRelease(name);
        if (!out.empty()) {
            return out;
        }
    }
    return "Audio Device";
}

bool device_is_alive(AudioDeviceID dev)
{
    UInt32 alive = 0;
    UInt32 size = sizeof(alive);
    AudioObjectPropertyAddress addr { kAudioDevicePropertyDeviceIsAlive, kAudioObjectPropertyScopeGlobal,
                                      kAudioObjectPropertyElementMain };
    if (AudioObjectGetPropertyData(dev, &addr, 0, nullptr, &size, &alive) != noErr) {
        return false;
    }
    return alive != 0;
}

/** True when the device has at least one stream in the given scope (input or output). */
bool device_has_streams(AudioDeviceID dev, AudioObjectPropertyScope scope)
{
    AudioObjectPropertyAddress addr { kAudioDevicePropertyStreams, scope, kAudioObjectPropertyElementMain };
    UInt32 size = 0;
    if (AudioObjectGetPropertyDataSize(dev, &addr, 0, nullptr, &size) != noErr) {
        return false;
    }
    return size > 0;
}

int device_channel_count(AudioDeviceID dev, AudioObjectPropertyScope scope)
{
    AudioObjectPropertyAddress addr { kAudioDevicePropertyStreamConfiguration, scope,
                                      kAudioObjectPropertyElementMain };
    UInt32 size = 0;
    if (AudioObjectGetPropertyDataSize(dev, &addr, 0, nullptr, &size) != noErr || size == 0) {
        return 0;
    }
    std::vector<uint8_t> storage(size);
    auto* list = reinterpret_cast<AudioBufferList*>(storage.data());
    if (AudioObjectGetPropertyData(dev, &addr, 0, nullptr, &size, list) != noErr) {
        return 0;
    }
    int total = 0;
    for (UInt32 i = 0; i < list->mNumberBuffers; i++) {
        total += (int)list->mBuffers[i].mNumberChannels;
    }
    return total;
}

double device_nominal_rate(AudioDeviceID dev)
{
    Float64 rate = 0.0;
    UInt32 size = sizeof(rate);
    AudioObjectPropertyAddress addr { kAudioDevicePropertyNominalSampleRate, kAudioObjectPropertyScopeGlobal,
                                      kAudioObjectPropertyElementMain };
    if (AudioObjectGetPropertyData(dev, &addr, 0, nullptr, &size, &rate) != noErr) {
        return 0.0;
    }
    return (double)rate;
}

std::vector<AudioDeviceID> all_devices()
{
    std::vector<AudioDeviceID> out;
    AudioObjectPropertyAddress addr { kAudioHardwarePropertyDevices, kAudioObjectPropertyScopeGlobal,
                                      kAudioObjectPropertyElementMain };
    UInt32 size = 0;
    if (AudioObjectGetPropertyDataSize(kAudioObjectSystemObject, &addr, 0, nullptr, &size) != noErr || size == 0) {
        return out;
    }
    out.resize(size / sizeof(AudioDeviceID));
    if (AudioObjectGetPropertyData(kAudioObjectSystemObject, &addr, 0, nullptr, &size, out.data()) != noErr) {
        out.clear();
    }
    return out;
}

AudioDeviceID default_device(bool input)
{
    AudioObjectPropertyAddress addr { input ? kAudioHardwarePropertyDefaultInputDevice
                                            : kAudioHardwarePropertyDefaultOutputDevice,
                                      kAudioObjectPropertyScopeGlobal, kAudioObjectPropertyElementMain };
    AudioDeviceID dev = kAudioObjectUnknown;
    UInt32 size = sizeof(dev);
    if (AudioObjectGetPropertyData(kAudioObjectSystemObject, &addr, 0, nullptr, &size, &dev) != noErr) {
        return kAudioObjectUnknown;
    }
    return dev;
}

/** Resolves a stored endpoint id (device UID) or "default" to a live AudioDeviceID. */
AudioDeviceID resolve_device(const std::string& endpoint_id, bool input)
{
    if (endpoint_id.empty() || endpoint_id == "default") {
        return default_device(input);
    }
    CFStringRef cf = CFStringCreateWithCString(kCFAllocatorDefault, endpoint_id.c_str(), kCFStringEncodingUTF8);
    if (!cf) {
        return kAudioObjectUnknown;
    }
    AudioDeviceID dev = kAudioObjectUnknown;
    AudioValueTranslation tr { &cf, sizeof(cf), &dev, sizeof(dev) };
    UInt32 size = sizeof(tr);
    AudioObjectPropertyAddress addr { kAudioHardwarePropertyTranslateUIDToDevice, kAudioObjectPropertyScopeGlobal,
                                      kAudioObjectPropertyElementMain };
    const OSStatus st = AudioObjectGetPropertyData(kAudioObjectSystemObject, &addr, 0, nullptr, &size, &tr);
    CFRelease(cf);
    if (st != noErr) {
        return kAudioObjectUnknown;
    }
    return dev;
}

audio_manager::endpoint_list_t enum_endpoints(bool input)
{
    audio_manager::endpoint_list_t list;
    const AudioObjectPropertyScope scope = input ? kAudioObjectPropertyScopeInput : kAudioObjectPropertyScopeOutput;
    const AudioDeviceID def = default_device(input);

    auto append = [&list, scope](AudioDeviceID dev) {
        if (dev == kAudioObjectUnknown || !device_is_alive(dev) || !device_has_streams(dev, scope)) {
            return;
        }
        std::string uid = device_uid(dev);
        if (uid.empty()) {
            return;
        }
        std::string name = device_name(dev);
        list.emplace_back(uid, name.empty() ? uid : name);
    };

    // Default device first: the UI marks it with a star and it is the one "default" resolves to.
    append(def);
    const std::string def_uid = list.empty() ? std::string() : list.front().first;
    for (AudioDeviceID dev : all_devices()) {
        if (!def_uid.empty() && device_uid(dev) == def_uid) {
            continue;
        }
        append(dev);
    }
    return list;
}

// ---------------------------------------------------------------- capture session plumbing

struct capture_state {
    std::mutex mutex;
    std::string error;
    std::atomic_bool failed { false };

    /** Records the first failure only; later failures are usually consequences of the first. */
    void fail(const std::string& message)
    {
        if (failed.exchange(true, std::memory_order_acq_rel)) {
            return;
        }
        std::lock_guard<std::mutex> lock(mutex);
        error = message;
    }

    std::string get_error()
    {
        std::lock_guard<std::mutex> lock(mutex);
        return error;
    }
};

class capture_session {
public:
    explicit capture_session(std::shared_ptr<capture_state> state)
        : _state(std::move(state))
    {
    }
    virtual ~capture_session() = default;

    /** Starts the capture; on failure fills `err` with a message the UI can show. A set
     *  `cancel` flag aborts permission / stream-start waits promptly so stop() never stalls. */
    virtual bool start(std::string& err, const std::atomic_bool* cancel) = 0;
    /** Stops and releases the capture; may be called after a failed start too. */
    virtual void stop() = 0;
    /** Polls deferred callback failures from the capture thread (never from a realtime callback). */
    virtual void poll() {}

protected:
    std::shared_ptr<capture_state> _state;
};

/** Waits for `sem` in 50 ms slices so a stop request can cancel a TCC / ScreenCaptureKit wait. */
bool wait_semaphore(dispatch_semaphore_t sem, int seconds, const std::atomic_bool* cancel, bool& cancelled)
{
    cancelled = false;
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(seconds);
    for (;;) {
        if (cancel && cancel->load(std::memory_order_acquire)) {
            cancelled = true;
            return false;
        }
        const auto now = std::chrono::steady_clock::now();
        if (now >= deadline) {
            return false;
        }
        const auto left_ms =
            std::chrono::duration_cast<std::chrono::milliseconds>(deadline - now).count();
        const int64_t slice_ms = std::min<int64_t>(50, std::max<int64_t>(1, left_ms));
        if (dispatch_semaphore_wait(sem, dispatch_time(DISPATCH_TIME_NOW, slice_ms * NSEC_PER_MSEC)) == 0) {
            return true;
        }
    }
}

} // namespace

// ---------------------------------------------------------------- system audio (ScreenCaptureKit)

#ifdef AD_HAVE_SCREEN_CAPTURE_KIT

struct sck_ctx {
    std::shared_ptr<pcm_v2::framer> framer;
    std::shared_ptr<capture_state> state;
    std::vector<float> stereo;
    std::atomic_bool stopping { false };
    std::atomic_bool logged_format { false };
};

/** Receives ScreenCaptureKit's audio-only stream: CMSampleBuffer float32 PCM -> framer.push(). */
API_AVAILABLE(macos(13.0))
@interface ADSystemAudioCapture : NSObject <SCStreamOutput, SCStreamDelegate>
- (instancetype)initWithFramer:(std::shared_ptr<pcm_v2::framer>)framer
                         state:(std::shared_ptr<capture_state>)state;
- (void)startWithCompletion:(void (^)(BOOL ok, NSString* _Nullable error))completion;
- (void)stopWithCompletion:(void (^)(void))completion;
@end

@implementation ADSystemAudioCapture {
    void* _ctx;
    SCStream* _stream;
    dispatch_queue_t _queue;
}

- (instancetype)initWithFramer:(std::shared_ptr<pcm_v2::framer>)framer
                         state:(std::shared_ptr<capture_state>)state
{
    self = [super init];
    if (self) {
        auto* ctx = new sck_ctx();
        ctx->framer = std::move(framer);
        ctx->state = std::move(state);
        _ctx = ctx;
    }
    return self;
}

- (void)dealloc
{
    delete static_cast<sck_ctx*>(_ctx);
    _ctx = nullptr;
}

- (void)startWithCompletion:(void (^)(BOOL ok, NSString* _Nullable error))completion
{
    void (^done)(BOOL, NSString*) = [completion copy];
    // getShareableContent is also what triggers the Screen Recording permission prompt on the
    // first capture; with permission denied it fails with SCStreamErrorUserDeclined or returns
    // no displays. Both land in `done(NO, ...)` and become the capture error shown in the UI.
    [SCShareableContent
        getShareableContentExcludingDesktopWindows:NO
                              onScreenWindowsOnly:YES
                                completionHandler:^(SCShareableContent* content, NSError* error) {
                                  auto* ctx = static_cast<sck_ctx*>(self->_ctx);
                                  if (!ctx || ctx->stopping.load(std::memory_order_acquire)) {
                                      done(NO, @"capture was cancelled");
                                      return;
                                  }
                                  if (error || !content || content.displays.count == 0) {
                                      NSString* msg = error ? error.localizedDescription
                                                            : @"no display available (screen recording permission?)";
                                      spdlog::warn("screencapturekit shareable content failed: {}",
                                                   msg.UTF8String ? msg.UTF8String : "unknown");
                                      done(NO, msg);
                                      return;
                                  }
                                  SCDisplay* display = content.displays.firstObject;
                                  SCContentFilter* filter = [[SCContentFilter alloc] initWithDisplay:display
                                                                                    excludingWindows:@[]];
                                  SCStreamConfiguration* cfg = [[SCStreamConfiguration alloc] init];
                                  cfg.capturesAudio = YES;
                                  cfg.excludesCurrentProcessAudio = YES;
                                  cfg.sampleRate = 48000;
                                  cfg.channelCount = 2;
                                  // Audio-only stream: ScreenCaptureKit still runs a display pipeline,
                                  // so keep it as small and slow as the API allows (2x2 px, 1 fps).
                                  cfg.width = 2;
                                  cfg.height = 2;
                                  cfg.minimumFrameInterval = CMTimeMake(1, 1);
                                  cfg.showsCursor = NO;
                                  cfg.queueDepth = 1;
                                  dispatch_queue_t q = dispatch_queue_create("io.github.audiodrop.sck.audio",
                                                                             DISPATCH_QUEUE_SERIAL);
                                  SCStream* stream = [[SCStream alloc] initWithFilter:filter
                                                                         configuration:cfg
                                                                              delegate:self];
                                  NSError* add_error = nil;
                                  if (![stream addStreamOutput:self
                                                          type:SCStreamOutputTypeAudio
                                            sampleHandlerQueue:q
                                                         error:&add_error]) {
                                      NSString* msg = add_error ? add_error.localizedDescription
                                                                : @"addStreamOutput failed";
                                      spdlog::warn("screencapturekit addStreamOutput failed: {}",
                                                   msg.UTF8String ? msg.UTF8String : "unknown");
                                      done(NO, msg);
                                      return;
                                  }
                                  BOOL cancelled = NO;
                                  @synchronized(self) {
                                    auto* current = static_cast<sck_ctx*>(self->_ctx);
                                    if (!current || current->stopping.load(std::memory_order_acquire)) {
                                        cancelled = YES;
                                    } else {
                                        self->_queue = q;
                                        self->_stream = stream;
                                        // Hold the lock while arming startCapture so stopWithCompletion
                                        // sees either no stream yet (and sets stopping, which we just
                                        // checked) or a stream whose start was already requested.
                                        [stream startCaptureWithCompletionHandler:^(NSError* start_error) {
                                          if (start_error) {
                                              spdlog::warn("screencapturekit startCapture failed: {}",
                                                           start_error.localizedDescription.UTF8String);
                                              @synchronized(self) {
                                                if (self->_stream == stream) {
                                                    self->_stream = nil;
                                                    self->_queue = nil;
                                                }
                                              }
                                              done(NO, start_error.localizedDescription);
                                          } else {
                                              done(YES, nil);
                                          }
                                        }];
                                    }
                                  }
                                  if (cancelled) {
                                      done(NO, @"capture was cancelled");
                                  }
                                }];
}

- (void)stopWithCompletion:(void (^)(void))completion
{
    auto* ctx = static_cast<sck_ctx*>(_ctx);
    if (ctx) {
        ctx->stopping.store(true, std::memory_order_release);
    }
    SCStream* stream = nil;
    @synchronized(self) {
        stream = _stream;
        _stream = nil;
        _queue = nil;
    }
    if (!stream) {
        completion();
        return;
    }
    void (^done)(void) = [completion copy];
    [stream stopCaptureWithCompletionHandler:^(NSError* error) {
      (void)error;
      done();
    }];
}

- (void)stream:(SCStream*)stream didOutputSampleBuffer:(CMSampleBufferRef)sampleBuffer ofType:(SCStreamOutputType)type
{
    (void)stream;
    if (type != SCStreamOutputTypeAudio) {
        return;
    }
    auto* ctx = static_cast<sck_ctx*>(_ctx);
    if (!ctx || ctx->stopping.load(std::memory_order_acquire)) {
        return;
    }
    if (!CMSampleBufferIsValid(sampleBuffer) || !CMSampleBufferDataIsReady(sampleBuffer)) {
        return;
    }
    CMFormatDescriptionRef fmt = CMSampleBufferGetFormatDescription(sampleBuffer);
    if (!fmt) {
        return;
    }
    const AudioStreamBasicDescription* asbd = CMAudioFormatDescriptionGetStreamBasicDescription(fmt);
    if (!asbd) {
        return;
    }
    if (!ctx->logged_format.exchange(true, std::memory_order_acq_rel)) {
        spdlog::info("screencapturekit audio format: {} Hz / {} ch / {} bit / flags 0x{:x}",
                     asbd->mSampleRate, asbd->mChannelsPerFrame, asbd->mBitsPerChannel, asbd->mFormatFlags);
    }
    if (asbd->mFormatID != kAudioFormatLinearPCM || !(asbd->mFormatFlags & kAudioFormatFlagIsFloat) ||
        asbd->mBitsPerChannel != 32 || asbd->mChannelsPerFrame != 2 ||
        (int)std::lround(asbd->mSampleRate) != 48000) {
        ctx->state->fail(fmt::format("unexpected system audio format ({} Hz / {} ch / {} bit); please report this",
                                     asbd->mSampleRate, asbd->mChannelsPerFrame, asbd->mBitsPerChannel));
        return;
    }

    size_t needed = 0;
    CMBlockBufferRef probe_block = nullptr;
    OSStatus st = CMSampleBufferGetAudioBufferListWithRetainedBlockBuffer(
        sampleBuffer, &needed, nullptr, 0, kCFAllocatorDefault, kCFAllocatorDefault,
        kCMSampleBufferFlag_AudioBufferList_Assure16ByteAlignment, &probe_block);
    if (probe_block) {
        CFRelease(probe_block);
    }
    if (st != noErr || needed < sizeof(AudioBufferList)) {
        return;
    }
    std::vector<uint8_t> storage(needed);
    auto* abl = reinterpret_cast<AudioBufferList*>(storage.data());
    CMBlockBufferRef block = nullptr;
    st = CMSampleBufferGetAudioBufferListWithRetainedBlockBuffer(
        sampleBuffer, nullptr, abl, needed, kCFAllocatorDefault, kCFAllocatorDefault,
        kCMSampleBufferFlag_AudioBufferList_Assure16ByteAlignment, &block);
    if (st != noErr) {
        if (block) {
            CFRelease(block);
        }
        return;
    }

    const bool non_interleaved = (asbd->mFormatFlags & kAudioFormatFlagIsNonInterleaved) != 0;
    if (!non_interleaved && abl->mNumberBuffers >= 1) {
        const size_t frames = (size_t)abl->mBuffers[0].mDataByteSize / (sizeof(float) * 2);
        const auto* src = static_cast<const float*>(abl->mBuffers[0].mData);
        if (frames > 0 && src) {
            ctx->stereo.resize(frames * 2);
            std::memcpy(ctx->stereo.data(), src, frames * 2 * sizeof(float));
            ctx->framer->push(reinterpret_cast<const uint8_t*>(ctx->stereo.data()), frames * 2 * sizeof(float),
                              false);
        }
    } else if (abl->mNumberBuffers >= 2) {
        size_t frames = (size_t)abl->mBuffers[0].mDataByteSize / sizeof(float);
        const size_t frames_r = (size_t)abl->mBuffers[1].mDataByteSize / sizeof(float);
        if (frames_r < frames) {
            frames = frames_r;
        }
        const auto* left = static_cast<const float*>(abl->mBuffers[0].mData);
        const auto* right = static_cast<const float*>(abl->mBuffers[1].mData);
        if (frames > 0 && left && right) {
            ctx->stereo.resize(frames * 2);
            for (size_t i = 0; i < frames; i++) {
                ctx->stereo[i * 2] = left[i];
                ctx->stereo[i * 2 + 1] = right[i];
            }
            ctx->framer->push(reinterpret_cast<const uint8_t*>(ctx->stereo.data()), frames * 2 * sizeof(float),
                              false);
        }
    }
    if (block) {
        CFRelease(block);
    }
}

- (void)stream:(SCStream*)stream didStopWithError:(NSError*)error
{
    (void)stream;
    auto* ctx = static_cast<sck_ctx*>(_ctx);
    if (!ctx || ctx->stopping.load(std::memory_order_acquire)) {
        return;
    }
    std::string detail = error && error.localizedDescription ? error.localizedDescription.UTF8String
                                                             : "capture stream stopped unexpectedly";
    spdlog::error("screencapturekit stream stopped: {}", detail);
    ctx->state->fail("system audio capture stopped: " + detail);
}

@end

class sck_capture_session : public capture_session {
public:
    sck_capture_session(std::shared_ptr<pcm_v2::framer> framer, std::shared_ptr<capture_state> state)
        : capture_session(std::move(state)), _framer(std::move(framer))
    {
    }

    ~sck_capture_session() override
    {
        stop();
    }

    bool start(std::string& err, const std::atomic_bool* cancel) override
    {
        if (@available(macOS 13.0, *)) {
            ADSystemAudioCapture* cap = [[ADSystemAudioCapture alloc] initWithFramer:_framer state:_state];
            // Retain immediately: a timeout/failure below, or stop() during the wait, must be able
            // to cancel and release the object (otherwise a late start completion would leave a
            // live ScreenCaptureKit stream with nobody holding it).
            _cap = (__bridge_retained void*)cap;
            __block BOOL ok = NO;
            __block NSString* message = nil;
            dispatch_semaphore_t sem = dispatch_semaphore_create(0);
            [cap startWithCompletion:^(BOOL success, NSString* error) {
              ok = success;
              message = error;
              dispatch_semaphore_signal(sem);
            }];
            bool cancelled = false;
            if (!wait_semaphore(sem, 30, cancel, cancelled)) {
                // The permission prompt may still be on screen; stop() marks the capture cancelled so
                // the pending completion never starts a ghost stream.
                stop();
                err = cancelled ? "system audio capture start cancelled"
                                : "timed out waiting for system audio capture to start";
                return false;
            }
            if (!ok) {
                std::string detail = message ? std::string(message.UTF8String) : std::string("unknown error");
                err = fmt::format("系统声音采集未启动：请在「系统设置 → 隐私与安全性 → 屏幕录制（屏幕与系统音频录制）」"
                                  "里允许 AudioDrop 并重启程序再试。 / system audio capture failed: allow AudioDrop in "
                                  "System Settings > Privacy & Security > Screen & System Audio Recording and restart "
                                  "the app ({})",
                                  detail);
                return false;
            }
            return true;
        }
        err = "system audio capture requires macOS 13 or later; choose the microphone source instead";
        return false;
    }

    void stop() override
    {
        if (!_cap) {
            return;
        }
        if (@available(macOS 13.0, *)) {
            ADSystemAudioCapture* cap = (__bridge_transfer ADSystemAudioCapture*)_cap;
            _cap = nullptr;
            dispatch_semaphore_t sem = dispatch_semaphore_create(0);
            // Reference `cap` inside the block so the stream's delegate/context stays alive until
            // ScreenCaptureKit reports the stream actually stopped, even if the wait below times out.
            [cap stopWithCompletion:^{
              (void)cap;
              dispatch_semaphore_signal(sem);
            }];
            if (dispatch_semaphore_wait(sem, dispatch_time(DISPATCH_TIME_NOW, (int64_t)(2 * NSEC_PER_SEC))) != 0) {
                spdlog::warn("screencapturekit stop timed out");
            }
        } else {
            _cap = nullptr;
        }
    }

private:
    std::shared_ptr<pcm_v2::framer> _framer;
    void* _cap = nullptr; // +1 retained ADSystemAudioCapture
};

#endif // AD_HAVE_SCREEN_CAPTURE_KIT

namespace {

// ---------------------------------------------------------------- microphone (AUHAL input unit)

/** Shows the microphone TCC prompt if needed and blocks the capture thread until it is answered. */
bool ensure_microphone_permission(std::string& err, const std::atomic_bool* cancel)
{
    const AVAuthorizationStatus status = [AVCaptureDevice authorizationStatusForMediaType:AVMediaTypeAudio];
    if (status == AVAuthorizationStatusAuthorized) {
        return true;
    }
    if (status == AVAuthorizationStatusNotDetermined) {
        dispatch_semaphore_t sem = dispatch_semaphore_create(0);
        __block BOOL granted = NO;
        [AVCaptureDevice requestAccessForMediaType:AVMediaTypeAudio
                                 completionHandler:^(BOOL granted_access) {
                                   granted = granted_access;
                                   dispatch_semaphore_signal(sem);
                                 }];
        // Generous wait (in 50 ms slices): the user has to find and answer the system dialog, but
        // stopping capture / quitting the app must not block for the whole minute.
        bool cancelled = false;
        if (wait_semaphore(sem, 60, cancel, cancelled)) {
            if (granted) {
                return true;
            }
            err = "麦克风权限未授予：请在「系统设置 → 隐私与安全性 → 麦克风」里允许 AudioDrop 后重启程序。 / "
                  "microphone permission was not granted (System Settings > Privacy & Security > Microphone)";
            return false;
        }
        if (cancelled) {
            err = "microphone permission request cancelled";
            return false;
        }
        err = "timed out waiting for microphone permission; allow AudioDrop in "
              "System Settings > Privacy & Security > Microphone and restart the app";
        return false;
    }
    err = "麦克风权限被拒绝：请在「系统设置 → 隐私与安全性 → 麦克风」里允许 AudioDrop 后重启程序。 / "
          "microphone permission denied (System Settings > Privacy & Security > Microphone)";
    return false;
}

class mic_capture_session : public capture_session {
public:
    mic_capture_session(std::shared_ptr<pcm_v2::framer> framer, std::shared_ptr<capture_state> state,
                        std::string endpoint_id)
        : capture_session(std::move(state)), _framer(std::move(framer)), _endpoint_id(std::move(endpoint_id))
    {
    }

    ~mic_capture_session() override
    {
        stop();
    }

    bool start(std::string& err, const std::atomic_bool* cancel) override
    {
        const bool is_default = _endpoint_id.empty() || _endpoint_id == "default";
        const AudioDeviceID dev = resolve_device(_endpoint_id, true);
        if (dev == kAudioObjectUnknown) {
            err = is_default ? "no default recording device is available"
                             : "the selected audio device is no longer available";
            return false;
        }
        const double rate = device_nominal_rate(dev);
        const int channels = device_channel_count(dev, kAudioObjectPropertyScopeInput);
        if (rate <= 0.0 || channels <= 0) {
            err = "the audio device did not report a usable format";
            return false;
        }
        if (!ensure_microphone_permission(err, cancel)) {
            return false;
        }
        if (cancel && cancel->load(std::memory_order_acquire)) {
            err = "microphone capture start cancelled";
            return false;
        }

        _channels = channels;
        // Pre-size for the maximum slice requested below: the realtime input callback must never
        // allocate (a heap resize on the audio thread can glitch or block).
        _buf.resize(kMaxSliceFrames * (size_t)_channels);

        AudioComponentDescription desc {};
        desc.componentType = kAudioUnitType_Output;
        desc.componentSubType = kAudioUnitSubType_HALOutput;
        desc.componentManufacturer = kAudioUnitManufacturer_Apple;
        AudioComponent comp = AudioComponentFindNext(nullptr, &desc);
        if (!comp) {
            err = "the audio capture component is not available";
            return false;
        }
        AudioUnit unit = nullptr;
        OSStatus st = AudioComponentInstanceNew(comp, &unit);
        if (st != noErr || !unit) {
            err = fmt::format("the microphone could not be opened (AudioComponentInstanceNew {})", (int)st);
            return false;
        }

        // Input on element 1, output (element 0) off: this is an input-only AUHAL unit.
        UInt32 enable = 1;
        UInt32 disable = 0;
        st = AudioUnitSetProperty(unit, kAudioOutputUnitProperty_EnableIO, kAudioUnitScope_Input, 1, &enable,
                                  sizeof(enable));
        if (st == noErr) {
            st = AudioUnitSetProperty(unit, kAudioOutputUnitProperty_EnableIO, kAudioUnitScope_Output, 0, &disable,
                                      sizeof(disable));
        }
        if (st == noErr) {
            st = AudioUnitSetProperty(unit, kAudioOutputUnitProperty_CurrentDevice, kAudioUnitScope_Global, 0, &dev,
                                      sizeof(dev));
        }
        if (st != noErr) {
            AudioComponentInstanceDispose(unit);
            err = fmt::format("the selected recording device could not be opened ({})", (int)st);
            return false;
        }

        // Client format of the input element: interleaved float32 at the device's nominal rate and
        // channel count. Same rate & channel count as the device side, so AUHAL only has to do
        // sample-format conversion; the framer maps channels and resamples to 48 kHz / stereo.
        AudioStreamBasicDescription fmt {};
        fmt.mSampleRate = rate;
        fmt.mFormatID = kAudioFormatLinearPCM;
        fmt.mFormatFlags = kAudioFormatFlagIsFloat | kAudioFormatFlagIsPacked;
        fmt.mBitsPerChannel = 32;
        fmt.mChannelsPerFrame = (UInt32)_channels;
        fmt.mFramesPerPacket = 1;
        fmt.mBytesPerFrame = (UInt32)(4 * _channels);
        fmt.mBytesPerPacket = fmt.mBytesPerFrame;
        st = AudioUnitSetProperty(unit, kAudioUnitProperty_StreamFormat, kAudioUnitScope_Output, 1, &fmt, sizeof(fmt));
        if (st != noErr) {
            AudioComponentInstanceDispose(unit);
            err = fmt::format("the microphone format was refused ({})", (int)st);
            return false;
        }

        UInt32 max_frames = (UInt32)kMaxSliceFrames;
        st = AudioUnitSetProperty(unit, kAudioUnitProperty_MaximumFramesPerSlice, kAudioUnitScope_Global, 0, &max_frames,
                                  sizeof(max_frames));
        if (st != noErr) {
            // Not fatal: the callback buffer already holds kMaxSliceFrames frames (far above the
            // unit's default ~1K-frame slices) and fails cleanly instead of resizing on the audio
            // thread if a unit ever asks for more.
            spdlog::warn("could not raise microphone MaximumFramesPerSlice ({}); continuing", (int)st);
        }

        AURenderCallbackStruct cb {};
        cb.inputProc = &mic_capture_session::input_callback;
        cb.inputProcRefCon = this;
        st = AudioUnitSetProperty(unit, kAudioOutputUnitProperty_SetInputCallback, kAudioUnitScope_Global, 0, &cb,
                                  sizeof(cb));
        if (st != noErr) {
            AudioComponentInstanceDispose(unit);
            err = fmt::format("the microphone callback could not be installed ({})", (int)st);
            return false;
        }

        st = AudioUnitInitialize(unit);
        if (st != noErr) {
            AudioComponentInstanceDispose(unit);
            err = fmt::format("the microphone could not be initialised ({})", (int)st);
            return false;
        }
        _unit = unit;
        st = AudioOutputUnitStart(unit);
        if (st != noErr) {
            _unit = nullptr;
            AudioUnitUninitialize(unit);
            AudioComponentInstanceDispose(unit);
            err = fmt::format("the microphone could not be started ({})", (int)st);
            return false;
        }
        spdlog::info("microphone capture started: {} ({:.0f} Hz / {} ch)", device_name(dev), rate, _channels);
        return true;
    }

    void stop() override
    {
        _stopping.store(true, std::memory_order_release);
        if (_unit) {
            AudioOutputUnitStop(_unit);
            AudioUnitUninitialize(_unit);
            AudioComponentInstanceDispose(_unit);
            _unit = nullptr;
        }
    }

private:
    // Requested as the unit's MaximumFramesPerSlice and pre-allocated in start(); the realtime
    // callback never grows the buffer.
    static constexpr size_t kMaxSliceFrames = 8192;

    static OSStatus input_callback(void* ref, AudioUnitRenderActionFlags* flags, const AudioTimeStamp* ts,
                                   UInt32 bus, UInt32 frames, AudioBufferList* /*data*/)
    {
        auto* self = static_cast<mic_capture_session*>(ref);
        if (!self || !self->_unit || self->_stopping.load(std::memory_order_acquire)) {
            return noErr;
        }
        const size_t samples = (size_t)frames * (size_t)self->_channels;
        if (samples > self->_buf.size()) {
            // Never resize/log/lock on the realtime thread: the buffer is sized for
            // kMaxSliceFrames, which is also the unit's MaximumFramesPerSlice. Record the failure
            // atomically and let poll() report it from the capture thread.
            if (!self->_callback_failed.exchange(true, std::memory_order_acq_rel)) {
                self->_callback_overflow.store(true, std::memory_order_relaxed);
                self->_callback_error.store(0, std::memory_order_relaxed);
            }
            return noErr;
        }
        AudioBufferList abl {};
        abl.mNumberBuffers = 1;
        abl.mBuffers[0].mNumberChannels = (UInt32)self->_channels;
        abl.mBuffers[0].mDataByteSize = (UInt32)(samples * sizeof(float));
        abl.mBuffers[0].mData = self->_buf.data();
        const OSStatus st = AudioUnitRender(self->_unit, flags, ts, bus, frames, &abl);
        if (st != noErr) {
            if (!self->_callback_failed.exchange(true, std::memory_order_acq_rel)) {
                self->_callback_overflow.store(false, std::memory_order_relaxed);
                self->_callback_error.store((int)st, std::memory_order_relaxed);
            }
            return noErr;
        }
        const bool silent = flags && ((*flags & kAudioUnitRenderAction_OutputIsSilence) != 0);
        self->_framer->push(reinterpret_cast<const uint8_t*>(self->_buf.data()), samples * sizeof(float), silent);
        return noErr;
    }

public:
    /** Runs on the capture thread: turns an atomic callback failure into a user-visible error. */
    void poll() override
    {
        if (!_callback_failed.load(std::memory_order_acquire) ||
            _failure_reported.exchange(true, std::memory_order_acq_rel)) {
            return;
        }
        if (_callback_overflow.load(std::memory_order_relaxed)) {
            spdlog::error("AudioUnitRender slice too large: buffer holds {} frames", kMaxSliceFrames);
            _state->fail(fmt::format("microphone capture failed (slice exceeded {} frames)", kMaxSliceFrames));
        } else {
            const int st = _callback_error.load(std::memory_order_relaxed);
            spdlog::error("AudioUnitRender failed: {}", st);
            _state->fail(fmt::format("microphone capture failed (AudioUnitRender {})", st));
        }
    }

private:
    std::shared_ptr<pcm_v2::framer> _framer;
    std::string _endpoint_id;
    AudioUnit _unit = nullptr;
    int _channels = 1;
    std::vector<float> _buf;
    std::atomic_bool _stopping { false };
    std::atomic_bool _callback_failed { false };
    std::atomic_bool _callback_overflow { false };
    std::atomic_int _callback_error { 0 };
    std::atomic_bool _failure_reported { false };
};

} // namespace

// ---------------------------------------------------------------- audio_manager (macOS)

void audio_manager::do_loopback_recording(std::shared_ptr<network_manager> network_manager,
                                          const capture_config& config)
{
    spdlog::info("endpoint_id: {}", config.endpoint_id);
    spdlog::info("capture source: {}",
                 config.loopback ? "system audio (ScreenCaptureKit)" : "recording endpoint (input)");

    const bool is_opus = config.codec == codec_t::codec_opus;
    const auto wire_sel = audio_manager::wire_pcm_format(config.encoding);
    const auto wire = is_opus ? audio_manager::wire_pcm_format(audio_manager::encoding_t::encoding_s16) : wire_sel;
    const int eff_frame_ms_x10 =
        is_opus ? 100 : pcm_v2::fit_frame_ms_x10(wire.bits, wire.is_float, 2, config.frame_ms_x10, 48000);

    // Native input format of this capture. System audio is fixed by our ScreenCaptureKit request
    // (48 kHz / stereo float32). The microphone runs in the device's nominal rate and channel count.
    int in_rate = 48000;
    int in_channels = 2;
    if (!config.loopback) {
        const bool is_default = config.endpoint_id.empty() || config.endpoint_id == "default";
        const AudioDeviceID dev = resolve_device(config.endpoint_id, true);
        if (dev == kAudioObjectUnknown) {
            spdlog::error("no input device for endpoint_id='{}'", config.endpoint_id);
            set_capture_error(is_default ? "no default recording device is available"
                                         : "the selected audio device is no longer available");
            return;
        }
        const double rate = device_nominal_rate(dev);
        const int ch = device_channel_count(dev, kAudioObjectPropertyScopeInput);
        if (rate <= 0.0 || ch <= 0) {
            spdlog::error("input device '{}' reported no usable format ({:.0f} Hz / {} ch)", device_name(dev), rate,
                          ch);
            set_capture_error("the audio device did not report a usable format");
            return;
        }
        in_rate = (int)std::lround(rate);
        in_channels = ch;
        spdlog::info("select recording endpoint: {} ({} Hz / {} ch)", device_name(dev), in_rate, in_channels);
    }

    {
        std::lock_guard<std::mutex> lock(_format_mutex);
        _format->set_encoding(wire.proto_encoding);
        _format->set_channels(2);
        _format->set_sample_rate(48000);
    }
    {
        const char* codec_name = is_opus ? "Opus" : "PCM";
        const int notice_bits = is_opus ? 16 : wire.bits;
        set_format_notice(fmt::format(
            "设备原生格式 {} Hz / {} ch / 32 bit → 已转换为 48 kHz / {}-bit / 立体声（{}） / "
            "native format converted to 48000 Hz / {}-bit / stereo ({})",
            in_rate, in_channels, notice_bits, codec_name, notice_bits, codec_name));
    }

    // One shared framer for the session; the capture callback keeps a shared_ptr so a late buffer
    // after stop() can never touch a destroyed framer.
    auto framer = std::make_shared<pcm_v2::framer>();
    // Seed drift/adaptive state before configure() so the resampler is created on this thread
    // with the right rate; the capture thread's push() then only slews the existing handle.
    const bool adaptive_drift =
        network_manager ? network_manager->get_drift_control_enabled() : (config.proto_version >= 2);
    if (network_manager) {
        framer->set_adaptive_drift(adaptive_drift);
        framer->set_drift_ppm(network_manager->get_recommended_drift_ppm());
    }
    pcm_v2::native_format nf;
    nf.sample_rate = in_rate;
    nf.channels = in_channels;
    nf.bits = 32;
    nf.block_align = in_channels * 4;
    nf.is_float = true;
    if (!framer->configure(
            nf, 48000, 2, wire.bits, wire.is_float, is_opus, eff_frame_ms_x10, config.opus_bitrate,
            [network_manager](const uint8_t* frame, size_t frame_len, const uint8_t* pcm, size_t pcm_len,
                              uint8_t flags) {
                network_manager->broadcast_v2_frame(frame, frame_len, pcm, pcm_len, flags);
            },
            adaptive_drift)) {
        spdlog::error("pcm_v2 framer configure failed (frame_ms_x10={}, native rate={})", eff_frame_ms_x10, in_rate);
        set_capture_error("the audio format converter could not be initialised");
        return;
    }
    spdlog::info("pcm_v2 framer: {} Hz / {} ch / 32 bit float -> 48000 Hz / {}-bit{} / stereo, frame {} ms ({} samples), codec {}",
                 in_rate, in_channels, framer->output_bits(), framer->output_float() ? " float" : "",
                 framer->frame_ms_x10() / 10.0, framer->frame_samples(), is_opus ? "opus" : "pcm");

    auto state = std::make_shared<capture_state>();
    std::unique_ptr<capture_session> session;
    std::string start_err;
    if (config.loopback) {
#ifdef AD_HAVE_SCREEN_CAPTURE_KIT
        if (@available(macOS 13.0, *)) {
            session = std::make_unique<sck_capture_session>(framer, state);
        } else {
            start_err = "系统声音采集需要 macOS 13 或更高版本；请改用「电脑输入 · 麦克风」。 / "
                        "system audio capture requires macOS 13 or later; use the microphone source instead";
        }
#else
        start_err = "this build has no ScreenCaptureKit; use the microphone source instead";
#endif
    } else {
        session = std::make_unique<mic_capture_session>(framer, state, config.endpoint_id);
    }
    if (session && start_err.empty()) {
        if (!session->start(start_err, &_stopped)) {
            session.reset();
        }
    }
    if (!session) {
        if (!start_err.empty()) {
            if (_stopped.load(std::memory_order_acquire)) {
                spdlog::info("capture start cancelled: {}", start_err);
            } else {
                spdlog::error("capture start failed: {}", start_err);
                set_capture_error(start_err);
            }
        }
        _format_ready.store(false, std::memory_order_release);
        return;
    }

    // The capture is live: the phone may request the format from here on.
    _format_ready.store(true, std::memory_order_release);
    spdlog::info("capture started ({} Hz / {} ch native)", in_rate, in_channels);

    while (!_stopped.load(std::memory_order_relaxed)) {
        if (network_manager) {
            framer->set_adaptive_drift(network_manager->get_drift_control_enabled());
            framer->set_drift_ppm(network_manager->get_recommended_drift_ppm());
        }
        session->poll();
        if (state->failed.load(std::memory_order_acquire)) {
            set_capture_error(state->get_error());
            break;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(50));
    }

    session->stop();
    _format_ready.store(false, std::memory_order_release);
    spdlog::info("capture stopped");
}

audio_manager::endpoint_list_t audio_manager::get_endpoint_list()
{
    return enum_endpoints(false);
}

audio_manager::endpoint_list_t audio_manager::get_input_endpoint_list()
{
    return enum_endpoints(true);
}

std::string audio_manager::get_default_endpoint()
{
    const AudioDeviceID dev = default_device(false);
    return dev == kAudioObjectUnknown ? std::string() : device_uid(dev);
}

std::string audio_manager::get_input_default_endpoint()
{
    const AudioDeviceID dev = default_device(true);
    return dev == kAudioObjectUnknown ? std::string() : device_uid(dev);
}

#endif // __APPLE__
