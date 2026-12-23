// AudioDrop desktop agent — custom UI (Dear ImGui; Direct3D 11 on Windows, Metal on macOS).
// The capture/transport engine is audio-share's core (Apache-2.0). Modified here: the
// phone→PC uplink lanes, play/pause, the writer queue, the peer counter and the
// start/stop hardening in network_manager.cpp (see NOTICE).

#ifdef _WIN32
#include <windows.h>
#include <d3d11.h>
#include <dwmapi.h>
#include <shellapi.h>
#else
#include <cstring>
#include <thread>
#endif

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <fstream>
#include <map>
#include <memory>
#include <sstream>
#include <string>
#include <vector>

#include "imgui.h"
#ifdef _WIN32
#include "imgui_impl_dx11.h"
#include "imgui_impl_win32.h"

extern IMGUI_IMPL_API LRESULT ImGui_ImplWin32_WndProcHandler(HWND hWnd, UINT msg, WPARAM wParam, LPARAM lParam);
#else
#include "macos_shell.h"
#endif

#include "audio_manager.hpp"
#include "client.pb.h"
#include "direct_peer.hpp"
#include "network_manager.hpp"
#include "pcm_v2.hpp"
#include "relay_client.hpp"
#include "relay_mixer.hpp"

#include <spdlog/sinks/basic_file_sink.h>
#include <spdlog/spdlog.h>
#include <fmt/format.h>

#ifdef _WIN32
#pragma comment(lib, "d3d11.lib")
#pragma comment(lib, "dxgi.lib")
#pragma comment(lib, "dwmapi.lib")
#pragma comment(lib, "shell32.lib")
#pragma comment(lib, "ole32.lib")

// ---------------------------------------------------------------- D3D11 globals
static ID3D11Device* g_device = nullptr;
static ID3D11DeviceContext* g_context = nullptr;
static IDXGISwapChain* g_swap = nullptr;
static ID3D11RenderTargetView* g_target = nullptr;
#endif
static int g_width = 1160;
static int g_height = 720;
static bool g_quit = false;

static ImFont* g_font_body = nullptr;
static ImFont* g_font_h1 = nullptr;
static float g_scale = 1.0f;

#ifdef _WIN32
#define AD_PC_LABEL "PC"
#else
#define AD_PC_LABEL "Mac"
#endif

#ifdef _WIN32
// ---------------------------------------------------------------- tray
// A stream can run for hours; closing the window used to end it. Minimising to the tray keeps the
// capture and the listening socket alive, which is the whole point of a background audio agent.
// The behaviour is a setting: some people want the X button to really quit.
static HICON load_icon(int size);

#define WM_TRAYICON (WM_APP + 1)
#define IDM_TRAY_SHOW 40001
#define IDM_TRAY_EXIT 40002

static HWND g_hwnd = nullptr;
static NOTIFYICONDATAW g_nid = {};
static bool g_tray_visible = false;
static UINT g_taskbar_created_msg = 0;
static bool g_minimize_to_tray = true;

static void tray_add()
{
    if (g_tray_visible) {
        return;
    }
    g_nid = {};
    g_nid.cbSize = sizeof(g_nid);
    g_nid.hWnd = g_hwnd;
    g_nid.uID = 1;
    g_nid.uFlags = NIF_ICON | NIF_MESSAGE | NIF_TIP;
    g_nid.uCallbackMessage = WM_TRAYICON;
    g_nid.hIcon = load_icon(GetSystemMetrics(SM_CXSMICON));
    if (!g_nid.hIcon) {
        g_nid.hIcon = LoadIconW(nullptr, IDI_APPLICATION);
    }
    wcscpy_s(g_nid.szTip, L"AudioDrop");
    // NIM_ADD can fail transiently while Explorer restarts; the TaskbarCreated message retries it.
    g_tray_visible = Shell_NotifyIconW(NIM_ADD, &g_nid) != FALSE;
}

static void tray_remove()
{
    if (!g_tray_visible) {
        return;
    }
    Shell_NotifyIconW(NIM_DELETE, &g_nid);
    g_tray_visible = false;
}

static void hide_to_tray()
{
    ShowWindow(g_hwnd, SW_HIDE);
    tray_add();
}

static void restore_from_tray()
{
    ShowWindow(g_hwnd, SW_SHOW);
    SetForegroundWindow(g_hwnd);
    if (IsIconic(g_hwnd)) {
        ShowWindow(g_hwnd, SW_RESTORE);
    }
}

static const char* T(const char* zh, const char* en);
static std::wstring tw(const char* utf8);

static void tray_menu()
{
    POINT pt;
    GetCursorPos(&pt);
    HMENU menu = CreatePopupMenu();
    AppendMenuW(menu, MF_STRING, IDM_TRAY_SHOW, tw(T("显示 AudioDrop", "Show AudioDrop")).c_str());
    AppendMenuW(menu, MF_SEPARATOR, 0, nullptr);
    AppendMenuW(menu, MF_STRING, IDM_TRAY_EXIT, tw(T("退出", "Quit")).c_str());
    // Required, or the menu stays on screen after the user clicks elsewhere.
    SetForegroundWindow(g_hwnd);
    TrackPopupMenu(menu, TPM_RIGHTBUTTON | TPM_BOTTOMALIGN | TPM_LEFTALIGN, pt.x, pt.y, 0, g_hwnd, nullptr);
    DestroyMenu(menu);
}
#endif // _WIN32

// ---------------------------------------------------------------- app state
struct Settings {
    int page = 0;
    std::string endpoint_id = "default";
    int encoding = 4; // audio_manager::encoding_t: 4 = 16-bit default; 2 float, 3 8-bit, 5 24-bit, 6 32-bit
    int frame_ms_x10 = 75; // PCM frame length: 50 = 5 ms, 75 = 7.5 ms (high depths auto-fit)
    int codec = 0;    // v2 codec: 0 = PCM (default), 1 = Opus; applies after stop + start
    int proto_version = 2; // wire protocol: 2 = PCM v2 (default), 1 = legacy raw PCM v1
    int channels = 0;
    int sample_rate = 0;
    int source_kind = 0; // 0 = render loopback (system sound), 1 = recording endpoint (mic)
    std::string host = "";
    int port = 42730;
    bool auto_start = false;
    bool close_to_tray = true;
    int log_level = 2; // info
    int lang = 0;      // 0 = Simplified Chinese, 1 = English
    // Uplink (phone -> PC). Two lanes, so two targets and two independent volume/gain pairs.
    // Volume and gain are percent: 100 = unchanged.
    std::string uplink_device = "default";
    std::string uplink_playback_device = "default";
    int uplink_mic_volume = 100;
    int uplink_mic_gain = 100;
    int uplink_out_volume = 100;
    int uplink_out_gain = 100;
    // Cloud relay (AudioDrop Relay, optional; off by default). The token is a credential: it
    // lives in settings.ini beside the other settings and is never written to the log.
    bool cloud_relay_enabled = false;
    std::string cloud_host;
    int cloud_port = 443;
    std::string cloud_ca_b64; // standard base64 (with padding) of the CA certificate DER
    std::string cloud_token;  // ad1.<payload>.<signature>
    int cloud_listen_mode = 0; // relay_mixer::listen_mode: 0 single, 1 mix all, 2 server source
    int cloud_single_stream = 0;
    bool cloud_publish = false;
    // Direct LAN (ADP/1, plain TCP, one-to-one; always available, no master switch). The pairing
    // code is a casual access gate for joining, not a secret credential.
    int direct_port = 42740;      // host listen port
    std::string direct_host;      // guest target (IPv4 literal or host name)
    int direct_peer_port = 42740; // guest target port
    std::string direct_code;      // guest pairing code
    bool direct_publish = false;  // publish local capture to the direct peer
};

static Settings g_set;

// Snapshot of what the running server was actually started with (capture format and bind
// address are fixed for the lifetime of a run; protocol is per-connection and stays live). The UI
// shows this for "running" values so changing a pending field never pretends to be in effect.
struct ActiveSession {
    bool valid = false;
    std::string host;
    int port = 42730;
    std::string source_label;
    int source_kind = 0;
    std::string endpoint_id = "default";
    int encoding = 4;
    int frame_ms_x10 = 75;
    int codec = 0;
};
static ActiveSession g_active;

// Settings strings (host name, pairing code) come from settings.ini and text fields: trim ASCII
// whitespace and cap the length so a stray newline or megabyte of text never reaches the wire.
static std::string trim_cap_ascii(const std::string& s, size_t max_len)
{
    size_t a = 0;
    size_t b = s.size();
    while (a < b && static_cast<unsigned char>(s[a]) <= 0x20) {
        ++a;
    }
    while (b > a && static_cast<unsigned char>(s[b - 1]) <= 0x20) {
        --b;
    }
    std::string out = s.substr(a, b - a);
    if (out.size() > max_len) {
        out.resize(max_len);
    }
    return out;
}

// All UI text goes through T(): Chinese first, English second. Keeping the pair at the call site
// (instead of a key/lookup table) means a missing translation is impossible and the two strings
// are always read together.
static const char* T(const char* zh, const char* en)
{
    return g_set.lang == 1 ? en : zh;
}
// AppendMenuW takes UTF-16 while T() hands back UTF-8.
#ifdef _WIN32
static std::wstring tw(const char* utf8)
{
    if (!utf8 || !*utf8) {
        return {};
    }
    int n = MultiByteToWideChar(CP_UTF8, 0, utf8, -1, nullptr, 0);
    if (n <= 1) {
        return {};
    }
    std::wstring out(static_cast<size_t>(n - 1), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, utf8, -1, out.data(), n);
    return out;
}
#endif

// Shown in the sidebar and the About card; kept in one place so the two can never drift.
static const char* const kAppVersion = "0.3.0";
// The releases page is the one "where do I get updates" answer the app gives.
#ifdef _WIN32
static const wchar_t* const kReleasesUrl = L"https://github.com/sheenling/AudioDrop/releases";
#else
static const char* const kReleasesUrl = "https://github.com/sheenling/AudioDrop/releases";
#endif
static std::shared_ptr<audio_manager> g_audio;
static std::shared_ptr<network_manager> g_net;

// Cloud relay objects exist only while the master toggle (cloud_relay=1) is on.
static std::shared_ptr<relay::relay_client> g_relay;
static std::shared_ptr<relay_mixer> g_mixer;
struct CloudState {
    bool have_invite = false;
    relay::invite_info invite;
    std::string invite_error;
    bool connect_wanted = false; // user pressed Connect; cleared by Disconnect / toggle off
    std::string publish_note;    // transient hint after auto-switching capture to Opus
    std::string last_publish_kind;
    std::string last_publish_label;
} g_cloud;
static relay::relay_client::snapshot_t g_cloud_snap;
static relay_mixer::stats_t g_cloud_mix;

// Direct LAN (ADP/1): always available; objects are created lazily on the first host/join action
// and kept (stopped/reusable) until app exit.
static std::shared_ptr<direct::direct_peer> g_direct;
static std::shared_ptr<relay_mixer> g_direct_mixer;
struct DirectUi {
    bool want_active = false;   // user asked for a host/guest session (cleared on stop, disconnect or failure)
    bool host_mode = false;     // mode of the active / last session started from this UI
    uint16_t listen_port = 0;   // host session parameters (kept so the code stays visible while hosting)
    std::string pairing_code;   // host pairing code generated at start_host; never logged
    std::string join_host;      // guest session parameters used by the active / last join
    uint16_t join_port = 0;
    std::string join_code;
    std::string publish_note;   // transient hint after auto-switching capture to Opus
    std::string last_publish_kind;
    std::string last_publish_label;
    // Local IPv4 addresses for the Host card (includes link-local 169.254.x.x), refreshed lazily.
    std::vector<std::string> local_addrs;
    double addrs_refresh_at = 0.0;
    uint64_t last_failed_seq = 0; // snapshot().state_seq of the last failure already handled
} g_direct_ui;
static direct::direct_peer::snapshot_t g_direct_snap;
static relay_mixer::stats_t g_direct_mix;

static void cloud_ensure();
static void cloud_shutdown_all();
static void cloud_poll();
static void cloud_apply_mixer_selection();
static void publish_tap_apply();
static void direct_ensure();
static void direct_shutdown_all();
static void direct_poll();
static void direct_apply_publish();
static void poll_links();

static std::vector<std::pair<std::string, std::string>> g_endpoints; // id, name
// Render endpoints for the uplink. Kept separate from g_endpoints because the Source page may be
// listing recording endpoints at the same time, and the uplink always plays into a render one.
static std::vector<std::pair<std::string, std::string>> g_uplink_endpoints;
static std::vector<std::string> g_addresses;
static std::string g_default_endpoint;
static std::string g_last_error;
// Device-list errors are not start errors: they happen when a page loads or Refresh is
// pressed, and the status card calls g_last_error "Start failed".
static std::string g_source_error;
static bool g_endpoints_loaded = false;

// Defined with the Send page further down; load_endpoints() needs them when it runs at startup.
static bool uplink_echo_risk(const std::string& device);
static std::string uplink_alternative_device();
static void load_uplink_endpoints();

// ---------------------------------------------------------------- small helpers
static ImVec4 rgb(int r, int g, int b, int a = 255)
{
    return ImVec4(r / 255.0f, g / 255.0f, b / 255.0f, a / 255.0f);
}

// Design sizes below are written in 100 %-DPI pixels; these scale them to the actual monitor.
static float sc(float v)
{
    return v * g_scale;
}

static ImVec2 sz(float w, float h)
{
    return ImVec2(w * g_scale, h * g_scale);
}

// Palette: Radix light scale — slate for neutrals, teal for the accent, sky for the tinted
// surfaces. Light and cool on purpose: the previous near-black theme read as heavy for an app
// that mostly sits in the background streaming audio.
// Contrast against the white card (#ffffff): text 15.5:1, muted 5.9:1, dim 3.3:1 (decorative
// only — never for labels the user has to read), accent text 10.9:1 on the soft teal tint,
// white on teal-11 5.0:1 (AA for normal text).
static const ImVec4 kCanvas = rgb(249, 254, 255);      // sky1   — app background (a hint of blue)
static const ImVec4 kSidebar = rgb(241, 250, 253);     // sky2   — nav rail
static const ImVec4 kCard = rgb(255, 255, 255);        // white  — card surface
static const ImVec4 kRaised = rgb(240, 240, 243);      // slate3 — inputs, secondary buttons
static const ImVec4 kRaisedHi = rgb(225, 246, 253);    // sky3   — hover (cool tint)
static const ImVec4 kBorder = rgb(217, 217, 224);      // slate6 — hairline
static const ImVec4 kBorderHi = rgb(185, 187, 198);    // slate8 — focused control
static const ImVec4 kText = rgb(28, 32, 36);           // slate12
static const ImVec4 kMuted = rgb(96, 100, 108);        // slate11
static const ImVec4 kDim = rgb(139, 141, 152);         // slate9
static const ImVec4 kAccent = rgb(18, 165, 148);       // teal9  — accent marks, sliders, focus
static const ImVec4 kAccentHi = rgb(13, 155, 138);     // teal10 — hover
static const ImVec4 kAccentSoft = rgb(224, 248, 243);  // teal3  — selected nav pill
static const ImVec4 kAccentText = rgb(13, 61, 56);     // deep teal — 10.9:1 on kAccentSoft
static const ImVec4 kGreen = rgb(0, 133, 115);         // teal11 — running status dot
static const ImVec4 kRed = rgb(206, 44, 49);           // red11
static const ImVec4 kRedHi = rgb(190, 34, 39);         // red12-ish, hover
static const ImVec4 kRedLo = rgb(170, 25, 30);         // pressed
static const ImVec4 kBg = kCanvas;                     // clear colour

// State colours that are not part of the palette above.
static const ImVec4 kWarn = rgb(171, 100, 0);          // amber11 light — "capture stopped"
static const ImVec4 kDangerText = rgb(206, 44, 49);    // inline error text (red11)
static const ImVec4 kDangerBg = rgb(255, 239, 239);    // red2
static const ImVec4 kDangerBorder = rgb(255, 214, 214);// red5

// White on teal-9 is only 3.4:1, which fails AA for normal-size button text. teal-11 (4.9:1) is
// used for anything carrying white text; teal-9 stays for accents, sliders and focus rings where
// the colour sits on a light background instead of under text.
static const ImVec4 kBtn = rgb(0, 133, 115);           // teal11 — primary button fill
static const ImVec4 kBtnHi = rgb(13, 61, 56);          // teal12 — hover (darker, not lighter)
static const ImVec4 kBtnLo = rgb(0, 108, 94);          // between teal11 and teal12 — pressed

#ifdef _WIN32
static std::wstring env_dir_w(const wchar_t* var)
{
    wchar_t buf[MAX_PATH] = {};
    DWORD n = GetEnvironmentVariableW(var, buf, MAX_PATH);
    if (n == 0 || n >= MAX_PATH) {
        return L".";
    }
    return std::wstring(buf, n);
}

// The exe's own folder: settings.ini and audiodrop.log live here (portable style — the whole
// app state is visible in the install directory and moves with it). This only works when the
// folder is user-writable, which is why the installer defaults to %LOCALAPPDATA%\Programs.
static std::wstring exe_dir_w()
{
    wchar_t buf[MAX_PATH] = {};
    DWORD n = GetModuleFileNameW(nullptr, buf, MAX_PATH);
    if (n == 0 || n >= MAX_PATH) {
        return env_dir_w(L"APPDATA") + L"\\AudioDrop";
    }
    std::wstring exe(buf, n);
    auto slash = exe.find_last_of(L'\\');
    return slash == std::wstring::npos ? L"." : exe.substr(0, slash);
}

static std::wstring config_path()
{
    return exe_dir_w() + L"\\settings.ini";
}

static std::wstring log_path()
{
    return exe_dir_w() + L"\\audiodrop.log";
}

// One-time migration: settings used to live in %APPDATA%\AudioDrop. Copy an existing file
// next to the exe if there isn't one already, so upgrades keep the user's choices.
static void migrate_legacy_config()
{
    std::wstring legacy = env_dir_w(L"APPDATA") + L"\\AudioDrop\\settings.ini";
    std::wstring target = config_path();
    if (GetFileAttributesW(target.c_str()) == INVALID_FILE_ATTRIBUTES &&
        GetFileAttributesW(legacy.c_str()) != INVALID_FILE_ATTRIBUTES) {
        CopyFileW(legacy.c_str(), target.c_str(), TRUE);
    }
}
#else
// macOS: a signed .app bundle is read-only, so the portable "next to the exe" layout becomes
// ~/Library/Application Support/AudioDrop (created on demand by the shell).
static std::string config_path()
{
    return platform_mac::config_dir() + "/settings.ini";
}

static std::string log_path()
{
    return platform_mac::config_dir() + "/audiodrop.log";
}

static void migrate_legacy_config()
{
}
#endif

static void load_config()
{
    std::ifstream in(config_path());
    std::string line;
    while (std::getline(in, line)) {
        auto eq = line.find('=');
        if (eq == std::string::npos) {
            continue;
        }
        auto k = line.substr(0, eq);
        auto v = line.substr(eq + 1);
        if (k == "page") {
            g_set.page = std::clamp(std::atoi(v.c_str()), 0, 6);
        } else if (k == "endpoint") {
            g_set.endpoint_id = v;
        } else if (k == "encoding") {
            // {2 float32, 3 8-bit, 4 16-bit, 5 24-bit, 6 32-bit}; 0 (legacy "follow device") and
            // anything unknown normalize to 16-bit, the recommended default.
            int enc = std::atoi(v.c_str());
            g_set.encoding = (enc == 2 || enc == 3 || enc == 4 || enc == 5 || enc == 6) ? enc : 4;
        } else if (k == "frame_ms_x10") {
            g_set.frame_ms_x10 = std::atoi(v.c_str()) == 50 ? 50 : 75;
        } else if (k == "codec") {
            g_set.codec = std::atoi(v.c_str()) == 1 ? 1 : 0;
        } else if (k == "proto_version") {
            g_set.proto_version = std::atoi(v.c_str()) == 1 ? 1 : 2;
        } else if (k == "channels") {
            // 0 = follow device, 1 = mono, 2 = stereo. Clamp: an invalid channel count makes WASAPI
            // reject the format and capture dies silently right after start.
            g_set.channels = std::clamp(std::atoi(v.c_str()), 0, 2);
        } else if (k == "sample_rate") {
            // 0 = follow device. Old configs may hold 8000 Hz, which devices no longer support and capture negotiation rejects.
            int sr = std::atoi(v.c_str());
            g_set.sample_rate = (sr == 44100 || sr == 48000 || sr == 96000) ? sr : 0;
        } else if (k == "source_kind") {
            g_set.source_kind = std::atoi(v.c_str()) == 1 ? 1 : 0;
        } else if (k == "host") {
            g_set.host = v;
        } else if (k == "port") {
            int v_port = std::atoi(v.c_str());
            // Migrate the old default (65530). It sits inside Windows' dynamic port range
            // (49152–65535), so a saved file from before the switch would keep an unsafe port and
            // the phone's default (42730) would no longer match it. Any other hand-picked value is
            // respected.
            if (v_port == 65530) {
                v_port = 42730;
            }
            g_set.port = std::clamp(v_port, 1, 65533);
        } else if (k == "auto_start") {
            g_set.auto_start = v == "1";
        } else if (k == "close_to_tray") {
            g_set.close_to_tray = v == "1";
        } else if (k == "log_level") {
            g_set.log_level = std::clamp(std::atoi(v.c_str()), 0, 4);
        } else if (k == "lang") {
            g_set.lang = std::atoi(v.c_str()) == 1 ? 1 : 0;
        } else if (k == "uplink_device") {
            g_set.uplink_device = v.empty() ? "default" : v;
        } else if (k == "uplink_playback_device") {
            g_set.uplink_playback_device = v.empty() ? "default" : v;
        } else if (k == "uplink_mic_volume") {
            g_set.uplink_mic_volume = std::clamp(std::atoi(v.c_str()), 0, 200);
        } else if (k == "uplink_mic_gain") {
            g_set.uplink_mic_gain = std::clamp(std::atoi(v.c_str()), 0, 300);
        } else if (k == "uplink_out_volume") {
            g_set.uplink_out_volume = std::clamp(std::atoi(v.c_str()), 0, 200);
        } else if (k == "uplink_out_gain") {
            g_set.uplink_out_gain = std::clamp(std::atoi(v.c_str()), 0, 300);
        } else if (k == "cloud_relay") {
            g_set.cloud_relay_enabled = v == "1";
        } else if (k == "cloud_host") {
            g_set.cloud_host = v;
        } else if (k == "cloud_port") {
            g_set.cloud_port = std::clamp(std::atoi(v.c_str()), 1, 65535);
        } else if (k == "cloud_ca") {
            g_set.cloud_ca_b64 = v;
        } else if (k == "cloud_token") {
            g_set.cloud_token = v;
        } else if (k == "cloud_listen_mode") {
            g_set.cloud_listen_mode = std::clamp(std::atoi(v.c_str()), 0, 2);
        } else if (k == "cloud_single_stream") {
            g_set.cloud_single_stream = std::clamp(std::atoi(v.c_str()), 0, 65535);
        } else if (k == "cloud_publish") {
            g_set.cloud_publish = v == "1";
        } else if (k == "direct_port") {
            g_set.direct_port = std::clamp(std::atoi(v.c_str()), 1, 65535);
        } else if (k == "direct_host") {
            g_set.direct_host = trim_cap_ascii(v, 255);
        } else if (k == "direct_peer_port") {
            g_set.direct_peer_port = std::clamp(std::atoi(v.c_str()), 1, 65535);
        } else if (k == "direct_code") {
            g_set.direct_code = trim_cap_ascii(v, 32);
        } else if (k == "direct_publish") {
            g_set.direct_publish = v == "1";
        }
    }
    // Page 5 is Direct (always present); page 6 is Cloud and only exists while its master toggle is on.
    if (g_set.page > 6 || (g_set.page == 6 && !g_set.cloud_relay_enabled)) {
        g_set.page = 0;
    }
    g_set.direct_host = trim_cap_ascii(g_set.direct_host, 255);
    g_set.direct_code = trim_cap_ascii(g_set.direct_code, 32);
}

static std::string serialize_config()
{
    std::ostringstream out;
    out << "page=" << g_set.page << "\n";
    out << "endpoint=" << g_set.endpoint_id << "\n";
    out << "encoding=" << g_set.encoding << "\n";
    out << "frame_ms_x10=" << g_set.frame_ms_x10 << "\n";
    out << "codec=" << g_set.codec << "\n";
    out << "proto_version=" << g_set.proto_version << "\n";
    out << "channels=" << g_set.channels << "\n";
    out << "sample_rate=" << g_set.sample_rate << "\n";
    out << "source_kind=" << g_set.source_kind << "\n";
    out << "host=" << g_set.host << "\n";
    out << "port=" << g_set.port << "\n";
    out << "auto_start=" << (g_set.auto_start ? 1 : 0) << "\n";
    out << "close_to_tray=" << (g_set.close_to_tray ? 1 : 0) << "\n";
    out << "log_level=" << g_set.log_level << "\n";
    out << "lang=" << g_set.lang << "\n";
    out << "uplink_device=" << g_set.uplink_device << "\n";
    out << "uplink_playback_device=" << g_set.uplink_playback_device << "\n";
    out << "uplink_mic_volume=" << g_set.uplink_mic_volume << "\n";
    out << "uplink_mic_gain=" << g_set.uplink_mic_gain << "\n";
    out << "uplink_out_volume=" << g_set.uplink_out_volume << "\n";
    out << "uplink_out_gain=" << g_set.uplink_out_gain << "\n";
    out << "cloud_relay=" << (g_set.cloud_relay_enabled ? 1 : 0) << "\n";
    out << "cloud_host=" << g_set.cloud_host << "\n";
    out << "cloud_port=" << g_set.cloud_port << "\n";
    out << "cloud_ca=" << g_set.cloud_ca_b64 << "\n";
    out << "cloud_token=" << g_set.cloud_token << "\n";
    out << "cloud_listen_mode=" << g_set.cloud_listen_mode << "\n";
    out << "cloud_single_stream=" << g_set.cloud_single_stream << "\n";
    out << "cloud_publish=" << (g_set.cloud_publish ? 1 : 0) << "\n";
    out << "direct_port=" << g_set.direct_port << "\n";
    out << "direct_host=" << g_set.direct_host << "\n";
    out << "direct_peer_port=" << g_set.direct_peer_port << "\n";
    out << "direct_code=" << g_set.direct_code << "\n";
    out << "direct_publish=" << (g_set.direct_publish ? 1 : 0) << "\n";
    return out.str();
}

static void save_config()
{
    const std::string body = serialize_config();
#ifdef _WIN32
    std::ofstream out(config_path(), std::ios::trunc);
    out << body;
#else
    // Write a sibling temp file and rename it over settings.ini: a crash or full disk mid-write
    // can no longer leave a truncated config that loses every setting on the next launch.
    const std::string target = config_path();
    const std::string tmp = target + ".tmp";
    {
        std::ofstream out(tmp, std::ios::trunc | std::ios::binary);
        if (!out) {
            return;
        }
        out << body;
        out.flush();
        if (!out.good()) {
            out.close();
            std::remove(tmp.c_str());
            return;
        }
    }
    if (std::rename(tmp.c_str(), target.c_str()) != 0) {
        std::remove(tmp.c_str());
    }
#endif
}

static void log_level_apply()
{
    static const spdlog::level::level_enum levels[] = {
        spdlog::level::trace, spdlog::level::debug, spdlog::level::info,
        spdlog::level::warn, spdlog::level::err,
    };
    int i = std::clamp(g_set.log_level, 0, 4);
    spdlog::set_level(levels[i]);
}

static void load_endpoints()
{
    g_endpoints.clear();
    g_addresses.clear();
    g_source_error.clear();
    try {
        if (!g_audio) {
            g_audio = std::make_shared<audio_manager>();
        }
        g_endpoints = g_set.source_kind == 1 ? g_audio->get_input_endpoint_list() : g_audio->get_endpoint_list();
        g_default_endpoint = g_set.source_kind == 1 ? g_audio->get_input_default_endpoint() : g_audio->get_default_endpoint();
        g_addresses = network_manager::get_address_list();
    } catch (const std::exception& e) {
        g_source_error = e.what();
    }
    if (g_addresses.empty()) {
        g_addresses.push_back(network_manager::get_default_address());
    }
    if (g_set.host.empty()) {
        g_set.host = network_manager::get_default_address();
        if (g_set.host.empty() && !g_addresses.empty()) {
            g_set.host = g_addresses.front();
        }
    }
    load_uplink_endpoints();
    g_endpoints_loaded = true;
}

/**
 * Render endpoints for the uplink dropdown. Separate from the Source page list because that one
 * follows source_kind and may be showing microphones.
 */
static void load_uplink_endpoints()
{
    g_uplink_endpoints.clear();
    try {
        if (!g_audio) {
            g_audio = std::make_shared<audio_manager>();
        }
        g_uplink_endpoints = g_audio->get_endpoint_list();
    } catch (const std::exception& e) {
        g_last_error = e.what();
    }

    // Auto-avoid the echo case: if the user left it on "default" and that default is exactly the
    // endpoint we capture from, move the uplink to a different one and say so.
    if ((g_set.uplink_device.empty() || g_set.uplink_device == "default") && uplink_echo_risk(g_set.uplink_device)) {
        auto alt = uplink_alternative_device();
        if (!alt.empty()) {
            g_set.uplink_device = alt;
            if (g_net) {
                g_net->set_uplink_device(alt);
            }
            spdlog::info("uplink auto-switched away from the capture endpoint: {}", alt);
        }
    }
}

// 0.0.0.0 listens on every adapter but is not something a phone can dial, so show the address
// Windows would pick as the best interface instead.
static std::string dial_address()
{
    const std::string& host = g_active.valid ? g_active.host : g_set.host;
    if (!host.empty() && host != "0.0.0.0") {
        return host;
    }
    std::string def = network_manager::get_default_address();
    if (!def.empty()) {
        return def;
    }
    return g_addresses.empty() ? host : g_addresses.front();
}

static std::string endpoint_label(const std::string& id, const std::string& name)
{
    std::string s;
    if (id == g_default_endpoint) {
        s += "\u2605 ";
    } else {
        s += "   ";
    }
    s += name.empty() ? id : name;
    return s;
}

static bool endpoint_available()
{
    if (g_set.endpoint_id.empty() || g_set.endpoint_id == "default") {
        return false;
    }
    for (auto& [id, name] : g_endpoints) {
        if (id == g_set.endpoint_id) {
            return true;
        }
    }
    return false;
}

// A saved device that is gone (unplugged headset, removed USB interface). Start passes
// the id through and capture then fails with "no longer available", so the combo must
// not claim the system default here.
static bool endpoint_stale()
{
    return !g_set.endpoint_id.empty() && g_set.endpoint_id != "default" && !endpoint_available();
}

static std::string endpoint_display()
{
    for (auto& [id, name] : g_endpoints) {
        if (id == g_set.endpoint_id) {
            return endpoint_label(id, name);
        }
    }
    if (endpoint_stale()) {
        return T("（已保存的设备不可用）", "(saved device unavailable)");
    }
    return g_set.source_kind == 1 ? T("\u2605 系统默认录音设备", "\u2605 System default input")
                                  : T("\u2605 系统默认输出", "\u2605 System default output");
}

static bool is_running()
{
    return g_net && g_net->is_running();
}

// Port shown to the phone: the port the server is actually bound to while running, otherwise the
// value that will be used on the next start.
static int display_port()
{
    return g_active.valid ? g_active.port : g_set.port;
}

static std::string display_source_label()
{
    return g_active.valid ? g_active.source_label : endpoint_display();
}

// Capture can die while the socket still listens (device unplugged, exclusive-mode grab). The
// server would then look "running" and send nothing, so the status page treats that as a fault.
static std::string capture_error()
{
    return g_audio ? g_audio->get_capture_error() : std::string();
}

static void server_start()
{
    if (!g_audio) {
        g_audio = std::make_shared<audio_manager>();
    }
    if (!g_net) {
        g_net = std::make_shared<network_manager>(g_audio);
    }
    g_active = ActiveSession{};
    g_audio->clear_capture_error();
    audio_manager::capture_config cfg;
    cfg.endpoint_id = g_set.endpoint_id;
    cfg.encoding = (audio_manager::encoding_t)g_set.encoding;
    cfg.channels = g_set.channels;
    cfg.sample_rate = g_set.sample_rate;
    cfg.loopback = g_set.source_kind == 0;
    cfg.frame_ms_x10 = g_set.frame_ms_x10;
    // Send sample format is 48 kHz / stereo; bit depth, frame length and codec are applied when
    // the capture thread builds its framer (stop + start). Protocol version can switch live.
    cfg.proto_version = g_set.proto_version == 1 ? 1 : 2;
    cfg.codec = (cfg.proto_version == 1 || g_set.codec != 1)
                    ? audio_manager::codec_t::codec_pcm
                    : audio_manager::codec_t::codec_opus;
    cfg.opus_bitrate = 160000;
    // The uplink renderers are configured per start, same as capture: changing them mid-session
    // would mean reopening a device the phone is actively streaming into.
    g_net->set_uplink_device(g_set.uplink_device);
    g_net->set_uplink_playback_device(g_set.uplink_playback_device);
    g_net->set_uplink_volume(0, g_set.uplink_mic_volume / 100.0f);
    g_net->set_uplink_gain(0, g_set.uplink_mic_gain / 100.0f);
    g_net->set_uplink_volume(1, g_set.uplink_out_volume / 100.0f);
    g_net->set_uplink_gain(1, g_set.uplink_out_gain / 100.0f);
    try {
        g_net->start_server(g_set.host, (uint16_t)g_set.port, cfg);
        // Attach the shared publish tap (Cloud and/or Direct) only after the capture/server is running.
        publish_tap_apply();
        g_active.valid = true;
        g_active.host = g_set.host;
        g_active.port = g_set.port;
        g_active.source_label = endpoint_display();
        g_active.source_kind = g_set.source_kind;
        g_active.endpoint_id = g_set.endpoint_id;
        g_active.encoding = g_set.encoding;
        g_active.frame_ms_x10 = g_set.frame_ms_x10;
        g_active.codec = cfg.codec == audio_manager::codec_t::codec_opus ? 1 : 0;
        g_last_error.clear();
        save_config();
    } catch (const std::exception& e) {
        g_active = ActiveSession{};
        g_last_error = e.what();
        spdlog::error("start failed: {}", e.what());
    }
}

static void server_stop()
{
    if (g_net) {
        // Detach the shared publish tap (Cloud and/or Direct) before capture stops; safe while
        // frames are in flight.
        g_net->set_v2_frame_tap(nullptr);
        try {
            g_net->stop_server();
        } catch (const std::exception& e) {
            g_last_error = e.what();
        }
    }
    g_active = ActiveSession{};
}

// ---------------------------------------------------------------- cloud relay lifecycle
static const char* cloud_device_name()
{
#ifdef _WIN32
    return "Windows desktop";
#else
    return "macOS desktop";
#endif
}

static std::string cloud_source_kind()
{
    return g_set.source_kind == 1 ? "mic" : "device";
}

static std::string cloud_publish_label()
{
    return std::string(cloud_device_name()) + (g_set.source_kind == 1 ? " microphone" : " audio");
}

// Rebuilds g_cloud.invite from the persisted host/port/CA/token fields.
static bool cloud_load_invite_from_settings()
{
    g_cloud.have_invite = false;
    g_cloud.invite = relay::invite_info{};
    g_cloud.invite_error.clear();
    if (g_set.cloud_host.empty() || g_set.cloud_ca_b64.empty() || g_set.cloud_token.empty()) {
        return false;
    }
    relay::invite_info inv;
    std::string err;
    const int port = std::clamp(g_set.cloud_port, 1, 65535);
    if (!relay::build_invite(g_set.cloud_host, (uint16_t)port, g_set.cloud_ca_b64, g_set.cloud_token, inv, &err)) {
        g_cloud.invite_error = err;
        return false;
    }
    g_cloud.invite = std::move(inv);
    g_cloud.have_invite = true;
    return true;
}

// network_manager holds a single capture-thread tap (v2_frame_tap), shared by Cloud publish and
// Direct publish. One combined callback is installed while either side wants frames; it captures
// shared_ptrs to both clients, and each push_published_frame is a thread-safe no-op when that
// side is not publish-active. Swapping the tap while capture runs is safe (shared_ptr copy).
static void publish_tap_apply()
{
    if (!g_net) {
        return;
    }
    const bool cloud_on = g_set.cloud_relay_enabled && g_set.cloud_publish && g_relay;
    const bool direct_on = g_set.direct_publish && g_direct;
    if (cloud_on || direct_on) {
        auto relay_client = cloud_on ? g_relay : nullptr;
        auto direct_client = direct_on ? g_direct : nullptr;
        g_net->set_v2_frame_tap([relay_client, direct_client](const uint8_t* frame, size_t len, uint8_t flags) {
            if (relay_client) {
                relay_client->push_published_frame(frame, len, flags);
            }
            if (direct_client) {
                direct_client->push_published_frame(frame, len, flags);
            }
        });
    } else {
        g_net->set_v2_frame_tap(nullptr);
    }
}

static void cloud_apply_publish()
{
    const bool on = g_set.cloud_relay_enabled && g_set.cloud_publish;
    const std::string kind = cloud_source_kind();
    const std::string label = cloud_publish_label();
    if (g_relay) {
        g_relay->set_publish(on, kind, label);
    }
    g_cloud.last_publish_kind = kind;
    g_cloud.last_publish_label = label;
    publish_tap_apply();
}

static void cloud_apply_mixer_selection()
{
    if (!g_mixer) {
        return;
    }
    g_mixer->set_listen_mode((relay_mixer::listen_mode)std::clamp(g_set.cloud_listen_mode, 0, 2));
    g_mixer->set_single_stream((uint32_t)std::max(0, g_set.cloud_single_stream));
}

static void cloud_create_objects()
{
    if (g_relay) {
        return;
    }
    g_relay = std::make_shared<relay::relay_client>(cloud_device_name());
    g_mixer = std::make_shared<relay_mixer>();
    auto mixer = g_mixer;
    // Media callback runs on the client's io thread; push_frame only enqueues (no blocking).
    g_relay->set_media_callback([mixer](uint16_t stream_id, const uint8_t* v2, size_t len) {
        mixer->push_frame(stream_id, v2, len);
    });
    // Runs on the mixer thread. g_relay stays valid until after mixer->stop() joins that thread.
    g_mixer->set_subscribe_callback([](const std::vector<uint32_t>& ids) {
        if (g_relay) {
            g_relay->set_subscriptions(ids);
        }
    });
    cloud_apply_mixer_selection();
    g_cloud_snap = relay::relay_client::snapshot_t{};
    g_cloud_mix = relay_mixer::stats_t{};
}

static void cloud_destroy_objects()
{
    // Order matters: clear the shared tap first (Direct may still publish), stop the mixer thread
    // (it may still call g_relay), then stop the relay io thread, then drop both objects and
    // rebuild the tap for Direct if Direct publish is still on.
    const bool had_objects = g_relay || g_mixer;
    if (g_net) {
        g_net->set_v2_frame_tap(nullptr);
    }
    if (g_mixer) {
        g_mixer->set_subscribe_callback(nullptr);
        g_mixer->stop();
    }
    if (g_relay) {
        g_relay->disconnect();
        g_relay->shutdown();
    }
    g_relay.reset();
    g_mixer.reset();
    g_cloud.connect_wanted = false;
    g_cloud_snap = relay::relay_client::snapshot_t{};
    g_cloud_mix = relay_mixer::stats_t{};
    if (had_objects) {
        publish_tap_apply(); // re-installs a Direct-only tap if Direct publish is on
    }
}

static void cloud_ensure()
{
    if (!g_set.cloud_relay_enabled) {
        return;
    }
    cloud_create_objects();
    if (!g_cloud.have_invite && g_cloud.invite_error.empty()) {
        cloud_load_invite_from_settings();
    }
    cloud_apply_publish();
}

static void cloud_shutdown_all()
{
    cloud_destroy_objects();
    g_cloud.invite_error.clear();
}

static void cloud_connect()
{
    if (!g_set.cloud_relay_enabled) {
        return;
    }
    cloud_create_objects();
    if (!g_cloud.have_invite) {
        return;
    }
    g_cloud.connect_wanted = true;
    cloud_apply_mixer_selection();
    // Open the default render endpoint and start the 10 ms mixer thread. A device failure is
    // kept in stats().error (shown on the Cloud page) and does not block publishing.
    g_mixer->start("");
    g_relay->connect(g_cloud.invite);
    cloud_apply_publish();
}

static void cloud_disconnect()
{
    g_cloud.connect_wanted = false;
    if (g_relay) {
        g_relay->disconnect();
    }
    if (g_mixer) {
        g_mixer->stop();
    }
}

static std::string cloud_format_time(int64_t unix_sec)
{
    if (unix_sec <= 0) {
        return T("未知", "unknown");
    }
    const std::time_t t = (std::time_t)unix_sec;
    std::tm tm{};
#ifdef _WIN32
    if (localtime_s(&tm, &t) != 0) {
        return T("未知", "unknown");
    }
#else
    if (!localtime_r(&t, &tm)) {
        return T("未知", "unknown");
    }
#endif
    char buf[32] = {};
    if (std::strftime(buf, sizeof(buf), "%Y-%m-%d %H:%M", &tm) == 0) {
        return T("未知", "unknown");
    }
    return buf;
}

static const char* cloud_state_label(relay::relay_client::state_t s)
{
    switch (s) {
    case relay::relay_client::state_t::disconnected: return T("未连接", "Disconnected");
    case relay::relay_client::state_t::connecting: return T("连接中…", "Connecting...");
    case relay::relay_client::state_t::authenticating: return T("TLS 握手中 / 认证中…", "TLS handshake / authenticating...");
    case relay::relay_client::state_t::connected: return T("已连接", "Connected");
    case relay::relay_client::state_t::reconnecting: return T("重新连接中…", "Reconnecting...");
    }
    return T("未连接", "Disconnected");
}

static bool cloud_connection_busy(const relay::relay_client::snapshot_t& s)
{
    return s.state != relay::relay_client::state_t::disconnected;
}

// Shared by the cloud and Direct pages: convert a snapshot stream list for relay_mixer.
template <typename Stream>
static std::vector<relay_mixer::stream_desc> to_mixer_descs(const std::vector<Stream>& streams)
{
    std::vector<relay_mixer::stream_desc> descs;
    descs.reserve(streams.size());
    for (const auto& s : streams) {
        relay_mixer::stream_desc d;
        d.stream_id = s.stream_id;
        d.identity = s.identity;
        d.label = s.label;
        d.source_kind = s.source_kind;
        d.channels = s.channels;
        d.frame_ms = s.frame_ms;
        descs.push_back(std::move(d));
    }
    return descs;
}

// Called once per UI poll: refresh the snapshot, hand the stream list to the mixer and feed the
// mixer's subscribe decision back to the relay client.
static void cloud_poll()
{
    if (!g_set.cloud_relay_enabled || !g_relay || !g_mixer) {
        return;
    }
    g_cloud_snap = g_relay->snapshot();
    g_cloud_mix = g_mixer->stats();
    // Follow a Send-page capture source change while publishing (source_kind / label).
    if (g_set.cloud_publish &&
        (cloud_source_kind() != g_cloud.last_publish_kind || cloud_publish_label() != g_cloud.last_publish_label)) {
        cloud_apply_publish();
    }
    g_mixer->update_streams(to_mixer_descs(g_cloud_snap.streams), g_cloud_snap.own_stream_id);
    // Clear a single-stream pick whose stream vanished (or became our own stream).
    if (g_set.cloud_single_stream != 0 &&
        g_cloud_snap.state == relay::relay_client::state_t::connected) {
        bool found = false;
        for (const auto& s : g_cloud_snap.streams) {
            if ((int)s.stream_id == g_set.cloud_single_stream && s.stream_id != g_cloud_snap.own_stream_id) {
                found = true;
                break;
            }
        }
        if (!found) {
            g_set.cloud_single_stream = 0;
            g_mixer->set_single_stream(0);
            save_config();
        }
    }
}

// ---------------------------------------------------------------- direct LAN lifecycle
// Direct LAN has no subscription protocol: every received stream is rendered, and only received
// remote ids are handed to the mixer (own_stream_id 0; our published id is the peer's id).
static void direct_apply_mixer_mode()
{
    if (!g_direct_mixer) {
        return;
    }
    g_direct_mixer->set_subscribe_callback(nullptr);
    g_direct_mixer->set_listen_mode(relay_mixer::listen_mode::mix_all);
    g_direct_mixer->set_single_stream(0);
}

static void direct_apply_publish()
{
    const bool on = g_set.direct_publish;
    const std::string kind = cloud_source_kind();
    const std::string label = cloud_publish_label();
    if (g_direct) {
        g_direct->set_publish(on, kind, label);
    }
    g_direct_ui.last_publish_kind = kind;
    g_direct_ui.last_publish_label = label;
    publish_tap_apply();
}

static void direct_create_objects()
{
    if (g_direct) {
        return;
    }
    g_direct = std::make_shared<direct::direct_peer>(cloud_device_name());
    g_direct_mixer = std::make_shared<relay_mixer>();
    auto mixer = g_direct_mixer;
    // Media callback runs on the peer's io thread; push_frame only enqueues (no blocking).
    g_direct->set_media_callback([mixer](uint16_t stream_id, const uint8_t* v2, size_t len) {
        mixer->push_frame(stream_id, v2, len);
    });
    direct_apply_mixer_mode();
    g_direct_snap = direct::direct_peer::snapshot_t{};
    g_direct_mix = relay_mixer::stats_t{};
    // Apply the persisted publish preference (set_publish only records it while not connected).
    direct_apply_publish();
}

static void direct_ensure()
{
    direct_create_objects();
}

static void direct_shutdown_all()
{
    g_direct_ui.want_active = false;
    // Order matters: clear the shared tap first so the capture thread stops queueing into the
    // objects we are about to stop (the tap's captured shared_ptrs keep an in-flight push valid),
    // stop the mixer thread, then stop the direct io thread, then drop both objects and rebuild
    // the tap for Cloud if Cloud publish is still on.
    if (g_net) {
        g_net->set_v2_frame_tap(nullptr);
    }
    if (g_direct_mixer) {
        g_direct_mixer->stop();
    }
    if (g_direct) {
        g_direct->disconnect();
        g_direct->shutdown();
    }
    g_direct.reset();
    g_direct_mixer.reset();
    g_direct_snap = direct::direct_peer::snapshot_t{};
    g_direct_mix = relay_mixer::stats_t{};
    publish_tap_apply();
}

static void direct_start_host()
{
    direct_ensure();
    const int port = std::clamp(g_set.direct_port, 1, 65535);
    g_set.direct_port = port;
    // A fresh code every time hosting starts (docs/20-direct-lan.md §3 step 1).
    const std::string code = direct::direct_peer::generate_pairing_code();
    g_direct_ui.want_active = true;
    g_direct_ui.host_mode = true;
    g_direct_ui.listen_port = (uint16_t)port;
    g_direct_ui.pairing_code = code;
    g_direct_ui.join_host.clear();
    g_direct_ui.join_port = 0;
    g_direct_ui.join_code.clear();
    g_direct_ui.publish_note.clear();
    direct_apply_mixer_mode();
    g_direct_mixer->start("");
    g_direct->start_host((uint16_t)port, code);
    direct_apply_publish();
    save_config();
}

static void direct_join()
{
    direct_ensure();
    const std::string host = trim_cap_ascii(g_set.direct_host, 255);
    const std::string code = trim_cap_ascii(g_set.direct_code, 32);
    const int port = std::clamp(g_set.direct_peer_port, 1, 65535);
    g_set.direct_host = host;
    g_set.direct_code = code;
    g_set.direct_peer_port = port;
    g_direct_ui.want_active = true;
    g_direct_ui.host_mode = false;
    g_direct_ui.listen_port = 0;
    g_direct_ui.pairing_code.clear();
    g_direct_ui.join_host = host;
    g_direct_ui.join_port = (uint16_t)port;
    g_direct_ui.join_code = code;
    g_direct_ui.publish_note.clear();
    direct_apply_mixer_mode();
    g_direct_mixer->start("");
    // direct_peer validates host/port/code and reports failures through snapshot().last_error.
    g_direct->connect(host, (uint16_t)port, code);
    direct_apply_publish();
    save_config();
}

static void direct_disconnect()
{
    g_direct_ui.want_active = false;
    if (g_direct) {
        g_direct->disconnect();
    }
    if (g_direct_mixer) {
        g_direct_mixer->stop();
    }
}

// Called once per UI poll: refresh the snapshot, stop the mixer after a NEW failure (state_seq
// tells a fresh failure from the stale snapshot of the previous one while a retry is in flight),
// follow capture-source changes while publishing, and feed received streams to the Direct mixer.
static void direct_poll()
{
    if (!g_direct || !g_direct_mixer) {
        return;
    }
    g_direct_snap = g_direct->snapshot();
    g_direct_mix = g_direct_mixer->stats();
    if (g_direct_snap.state == direct::direct_peer::state_t::failed &&
        g_direct_snap.state_seq != g_direct_ui.last_failed_seq) {
        g_direct_ui.last_failed_seq = g_direct_snap.state_seq;
        if (g_direct_ui.want_active) {
            // Bind error, wrong code, timeout, connection closed: free the render endpoint; the
            // page shows the error and the start/join button again.
            g_direct_ui.want_active = false;
            g_direct_mixer->stop();
        }
    }
    if (g_set.direct_publish &&
        (cloud_source_kind() != g_direct_ui.last_publish_kind ||
         cloud_publish_label() != g_direct_ui.last_publish_label)) {
        direct_apply_publish();
    }
    // streams holds RECEIVED remote ids only; our published id is peer-local => own id 0.
    g_direct_mixer->update_streams(to_mixer_descs(g_direct_snap.streams), 0);
}

// Polls both link objects at 10 Hz: snapshots (stream lists) go to the mixers, publish-source
// changes are followed, and a failure stops the Direct mixer. Runs from the main loop, NOT from
// draw_ui(): a window hidden to the tray or minimised skips drawing, but a running Cloud/Direct
// session must still learn about new streams (the mixer drops frames of unknown ids).
static void poll_links()
{
    static auto last = std::chrono::steady_clock::time_point{};
    const auto now = std::chrono::steady_clock::now();
    if (last.time_since_epoch().count() != 0 && now - last < std::chrono::milliseconds(100)) {
        return;
    }
    last = now;
    cloud_poll();
    direct_poll();
}

// ---------------------------------------------------------------- fonts / style
static void load_fonts(float scale)
{
    ImGuiIO& io = ImGui::GetIO();
    io.Fonts->Clear();

    static const ImWchar ranges[] = {
        0x0020, 0x00FF, // latin
        0x2000, 0x206F, // general punctuation (… ‘ ’)
        0x2190, 0x21FF, // arrows (→ ←)
        0x25A0, 0x25FF, // geometric shapes (● ○ ▶)
        0x2600, 0x26FF, // misc symbols (★ ⚠)
        0x3000, 0x30FF, // CJK punctuation + kana
        0x4E00, 0x9FA5, // CJK ideographs
        0xFF00, 0xFFEF, // fullwidth forms
        0,
    };

#ifdef _WIN32
    const char* candidates[] = {
        "C:\\Windows\\Fonts\\msyh.ttc",
        "C:\\Windows\\Fonts\\msyh.ttf",
        "C:\\Windows\\Fonts\\simhei.ttf",
    };
    const int candidate_faces[] = { 0, 0, 0 };
#else
    // macOS .ttc collections hold several regional faces: PingFang.ttc face 0 is Hong Kong and
    // face 3 is Simplified Chinese; STHeiti Medium face 0 is Traditional and face 1 Simplified.
    // Loading face 0 made 稳/远/迟 render as '?'. The shell resolves both path and face index
    // through CoreText; the fallback paths carry their known SC face indices.
    const platform_mac::UiFont mac_font = platform_mac::resolve_ui_font();
    const char* candidates[] = {
        mac_font.path.empty() ? "" : mac_font.path.c_str(),
        "/System/Library/Fonts/PingFang.ttc",
        "/System/Library/Fonts/Hiragino Sans GB.ttc",
        "/System/Library/Fonts/STHeiti Medium.ttc",
        "/System/Library/Fonts/STHeiti Light.ttc",
        "/System/Library/Fonts/Supplemental/Songti.ttc",
        "/System/Library/Fonts/Supplemental/Arial Unicode.ttf",
        "/Library/Fonts/Arial Unicode.ttf",
    };
    const int candidate_faces[] = { mac_font.face_index, 3, 0, 1, 1, 0, 0, 0 };
#endif

    auto load = [&](float px) -> ImFont* {
        for (size_t i = 0; i < sizeof(candidates) / sizeof(candidates[0]); i++) {
            if (!candidates[i] || !candidates[i][0]) {
                continue;
            }
            ImFontConfig cfg;
            cfg.FontDataOwnedByAtlas = true;
            cfg.FontNo = candidate_faces[i];
            if (ImFont* f = io.Fonts->AddFontFromFileTTF(candidates[i], px, &cfg, ranges)) {
                return f;
            }
        }
        return nullptr;
    };

    g_font_body = load(15.5f * scale);
    if (!g_font_body) {
        g_font_body = io.Fonts->AddFontDefault();
    }
    g_font_h1 = load(23.0f * scale);
    if (!g_font_h1) {
        g_font_h1 = g_font_body;
    }
    io.FontDefault = g_font_body;
}

static void apply_style(float scale)
{
    ImGuiStyle& s = ImGui::GetStyle();
    s.WindowPadding = ImVec2(0, 0);
    s.FramePadding = ImVec2(12, 8);
    s.ItemSpacing = ImVec2(10, 9);
    s.ItemInnerSpacing = ImVec2(8, 7);
    s.CellPadding = ImVec2(8, 4);
    s.IndentSpacing = 18;
    s.WindowRounding = 0;
    s.ChildRounding = 12;
    s.FrameRounding = 8;
    s.PopupRounding = 10;
    s.ScrollbarRounding = 8;
    s.GrabRounding = 8;
    s.WindowBorderSize = 0;
    s.ChildBorderSize = 1;
    s.FrameBorderSize = 1;
    s.PopupBorderSize = 1;
    s.ScrollbarSize = 10;

    ImVec4* c = s.Colors;
    c[ImGuiCol_Text] = kText;
    c[ImGuiCol_TextDisabled] = kDim;
    c[ImGuiCol_WindowBg] = kCanvas;
    c[ImGuiCol_ChildBg] = kCard;
    c[ImGuiCol_PopupBg] = rgb(249, 254, 255);          // sky1, slightly lifted by the border
    c[ImGuiCol_Border] = kBorder;
    c[ImGuiCol_BorderShadow] = ImVec4(0, 0, 0, 0);
    c[ImGuiCol_FrameBg] = kRaised;
    c[ImGuiCol_FrameBgHovered] = kRaisedHi;
    c[ImGuiCol_FrameBgActive] = rgb(209, 240, 250);    // sky4
    c[ImGuiCol_TitleBg] = kSidebar;
    c[ImGuiCol_TitleBgActive] = kSidebar;
    c[ImGuiCol_Button] = kRaised;
    c[ImGuiCol_ButtonHovered] = kRaisedHi;
    c[ImGuiCol_ButtonActive] = rgb(209, 240, 250);     // sky4
    c[ImGuiCol_Header] = kAccentSoft;
    c[ImGuiCol_HeaderHovered] = rgb(225, 246, 253);    // sky3
    c[ImGuiCol_HeaderActive] = rgb(209, 240, 250);     // sky4
    c[ImGuiCol_Separator] = kBorder;
    c[ImGuiCol_SeparatorHovered] = kBorderHi;
    c[ImGuiCol_SeparatorActive] = kBorderHi;
    // Ticked box: teal fill with a white tick. The tick was kAccentHi, which on a teal fill was
    // teal-on-teal; white is what the light palette needs.
    c[ImGuiCol_CheckMark] = ImVec4(1, 1, 1, 1);
    // ImGui 1.93 draws a checked checkbox with ImGuiCol_CheckboxSelectedBg instead of FrameBg.
    // Leaving it unset kept the default dark fill, so every ticked box showed as a black square
    // with a teal tick in the middle of the new light theme.
    c[ImGuiCol_CheckboxSelectedBg] = kBtn;             // teal11 fill
    c[ImGuiCol_SliderGrab] = kAccent;
    c[ImGuiCol_SliderGrabActive] = kAccentHi;
    // Keyboard navigation needs a visible focus cursor; hiding it left arrow/Tab focus invisible.
    c[ImGuiCol_NavHighlight] = kAccent;
    c[ImGuiCol_ScrollbarBg] = ImVec4(0, 0, 0, 0);
    c[ImGuiCol_ScrollbarGrab] = rgb(205, 206, 214);    // slate7
    c[ImGuiCol_ScrollbarGrabHovered] = rgb(185, 187, 198); // slate8
    c[ImGuiCol_ScrollbarGrabActive] = rgb(139, 141, 152);  // slate9
    c[ImGuiCol_TableBorderLight] = kBorder;
    c[ImGuiCol_TableBorderStrong] = kBorderHi;

    s.ScaleAllSizes(scale);
    // ScaleAllSizes truncates 1 * 0.84 to 0. Restore hairline borders so cards, inputs,
    // buttons, chips and the sidebar keep their edges at compact Mac scales.
    s.ChildBorderSize = 1.0f;
    s.FrameBorderSize = 1.0f;
    s.PopupBorderSize = 1.0f;
}

// ---------------------------------------------------------------- widgets
static void page_header(const char* title, const char* subtitle)
{
    ImGui::PushFont(g_font_h1);
    ImGui::TextUnformatted(title);
    ImGui::PopFont();
    ImGui::Dummy(ImVec2(0, 2));
    ImGui::PushStyleColor(ImGuiCol_Text, kMuted);
    // Wrapped: the English subtitles are full sentences and the window can be as narrow as 900 px,
    // where an unwrapped subtitle ran past the right edge and lost its tail.
    ImGui::TextWrapped("%s", subtitle);
    ImGui::PopStyleColor();
    ImGui::SetCursorPosY(ImGui::GetCursorPosY() - ImGui::GetStyle().ItemSpacing.y);
    ImGui::Dummy(ImVec2(0, 10 * g_scale));
}

static void card_begin_tint(const char* id, ImVec4 bg, ImVec4 border)
{
    ImGui::PushStyleColor(ImGuiCol_ChildBg, bg);
    ImGui::PushStyleColor(ImGuiCol_Border, border);
    ImGui::PushStyleVar(ImGuiStyleVar_WindowPadding, ImVec2(20 * g_scale, 14 * g_scale));
    ImGui::BeginChild(id, ImVec2(0, 0), ImGuiChildFlags_AutoResizeY | ImGuiChildFlags_Borders | ImGuiChildFlags_AlwaysUseWindowPadding,
                      ImGuiWindowFlags_NoScrollbar);
}

static void card_begin(const char* id)
{
    card_begin_tint(id, kCard, kBorder);
}

static void card_end()
{
    ImGui::EndChild();
    ImGui::PopStyleVar();
    ImGui::PopStyleColor(2);
    // ImGui adds ItemSpacing before and after the spacing Dummy, so take one back out;
    // otherwise cards end up 40 px apart instead of the intended 12.
    ImGui::SetCursorPosY(ImGui::GetCursorPosY() - ImGui::GetStyle().ItemSpacing.y);
    ImGui::Dummy(ImVec2(0, 8 * g_scale));
}

static void card_title(const char* text)
{
    // Accent dot hangs in the card padding so the label lines up with the controls below it.
    ImDrawList* dl = ImGui::GetWindowDrawList();
    ImVec2 p = ImGui::GetCursorScreenPos();
    const float line = ImGui::GetTextLineHeight();
    const float d = 6.0f * g_scale;
    const float off = d + 9.0f * g_scale;
    dl->AddRectFilled(ImVec2(p.x - off, p.y + (line - d) * 0.5f), ImVec2(p.x - off + d, p.y + (line + d) * 0.5f),
                      ImGui::GetColorU32(kAccentHi), d * 0.5f);
    ImGui::TextUnformatted(text);
    ImGui::Dummy(ImVec2(0, 4.0f * g_scale));
}

static bool primary_button(const char* label, ImVec2 size)
{
    ImGui::PushStyleColor(ImGuiCol_Text, rgb(255, 255, 255));
    ImGui::PushStyleColor(ImGuiCol_Button, kBtn);
    ImGui::PushStyleColor(ImGuiCol_ButtonHovered, kBtnHi);
    ImGui::PushStyleColor(ImGuiCol_ButtonActive, kBtnLo);
    ImGui::PushStyleColor(ImGuiCol_Border, kBtn);
    bool r = ImGui::Button(label, size);
    ImGui::PopStyleColor(5);
    return r;
}

static bool danger_button(const char* label, ImVec2 size)
{
    ImGui::PushStyleColor(ImGuiCol_Text, rgb(255, 255, 255));
    ImGui::PushStyleColor(ImGuiCol_Button, kRed);
    ImGui::PushStyleColor(ImGuiCol_ButtonHovered, kRedHi);
    ImGui::PushStyleColor(ImGuiCol_ButtonActive, kRedLo);
    ImGui::PushStyleColor(ImGuiCol_Border, kRedHi);
    bool r = ImGui::Button(label, size);
    ImGui::PopStyleColor(5);
    return r;
}

// Two-state chip used for either/or choices (output/input).
static bool segment_button(const char* label, bool active, ImVec2 size)
{
    ImGui::PushStyleColor(ImGuiCol_Button, active ? kAccentSoft : kRaised);
    ImGui::PushStyleColor(ImGuiCol_ButtonHovered, active ? kAccentSoft : kRaisedHi);
    ImGui::PushStyleColor(ImGuiCol_ButtonActive, active ? kAccentSoft : kRaisedHi);
    ImGui::PushStyleColor(ImGuiCol_Border, active ? kAccent : kBorder);
    ImGui::PushStyleColor(ImGuiCol_Text, active ? kAccentText : kMuted);
    bool r = ImGui::Button(label, size);
    ImGui::PopStyleColor(5);
    return r;
}

// The global FramePadding (12, 8) makes a stock Checkbox a 36 px rounded box that reads as a
// button, so checkboxes get their own tighter frame while the label keeps normal spacing.
static bool checkbox(const char* label, bool* v)
{
    ImGui::PushStyleVar(ImGuiStyleVar_FramePadding, ImVec2(3 * g_scale, 3 * g_scale));
    ImGui::PushStyleVar(ImGuiStyleVar_ItemInnerSpacing,
                        ImVec2(9 * g_scale, ImGui::GetStyle().ItemInnerSpacing.y));
    // An unticked box: white with a visible slate border. The global FrameBg is slate3, which on a
    // white card reads as a grey blob; and FrameBorderSize has to be 1 here or the box has no edge
    // at all against the card.
    ImGui::PushStyleColor(ImGuiCol_FrameBg, rgb(255, 255, 255));
    ImGui::PushStyleColor(ImGuiCol_FrameBgHovered, rgb(241, 250, 253));   // sky2
    ImGui::PushStyleColor(ImGuiCol_FrameBgActive, rgb(225, 246, 253));    // sky3
    ImGui::PushStyleColor(ImGuiCol_Border, kBorderHi);
    ImGui::PushStyleVar(ImGuiStyleVar_FrameBorderSize, 1.0f);
    bool r = ImGui::Checkbox(label, v);
    ImGui::PopStyleVar(3);
    ImGui::PopStyleColor(4);
    return r;
}

// Per-slider transient state, keyed by the widget id. Only the edit buffer and the keyboard-focus
// request live here; the value itself stays in the caller's int.
struct slider_state_t {
    bool focus = false;
    // Set on the double-click frame. The mouse is still held down then, so without this the drag
    // branch on the very next frame would immediately pull the value back off 100 %.
    bool hold = false;
    char buf[16] = {};
};

static slider_state_t& slider_state(const char* id)
{
    static std::map<std::string, slider_state_t> states;
    return states[id];
}

/**
 * A slider drawn the way an audio app draws one: a thin track with a round knob at the end of the
 * filled part, and the value right after it.
 *
 *   drag                    → change
 *   double-click the track  → back to 100 % (the neutral value for volume and gain)
 *   double-click the number → type the value in a small popup; Enter commits, Esc cancels
 *
 * The editor is a popup on purpose. An inline InputText changed the row's height and the next
 * label ("Gain") moved up over its own slider — the popup leaves the row's layout untouched.
 *
 * Returns true on the frames where the value actually changed, so the caller can push it to the
 * running renderer without restarting anything.
 */
static bool percent_slider(const char* id, int* value, int min_v, int max_v)
{
    slider_state_t& st = slider_state(id);
    ImGui::PushID(id);

    const ImVec2 avail = ImGui::GetContentRegionAvail();
    const ImVec2 p = ImGui::GetCursorScreenPos();
    const float h = ImGui::GetFrameHeight();
    const float kr = 8.0f * g_scale;    // knob radius
    const float th = 5.0f * g_scale;    // track thickness
    const float gap = 10.0f * g_scale;

    // Reserve the width of the widest possible reading ("300 %") so the track does not shift
    // around while the value changes.
    char widest[16];
    snprintf(widest, sizeof(widest), "%d %%", max_v);
    const float num_w = ImGui::CalcTextSize(widest).x + 6.0f * g_scale;
    float track_w = avail.x - num_w - gap;
    const bool split = track_w >= 60.0f * g_scale;
    if (!split) {
        track_w = avail.x;    // too narrow to split: draw the number on top of the track
    }
    const float num_x = split ? p.x + track_w + gap : p.x + track_w - num_w;

    const float cy = p.y + h * 0.5f;
    const float x0 = p.x + kr;
    const float x1 = p.x + track_w - kr;

    bool changed = false;

    // The button spans the whole row, not just the track: the number lives to the right of the
    // track, and an item only sees clicks inside its own bounds.
    ImGui::InvisibleButton("##track", ImVec2(avail.x, h));
    const bool hovered = ImGui::IsItemHovered();
    const bool active = ImGui::IsItemActive();

    char txt[16];
    snprintf(txt, sizeof(txt), "%d %%", *value);
    const ImVec2 ts = ImGui::CalcTextSize(txt);
    const ImVec2 mouse = ImGui::GetIO().MousePos;
    const bool on_number = mouse.x >= num_x && mouse.x <= num_x + num_w && mouse.y >= p.y && mouse.y <= p.y + h;
    const bool on_track = mouse.x >= p.x && mouse.x <= p.x + track_w;
    const bool dbl = ImGui::IsMouseDoubleClicked(ImGuiMouseButton_Left);

    if (dbl && on_number) {
        snprintf(st.buf, sizeof(st.buf), "%d", *value);
        st.focus = true;
        ImGui::OpenPopup("##num_edit");
    } else if (dbl && hovered) {
        const int neutral = std::clamp(100, min_v, max_v);
        if (neutral != *value) {
            *value = neutral;
            changed = true;
        }
        st.hold = true;
    } else if (active && on_track && !st.hold) {
        // Follow the cursor while dragging. Click-to-jump comes for free: the first frame is active.
        const float t = std::clamp((mouse.x - x0) / (x1 - x0), 0.0f, 1.0f);
        const int v = (int)std::lround(min_v + t * (max_v - min_v));
        if (v != *value) {
            *value = v;
            changed = true;
        }
    }
    if (!ImGui::IsMouseDown(ImGuiMouseButton_Left)) {
        st.hold = false;
    }

    const float t = (*value - min_v) / float(max_v - min_v);
    const float kx = x0 + (x1 - x0) * t;

    ImDrawList* dl = ImGui::GetWindowDrawList();
    dl->AddRectFilled(ImVec2(p.x, cy - th * 0.5f), ImVec2(p.x + track_w, cy + th * 0.5f),
                      ImGui::GetColorU32(rgb(226, 228, 235)), th * 0.5f);    // slate5 track
    if (kx > p.x) {
        dl->AddRectFilled(ImVec2(p.x, cy - th * 0.5f), ImVec2(kx, cy + th * 0.5f),
                          ImGui::GetColorU32(hovered || active ? kAccentHi : kAccent), th * 0.5f);
    }
    dl->AddCircleFilled(ImVec2(kx, cy + 1.0f * g_scale), kr, ImGui::GetColorU32(ImVec4(0, 0, 0, 0.10f)));
    dl->AddCircleFilled(ImVec2(kx, cy), kr, ImGui::GetColorU32(kCard));
    dl->AddCircle(ImVec2(kx, cy), kr - 0.5f * g_scale, ImGui::GetColorU32(active ? kAccentHi : kAccent), 0,
                  1.5f * g_scale);
    dl->AddText(ImVec2(num_x + (num_w - ts.x) * 0.5f, cy - ts.y * 0.5f),
                ImGui::GetColorU32(on_number || hovered ? kText : kMuted), txt);

    // Only over the number, and never while the editor is open — the popup appears right under the
    // cursor, so an always-on tooltip would sit on top of its own input field.
    if (on_number && !ImGui::IsPopupOpen("##num_edit")) {
        ImGui::SetTooltip("%s", T("双击数字：输入数值　双击轨道：回到 100 %",
                                  "Double-click the number to type it · double-click the track for 100 %"));
    }

    if (ImGui::BeginPopup("##num_edit")) {
        ImGui::TextUnformatted(T("输入数值", "Enter a value"));
        if (st.focus) {
            ImGui::SetKeyboardFocusHere();
            st.focus = false;
        }
        ImGui::SetNextItemWidth(sc(110));
        // CharsDecimal keeps letters out; AutoSelectAll lets the user type straight over "100".
        const bool committed = ImGui::InputText("##v", st.buf, sizeof(st.buf),
                                                ImGuiInputTextFlags_CharsDecimal |
                                                    ImGuiInputTextFlags_EnterReturnsTrue |
                                                    ImGuiInputTextFlags_AutoSelectAll);
        ImGui::PushStyleColor(ImGuiCol_Text, kMuted);
        ImGui::Text("%d – %d %%", min_v, max_v);
        ImGui::PopStyleColor();
        if (committed) {
            const int v = std::clamp(atoi(st.buf), min_v, max_v);
            if (v != *value) {
                *value = v;
                changed = true;
            }
            ImGui::CloseCurrentPopup();
        }
        if (ImGui::IsKeyPressed(ImGuiKey_Escape, false)) {
            ImGui::CloseCurrentPopup();
        }
        ImGui::EndPopup();
    } else if (!ImGui::IsPopupOpen("##num_edit")) {
        // The popup really closed (gone from the stack, not just unsubmitted this frame);
        // don't carry the focus-steal request over to the next open.
        st.focus = false;
    }

    ImGui::PopID();
    return changed;
}

static void set_source_kind(int kind)
{
    if (g_set.source_kind == kind) {
        return;
    }
    g_set.source_kind = kind;
    g_set.endpoint_id = "default";
    load_endpoints();
}

static void muted(const char* text)
{
    ImGui::PushStyleColor(ImGuiCol_Text, kMuted);
    // TextWrapped, not TextUnformatted: the explanation rows are full sentences, and without
    // wrapping they ran past the card's right edge and were clipped mid-character.
    ImGui::TextWrapped("%s", text);
    ImGui::PopStyleColor();
}

// Bullet + wrapped text. ImGui::BulletText() measures its label with wrapping disabled
// (imgui_widgets.cpp: CalcTextSize(text, false)), so the long bullets on the Link page ran past
// the card's right edge and were clipped mid-character. Bullet() ends with SameLine(), so the
// wrapped text starts right after the dot and wraps at the card edge.
static void bullet_wrapped(const std::string& text)
{
    ImGui::Bullet();
    ImGui::TextWrapped("%s", text.c_str());
}

/**
 * A hint on the left and a button pinned to the card's right edge.
 *
 * The old code drew the wrapped hint first and then pulled the button back with
 * SameLine(avail - width), which placed the button on top of the hint's last line: the tail of
 * "…then pick the cable here" sat underneath "Open sound settings".
 */
static bool hint_and_button(const char* hint, const char* button, ImVec2 button_size, ImVec4 hint_color)
{
    ImGui::PushID(hint);
    const ImVec2 origin = ImGui::GetCursorScreenPos();
    const float row_w = ImGui::GetContentRegionAvail().x;

    // PushTextWrapPos + TextUnformatted, not TextWrapped: TextWrapped pushes its own wrap position
    // (0 = window edge) and would cancel the narrower one the button needs.
    ImGui::PushTextWrapPos(ImGui::GetCursorPosX() + row_w - button_size.x - sc(18));
    ImGui::PushStyleColor(ImGuiCol_Text, hint_color);
    ImGui::TextUnformatted(hint);
    ImGui::PopStyleColor();
    ImGui::PopTextWrapPos();
    const float hint_bottom = ImGui::GetCursorScreenPos().y;

    ImGui::SetCursorScreenPos(ImVec2(origin.x + row_w - button_size.x, origin.y));
    const bool pressed = ImGui::Button(button, button_size);
    const float button_bottom = ImGui::GetCursorScreenPos().y;

    // Reserve the whole row, tallest side wins. SetCursorScreenPos on its own does not extend the
    // parent's content bounds (ImGui asserts on that), so the row is closed out with a Dummy that
    // spans it; the cursor then lands exactly where the next item expects it.
    const float row_h = std::max(hint_bottom, button_bottom) - origin.y - ImGui::GetStyle().ItemSpacing.y;
    ImGui::SetCursorScreenPos(origin);
    ImGui::Dummy(ImVec2(row_w, row_h));
    ImGui::PopID();
    return pressed;
}

static bool hint_and_button(const char* hint, const char* button, ImVec2 button_size)
{
    return hint_and_button(hint, button, button_size, kMuted);
}

// Natural width of a text button = label + FramePadding on both sides. Buttons are clipped to their
// bb, so a fixed width narrower than the label cuts the text off mid-word.
static float button_width(const char* label)
{
    return ImGui::CalcTextSize(label).x + ImGui::GetStyle().FramePadding.x * 2.0f;
}

// Width that shows the longest combo entry (plus the arrow) without clipping, capped to the row.
static float combo_width(const char* const* items, int count, float min_w)
{
    float w = min_w * g_scale;
    for (int i = 0; i < count; i++) {
        w = std::max(w, ImGui::CalcTextSize(items[i]).x + ImGui::GetFrameHeight() + sc(10));
    }
    return std::min(w, std::max(sc(120), ImGui::GetContentRegionAvail().x));
}

static void stat_block(const char* label, const std::string& value, const char* hint)
{
    ImGui::BeginGroup();
    ImGui::PushStyleColor(ImGuiCol_Text, kMuted);
    ImGui::TextUnformatted(label);
    ImGui::PopStyleColor();
    ImGui::PushFont(g_font_h1);
    ImGui::TextUnformatted(value.c_str());
    ImGui::PopFont();
    if (hint && *hint) {
        ImGui::PushStyleColor(ImGuiCol_Text, kMuted);
        ImGui::TextUnformatted(hint);
        ImGui::PopStyleColor();
    }
    ImGui::EndGroup();
}

// Sidebar entry: pill background when selected, accent bar on the left, hover feedback otherwise.
static bool nav_item(const char* label, bool selected)
{
    const float h = 38.0f * g_scale;
    ImVec2 p = ImGui::GetCursorScreenPos();
    const float w = ImGui::GetContentRegionAvail().x;
    bool clicked = ImGui::InvisibleButton(label, ImVec2(w, h));
    const bool hovered = ImGui::IsItemHovered();

    ImDrawList* dl = ImGui::GetWindowDrawList();
    if (selected || hovered) {
        dl->AddRectFilled(p, ImVec2(p.x + w, p.y + h), ImGui::GetColorU32(selected ? kAccentSoft : kRaised), 8.0f * g_scale);
    }
    if (selected) {
        const float bar = 3.0f * g_scale;
        dl->AddRectFilled(ImVec2(p.x, p.y + 9 * g_scale), ImVec2(p.x + bar, p.y + h - 9 * g_scale),
                          ImGui::GetColorU32(kAccentHi), bar * 0.5f);
    }

    ImGui::PushStyleColor(ImGuiCol_Text, selected ? kAccentText : (hovered ? kText : kMuted));
    ImGui::SetCursorScreenPos(ImVec2(p.x + 14.0f * g_scale, p.y + (h - ImGui::GetTextLineHeight()) * 0.5f));
    ImGui::TextUnformatted(label);
    ImGui::PopStyleColor();

    ImGui::SetCursorScreenPos(ImVec2(p.x, p.y + h + 3.0f * g_scale));
    return clicked;
}

static void open_sound_settings()
{
#ifdef _WIN32
    ShellExecuteW(nullptr, L"open", L"ms-settings:sound", nullptr, nullptr, SW_SHOWNORMAL);
#else
    platform_mac::open_sound_settings();
#endif
}

/** Label for the "open sound settings" button (Windows names its sound page in the hint). */
static const char* sound_settings_label()
{
#ifdef _WIN32
    return T("打开 Windows 声音设置", "Open sound settings");
#else
    return T("打开系统声音设置", "Open sound settings");
#endif
}

// ---------------------------------------------------------------- shared cloud/direct cards
template <typename Snap>
static void draw_link_stats(const Snap& snap)
{
    char rtt[64];
    if (snap.rtt_ms >= 0) {
        snprintf(rtt, sizeof(rtt), "%d ms", snap.rtt_ms);
    } else {
        snprintf(rtt, sizeof(rtt), "%s", T("测量中", "measuring"));
    }
    char rx[80];
    char tx[80];
    snprintf(rx, sizeof(rx), "%.1f kB (%llu)", snap.rx_bytes / 1024.0, (unsigned long long)snap.rx_media_frames);
    snprintf(tx, sizeof(tx), "%.1f kB (%llu)", snap.tx_bytes / 1024.0, (unsigned long long)snap.tx_media_frames);
    ImGui::Text(T("延迟（RTT）：%s    心跳间隔：%u ms    会话：%llu", "RTT: %s    Heartbeat: %u ms    Session: %llu"),
                rtt, snap.heartbeat_ms, (unsigned long long)snap.session_id);
    ImGui::Text(T("接收：%s    发送：%s", "Received: %s    Sent: %s"), rx, tx);
    ImGui::Text(T("发布丢帧（队列满丢最旧）：%llu    忽略的非 Opus 帧：%llu",
                  "Publish drops (queue full, drop-oldest): %llu    Ignored non-Opus frames: %llu"),
                (unsigned long long)snap.tx_dropped, (unsigned long long)snap.tx_ignored);
}

static void draw_mixer_status(const relay_mixer::stats_t& mix, relay_mixer* mixer)
{
    if (!mixer) {
        return;
    }
    ImGui::Dummy(ImVec2(0, 4 * g_scale));
    if (!mix.render_open) {
        ImGui::PushStyleColor(ImGuiCol_Text, kDangerText);
        ImGui::TextWrapped("%s%s", T("无法打开播放设备：", "Could not open the playback device: "),
                           mix.error.empty() ? T("未知错误", "unknown error") : mix.error.c_str());
        ImGui::PopStyleColor();
        const char* retry_label = T("重试打开播放设备", "Retry playback device");
        if (ImGui::Button(retry_label, ImVec2(std::max(sc(160), button_width(retry_label)), 0))) {
            mixer->retry_render("");
        }
    } else {
        char sbuf[360];
        snprintf(sbuf, sizeof(sbuf),
                 T("收听中：%d 路  ·  抖动目标 %d ms  ·  缓冲 %d ms  ·  解码 %llu / PLC %llu / 迟到 %llu / 欠载 %llu",
                   "Listening: %d stream(s)  ·  jitter target %d ms  ·  buffered %d ms  ·  decoded %llu / PLC %llu / late %llu / underruns %llu"),
                 mix.active_streams, mix.target_jitter_ms, mix.buffered_ms,
                 (unsigned long long)mix.decoded, (unsigned long long)mix.plc_frames,
                 (unsigned long long)mix.late_drops, (unsigned long long)mix.underruns);
        muted(sbuf);
    }
}

// The publish card shared by the Cloud and Direct pages: Opus auto-switch, capture hint, status.
static void draw_publish_card(const char* card_id, const char* title, const char* checkbox_label,
                              bool* publish_flag, std::string* note, bool connected, bool publishing,
                              bool publish_in_flight, uint32_t own_stream_id,
                              const std::string& last_publish_error, const char* on_offline_text,
                              const char* waiting_text, const char* idle_text, const char* hint_text,
                              void (*apply_cb)())
{
    card_begin(card_id);
    card_title(title);
    if (checkbox(checkbox_label, publish_flag)) {
        save_config();
        if (*publish_flag) {
            // The relay / Direct LAN only carry Opus. Switch capture to Opus (PCM v2) while it is still PCM.
            if (g_set.codec != 1 || g_set.proto_version != 2) {
                g_set.proto_version = 2;
                g_set.codec = 1;
                if (g_net) {
                    g_net->set_protocol_version(2); // applies live on the next phone connection
                }
                save_config();
                *note = T("已自动把采集编码切换为 Opus（PCM v2，固定 10 ms / 约 160 kbps 立体声）：停止并重新启动采集后生效。",
                          "Switched the capture codec to Opus (PCM v2, fixed 10 ms / ~160 kbps stereo): takes effect after stopping and restarting capture.");
            } else {
                note->clear();
            }
        } else {
            note->clear();
        }
        if (apply_cb) {
            apply_cb();
        }
    }
    {
        char kind_line[220];
        snprintf(kind_line, sizeof(kind_line),
                 T("发布来源：发送页的现有采集（source_kind = \"%s\"，采集来源：%s）。",
                   "Publish source: the existing Send page capture (source_kind = \"%s\", capture: %s)."),
                 cloud_source_kind().c_str(),
                 g_set.source_kind == 1 ? T("电脑输入 · 麦克风", AD_PC_LABEL " input · microphone")
                                        : T("电脑输出 · 系统声音", AD_PC_LABEL " output · system"));
        muted(kind_line);
    }
    muted(hint_text);
    if (!note->empty()) {
        ImGui::PushStyleColor(ImGuiCol_Text, kWarn);
        ImGui::TextWrapped("%s", note->c_str());
        ImGui::PopStyleColor();
    }
    if (*publish_flag) {
        const bool capture_opus = is_running() && g_active.valid && g_active.codec == 1;
        if (!connected) {
            muted(on_offline_text);
        } else if (publishing) {
            char b[128];
            snprintf(b, sizeof(b), T("正在发布：流 #%u", "Publishing as stream #%u"), own_stream_id);
            muted(b);
        } else if (publish_in_flight) {
            muted(waiting_text);
        } else if (!last_publish_error.empty()) {
            ImGui::PushStyleColor(ImGuiCol_Text, kWarn);
            ImGui::TextWrapped("%s%s", T("发布被拒绝：", "Publish rejected: "), last_publish_error.c_str());
            ImGui::PopStyleColor();
        } else {
            muted(idle_text);
        }
        if (!capture_opus) {
            ImGui::PushStyleColor(ImGuiCol_Text, kWarn);
            ImGui::TextWrapped("%s", T("采集当前没有以 Opus 运行：请到「发送」页确认编码为 Opus，并停止后重新启动采集。",
                                       "Capture is not running with Opus right now: make sure the Send page codec is Opus, then stop and start capture again."));
            ImGui::PopStyleColor();
        }
    }
    card_end();
}

// ---------------------------------------------------------------- pages
static void page_status()
{
    page_header(T("状态", "Status"), T("电脑端把声音送给手机，手机只负责解码和放出来。",
                                       AD_PC_LABEL " sends audio; the phone only decodes and plays it."));

    const bool running = is_running();
    const std::string cap_err = capture_error();
    const bool capture_dead = running && !cap_err.empty();
    const int peers = g_net ? g_net->get_peer_count() : 0;

    card_begin("##status");
    {
        const ImVec2 origin = ImGui::GetCursorScreenPos();
        const float avail = ImGui::GetContentRegionAvail().x;
        const float btn_w = 132.0f * g_scale;
        const float btn_h = 44.0f * g_scale;

        ImGui::BeginGroup();
        // Every line of this column wraps clear of the Start/Stop button.
        ImGui::PushTextWrapPos(ImGui::GetCursorPosX() + avail - btn_w - sc(18));
        ImGui::PushFont(g_font_h1);
        // Amber dot when the socket is up but capture stopped: "running" would be a lie, "stopped"
        // would hide that the port is still bound.
        ImGui::PushStyleColor(ImGuiCol_Text, capture_dead ? kWarn : (running ? kGreen : kBorderHi));
        ImGui::TextUnformatted("\u25CF");
        ImGui::PopStyleColor();
        ImGui::PopFont();
        ImGui::SameLine(0, 10 * g_scale);
        ImGui::PushFont(g_font_h1);
        ImGui::TextUnformatted(capture_dead ? T("采集已中断", "Capture stopped")
                                            : (running ? T("运行中", "Running") : T("未运行", "Stopped")));
        ImGui::PopFont();

        ImGui::PushStyleColor(ImGuiCol_Text, kMuted);
        // TextUnformatted, not TextWrapped: TextWrapped pushes its own wrap position (0 = window
        // edge) and cancels the narrower one pushed above, which is what keeps the button clear.
        char line[512];
        if (capture_dead) {
            ImGui::TextUnformatted(cap_err.c_str());
        } else if (running) {
            snprintf(line, sizeof(line), T("监听 %s:%d", "Listening on %s:%d"),
                     dial_address().c_str(), display_port());
            ImGui::TextUnformatted(line);
        } else {
            ImGui::TextUnformatted(T("选好音源和监听地址后点启动",
                                     "Pick a source and a bind address, then start"));
        }
        ImGui::PopStyleColor();

        ImGui::PushStyleColor(ImGuiCol_Text, kMuted);
        snprintf(line, sizeof(line), T("音源  %s", "Source  %s"), display_source_label().c_str());
        ImGui::TextUnformatted(line);
        ImGui::PopStyleColor();
        ImGui::PopTextWrapPos();
        ImGui::EndGroup();
        const float text_bottom = ImGui::GetCursorScreenPos().y;

        // Pin the button to the card's right edge using screen coordinates (SameLine(avail - w)
        // is window-local and sat 20*g left of the edge), then reserve the whole row so the card
        // grows to the taller of text and button.
        ImGui::SetCursorScreenPos(ImVec2(origin.x + avail - btn_w, origin.y + 6.0f * g_scale));
        if (capture_dead) {
            // Capture died under a live socket; a plain Stop would leave nothing playing, so offer
            // the one action that actually helps.
            if (primary_button(T("重新启动", "Restart"), ImVec2(btn_w, btn_h))) {
                server_stop();
                server_start();
            }
        } else if (running) {
            if (danger_button(T("停止", "Stop"), ImVec2(btn_w, btn_h))) {
                server_stop();
            }
        } else {
            if (primary_button(T("启动", "Start"), ImVec2(btn_w, btn_h))) {
                server_start();
            }
        }
        const float button_bottom = ImGui::GetCursorScreenPos().y;
        const float row_h =
            std::max(text_bottom, button_bottom) - origin.y - ImGui::GetStyle().ItemSpacing.y;
        ImGui::SetCursorScreenPos(origin);
        ImGui::Dummy(ImVec2(avail, std::max(0.0f, row_h)));
    }
    card_end();

    // three stats
    audio_manager::AudioFormat fmt_pb;
    bool have_fmt = false;
    int ch = 0, sr = 0;
    if (g_audio) {
        auto bin = g_audio->get_format_binary();
        if (!bin.empty() && fmt_pb.ParseFromString(bin)) {
            ch = fmt_pb.channels();
            sr = fmt_pb.sample_rate();
            have_fmt = ch > 0 || sr > 0;
        }
    }

    card_begin("##stats");
    if (ImGui::BeginTable("##statrow", 3, ImGuiTableFlags_SizingStretchSame | ImGuiTableFlags_NoPadOuterX)) {
        ImGui::TableNextRow();
        ImGui::TableNextColumn();
        stat_block(T("已连接设备", "Connected"), std::to_string(peers), "");
        ImGui::TableNextColumn();
        stat_block(T("采样率", "Sample rate"), have_fmt && sr ? std::to_string(sr) : "--", have_fmt && sr ? "Hz" : "");
        ImGui::TableNextColumn();
        if (have_fmt && ch) {
            stat_block(T("声道", "Channels"), ch == 1 ? T("单声道", "Mono") : T("立体声", "Stereo"), "");
        } else {
            stat_block(T("声道", "Channels"), "--", "");
        }
        ImGui::EndTable();
    }
    card_end();

    card_begin("##addr");
    card_title(T("手机端填这个地址", "Type this address on the phone"));
    const std::string addr = dial_address();
    ImGui::PushFont(g_font_h1);
    ImGui::Text("%s:%d", addr.empty() ? T("电脑的局域网 IP", AD_PC_LABEL " LAN IP") : addr.c_str(), display_port());
    ImGui::PopFont();
    ImGui::SameLine(0, sc(14));
    if (ImGui::Button(T("复制", "Copy"), sz(72, 32))) {
        std::string s = addr + ":" + std::to_string(display_port());
        ImGui::SetClipboardText(s.c_str());
    }
    // The hint sits after the Copy button and is allowed to wrap under it: at the 900 px window
    // minimum "Change the adapter on the Link page" ran past the card's right edge.
    ImGui::SameLine(0, sc(14));
    ImGui::PushTextWrapPos(ImGui::GetCursorPosX() + ImGui::GetContentRegionAvail().x);
    ImGui::PushStyleColor(ImGuiCol_Text, kMuted);
    ImGui::TextUnformatted(T("换网卡在「链路」页里选", "Change the adapter on the Link page"));
    ImGui::PopStyleColor();
    ImGui::PopTextWrapPos();
    card_end();

    if (!g_last_error.empty()) {
        card_begin_tint("##err", kDangerBg, kDangerBorder);
        ImGui::PushStyleColor(ImGuiCol_Text, kDangerText);
        ImGui::TextWrapped(T("启动失败：%s", "Start failed: %s"), g_last_error.c_str());
        ImGui::PopStyleColor();
        muted(T("端口被占用时换一个端口，或先关掉正在运行的服务端。",
                "If the port is taken, pick another one or stop the other server first."));
        card_end();
    }

    card_begin("##howto");
    card_title(T("手机端怎么用", "How the phone uses it"));
    ImGui::PushStyleColor(ImGuiCol_Text, kMuted);
    ImGui::TextWrapped("%s", T("外放：像普通音乐播放器一样，声音从手机扬声器或耳机出来。\n"
                         "注入：把电脑声音变成手机的麦克风，微信/QQ/游戏里对方听到的就是电脑声音。\n"
                         "两种模式共用同一份数据，不会多解码一次。",
                         "Playback: the phone acts as a player, sound comes out of its speaker or headset.\n"
                         "Injection: the " AD_PC_LABEL " audio becomes the phone microphone, so WeChat / QQ / games hear the " AD_PC_LABEL ".\n"
                         "Both modes use the same decoded stream."));
    ImGui::PopStyleColor();
    card_end();
}

/**
 * Send (PC → phone): what to capture and which link carries it.
 *
 * Named from the PC's point of view — the PC "sends out", the phone "receives". The page where
 * the phone sends to the PC is Receive.
 */
static void page_send()
{
    page_header(T("发送", "Send"), T("电脑的声音送到手机：采集什么、走哪条链路。",
                                      AD_PC_LABEL " sound to the phone: what to capture and how it travels."));

    card_begin("##source");
    card_title(T("采集来源", "Capture source"));
    // Two chips sharing the row. A fixed 210 each was wider than the card at the 900 px window
    // minimum, so the second chip ran under the right border and the page grew a scrollbar.
    {
        const float seg_w = (ImGui::GetContentRegionAvail().x - sc(8)) * 0.5f;
        if (segment_button(T("电脑输出 · 系统声音", AD_PC_LABEL " output \u00b7 system"), g_set.source_kind == 0,
                           ImVec2(seg_w, sc(40)))) {
            set_source_kind(0);
        }
        ImGui::SameLine(0, sc(8));
        if (segment_button(T("电脑输入 · 麦克风", AD_PC_LABEL " input \u00b7 microphone"), g_set.source_kind == 1,
                           ImVec2(seg_w, sc(40)))) {
            set_source_kind(1);
        }
    }
    ImGui::Dummy(ImVec2(0, 10 * g_scale));
    // Widths are measured, not guessed: -sc(124) was a leftover from when the button next to the
    // combo was wider, and it left the combo short of the card edge on every width.
    const float refresh_w = std::max(sc(100), ImGui::CalcTextSize(T("刷新", "Refresh")).x + sc(28));
    ImGui::SetNextItemWidth(-(refresh_w + ImGui::GetStyle().ItemSpacing.x));
    if (ImGui::BeginCombo("##endpoint", endpoint_display().c_str())) {
        for (auto& [id, name] : g_endpoints) {
            bool selected = id == g_set.endpoint_id;
            if (ImGui::Selectable(endpoint_label(id, name).c_str(), selected)) {
                g_set.endpoint_id = id;
            }
            if (selected) {
                ImGui::SetItemDefaultFocus();
            }
        }
        ImGui::EndCombo();
    }
    ImGui::SameLine();
    if (ImGui::Button(T("刷新", "Refresh"), ImVec2(refresh_w, 0))) {
        load_endpoints();
    }
    muted(g_set.source_kind == 1 ? T("把电脑的麦克风/声卡输入送给手机（相当于远程麦克风）。",
                                     "Sends the " AD_PC_LABEL " microphone / line-in to the phone (a remote mic).")
                                 : T("把电脑正在播放的声音送给手机，手机听不到的也能送。",
                                     "Sends what the " AD_PC_LABEL " is playing, even if you cannot hear it."));
    if (endpoint_stale()) {
        ImGui::PushStyleColor(ImGuiCol_Text, kDangerText);
        ImGui::TextWrapped("%s", T("已保存的设备当前不可用：启动会失败，请重新选择或点「刷新」。",
                             "The saved device is unavailable: starting will fail. Pick another device or press Refresh."));
        ImGui::PopStyleColor();
    }
    if (!g_source_error.empty()) {
        ImGui::PushStyleColor(ImGuiCol_Text, kDangerText);
        ImGui::TextWrapped(T("设备列表读取失败：%s", "Could not read the device list: %s"),
                           g_source_error.c_str());
        ImGui::PopStyleColor();
    }
    card_end();

    card_begin("##format");
    card_title(T("音频格式", "Audio format"));
    muted(T("发送格式为 48000 Hz / 立体声；电脑按设备原生混音格式采集后转换为所选位深发送。"
            "默认 16-bit 时手机端零转换直写；8-bit 省带宽但底噪明显；24/32-bit/float 用于调试/兼容，"
            "手机会转回 16-bit 播放，帧长自动缩短以避免 UDP 分片。",
            "The send format is 48000 Hz / stereo; the " AD_PC_LABEL " captures the device's native mix format "
            "and converts it to the selected bit depth. At the default 16-bit the phone writes it "
            "with zero conversion; 8-bit saves bandwidth but is audibly noisy; 24/32-bit/float are "
            "debug/compat options (the phone converts back to 16-bit and the frame length shrinks "
            "so one frame still fits a datagram)."));
    ImGui::Dummy(ImVec2(0, 6 * g_scale));

    const char* proto_items[] = {
        T("PCM v2（默认：帧头 + 抖动缓冲 + 丢包隐藏）", "PCM v2 (default: framed + jitter buffer + PLC)"),
        T("PCM v1（旧版兼容：裸 PCM，无帧头）", "PCM v1 (legacy: raw PCM, no header)"),
    };
    int proto_idx = g_set.proto_version == 1 ? 1 : 0;
    muted(T("协议版本", "Protocol"));
    ImGui::SetNextItemWidth(combo_width(proto_items, 2, 420));
    if (ImGui::Combo("##proto", &proto_idx, proto_items, 2)) {
        g_set.proto_version = proto_idx == 1 ? 1 : 2;
        // Protocol only affects the handshake, so it applies live on the next connection.
        if (g_net) {
            g_net->set_protocol_version(g_set.proto_version);
        }
        save_config();
    }
    muted(T("新版手机配新版电脑默认用 PCM v2；任一端是旧版（0.1.1）时会自动退回 PCM v1。"
            "这里可手动强制 v1 排查兼容问题；不用重启服务，下次连接生效。",
            "New phones use PCM v2 with a new " AD_PC_LABEL "; either side being old (0.1.1) falls back to "
            "PCM v1 automatically. Force v1 here for troubleshooting; no server restart needed, "
            "applies on the next connection."));

    const bool force_v1 = g_set.proto_version == 1;
    const bool opus_active = !force_v1 && g_set.codec == 1;

    ImGui::Dummy(ImVec2(0, 4 * g_scale));
    const char* enc_items[] = {
        T("16-bit（默认，推荐，手机零转换）", "16-bit (default, recommended, zero conversion on phone)"),
        T("8-bit（省流/语音，底噪明显，带宽约减半）", "8-bit (low bandwidth / voice, clearly hissy, ~half bandwidth)"),
        T("24-bit（调试/兼容，手机转回 16-bit）", "24-bit (debug/compat, phone converts back to 16-bit)"),
        T("32-bit（调试/兼容，手机转回 16-bit）", "32-bit (debug/compat, phone converts back to 16-bit)"),
        T("32-bit float（调试/兼容，手机转回 16-bit）", "32-bit float (debug/compat, phone converts back to 16-bit)"),
    };
    const int enc_values[] = { 4, 3, 5, 6, 2 };
    int enc_idx = 0;
    for (int i = 0; i < 5; i++) {
        if (enc_values[i] == g_set.encoding) {
            enc_idx = i;
        }
    }
    muted(T("编码位深（PCM）", "Bit depth (PCM)"));
    ImGui::BeginDisabled(opus_active);
    ImGui::SetNextItemWidth(combo_width(enc_items, 5, 420));
    if (ImGui::Combo("##encoding", &enc_idx, enc_items, 5)) {
        g_set.encoding = enc_values[enc_idx];
        save_config();
    }
    ImGui::EndDisabled();

    const char* frame_items[] = {
        T("7.5 ms（默认）", "7.5 ms (default)"),
        T("5 ms（更低延迟，包更多）", "5 ms (lower latency, more packets)"),
    };
    const int frame_values[] = { 75, 50 };
    int frame_idx = g_set.frame_ms_x10 == 50 ? 1 : 0;
    muted(T("帧长（PCM）", "Frame length (PCM)"));
    ImGui::BeginDisabled(opus_active);
    ImGui::SetNextItemWidth(combo_width(frame_items, 2, 320));
    if (ImGui::Combo("##frame_ms", &frame_idx, frame_items, 2)) {
        g_set.frame_ms_x10 = frame_values[frame_idx];
        save_config();
    }
    ImGui::EndDisabled();

    const char* codec_items[] = {
        T("PCM（默认，无损零编解码）", "PCM (default, lossless, no codec)"),
        T("Opus（可选，省流 / 弱网更稳）", "Opus (optional, lower bandwidth / weaker networks)"),
    };
    // Opus needs the phone's JNI codec, which is bundled in 0.2.0 APKs; old phones still fall back.
    int codec_idx = (force_v1 || g_set.codec != 1) ? 0 : 1;
    muted(T("传输编码（Opus 仅 PCM v2）", "Transport codec (Opus is PCM v2 only)"));
    ImGui::BeginDisabled(force_v1);
    ImGui::SetNextItemWidth(combo_width(codec_items, 2, 320));
    if (ImGui::Combo("##codec", &codec_idx, codec_items, 2)) {
        g_set.codec = codec_idx;
        save_config();
    }
    ImGui::EndDisabled();

    const bool running_now = is_running();
    muted(T("位深、帧长、编码由电脑端选择、手机跟随；修改后需「停止」再「启动」服务才生效（协议版本除外）。",
            "Bit depth, frame length and codec are chosen on the " AD_PC_LABEL " and followed by the phone; "
            "stop and start the server after changing them (protocol version applies on reconnect)."));

    auto bits_text = [](const audio_manager::wire_pcm_format_t& w) {
        return w.is_float ? std::string("32-bit float") : fmt::format("{}-bit", w.bits);
    };
    ImGui::PushStyleColor(ImGuiCol_Text, kMuted);
    if (running_now && g_active.valid) {
        // Show what the running capture was actually started with — not the pending combo values,
        // which only take effect after Stop + Start.
        const auto wire_act = audio_manager::wire_pcm_format((audio_manager::encoding_t)g_active.encoding);
        const int frame_act = g_active.codec == 1
                                  ? 100
                                  : pcm_v2::fit_frame_ms_x10(wire_act.bits, wire_act.is_float, 2,
                                                             g_active.frame_ms_x10, 48000);
        const int samples_act = 48000 * frame_act / 10000;
        const int bytes_act = samples_act * 2 * (wire_act.is_float ? 4 : wire_act.bits / 8);
        if (g_active.codec == 1) {
            ImGui::TextWrapped("%s", T("运行中：Opus（固定 10 ms 帧 / 约 160 kbps 立体声；新版手机已内置解码/编码，"
                                 "旧版手机不支持时自动回退 PCM v2。位深对 Opus 不适用，始终 16-bit PCM 输入）。",
                                 "Running: Opus (fixed 10 ms frames / ~160 kbps stereo; current phones bundle "
                                 "the decoder/encoder, older phones fall back to PCM v2. Bit depth does not "
                                 "apply, always 16-bit PCM input)."));
        } else {
            ImGui::TextWrapped(T("运行中：PCM %s / 实际帧长 %.1f ms（%d 采样）/ %d B 载荷，约 %.0f 包/秒。",
                                 "Running: PCM %s / effective frame %.1f ms (%d samples) / %d B payload, ~%.0f packets/s."),
                               bits_text(wire_act).c_str(), frame_act / 10.0, samples_act, bytes_act,
                               10000.0 / frame_act);
        }
        if (g_active.encoding != g_set.encoding || g_active.frame_ms_x10 != g_set.frame_ms_x10 ||
            g_active.codec != g_set.codec) {
            ImGui::PopStyleColor();
            ImGui::PushStyleColor(ImGuiCol_Text, kWarn);
            ImGui::TextWrapped("%s", T("上面的位深/帧长/编码选择与正在运行的格式不同：需「停止」→「启动」后生效，当前仍按上面显示的运行格式发送。",
                                 "The selected bit depth / frame length / codec differs from the running "
                                 "format: it applies only after Stop then Start; the current stream keeps "
                                 "running as shown above."));
        }
    } else if (force_v1) {
        const auto wire_sel = audio_manager::wire_pcm_format((audio_manager::encoding_t)g_set.encoding);
        const int eff_frame_x10 = pcm_v2::fit_frame_ms_x10(wire_sel.bits, wire_sel.is_float, 2,
                                                           g_set.frame_ms_x10, 48000);
        const int eff_samples = 48000 * eff_frame_x10 / 10000;
        const int eff_bytes = eff_samples * 2 * (wire_sel.is_float ? 4 : wire_sel.bits / 8);
        ImGui::TextWrapped(T("启动后 PCM v1：裸 PCM 分片（无帧头/抖动缓冲/PLC）；%s / %.1f ms 块 / %d B。",
                             "After start, PCM v1: raw PCM datagrams (no header/jitter buffer/PLC); %s / %.1f ms chunks / %d B."),
                           bits_text(wire_sel).c_str(), eff_frame_x10 / 10.0, eff_bytes);
    } else if (opus_active) {
        ImGui::TextWrapped("%s", T("启动后 Opus：固定 10 ms 帧 / 约 160 kbps（立体声），新版手机已内置 Opus 解码/编码；"
                             "旧版手机不支持时 PC 自动回退 PCM v2。位深对 Opus 不适用（始终 16-bit PCM 输入）。",
                             "After start, Opus: fixed 10 ms frames / ~160 kbps stereo; current phones bundle "
                             "Opus decode/encode and older phones make the " AD_PC_LABEL " fall back to PCM v2. Bit depth "
                             "does not apply to Opus (always 16-bit PCM input)."));
    } else {
        const auto wire_sel = audio_manager::wire_pcm_format((audio_manager::encoding_t)g_set.encoding);
        const int eff_frame_x10 = pcm_v2::fit_frame_ms_x10(wire_sel.bits, wire_sel.is_float, 2,
                                                           g_set.frame_ms_x10, 48000);
        const int eff_samples = 48000 * eff_frame_x10 / 10000;
        const int eff_bytes = eff_samples * 2 * (wire_sel.is_float ? 4 : wire_sel.bits / 8);
        ImGui::TextWrapped(T("启动后 PCM v2：%s / 实际帧长 %.1f ms（%d 采样）/ %d B 载荷，约 %.0f 包/秒。",
                             "After start, PCM v2: %s / effective frame %.1f ms (%d samples) / %d B payload, ~%.0f packets/s."),
                           bits_text(wire_sel).c_str(), eff_frame_x10 / 10.0, eff_samples, eff_bytes,
                           10000.0 / eff_frame_x10);
    }
    ImGui::PopStyleColor();

    // Show what the capture thread actually negotiated: native device format -> fixed send format.
    if (g_audio) {
        const std::string notice = g_audio->get_format_notice();
        if (!notice.empty()) {
            ImGui::Dummy(ImVec2(0, 4 * g_scale));
            ImGui::PushStyleColor(ImGuiCol_Text, kWarn);
            ImGui::TextWrapped("%s", notice.c_str());
            ImGui::PopStyleColor();
        }
    }
    if (g_net) {
        const std::string codec_notice = g_net->get_codec_notice();
        if (!codec_notice.empty()) {
            ImGui::PushStyleColor(ImGuiCol_Text, kWarn);
            ImGui::TextWrapped("%s", codec_notice.c_str());
            ImGui::PopStyleColor();
        }
    }
    card_end();

    // Per-app capture is not implemented in this build. Saying "M2 adds a picker" implied it was one
    // release away; the honest text is what the user can do today, which is a platform-level route.
    // The hint reserves room for the button instead of being overlapped by it.
#ifdef __APPLE__
    if (hint_and_button(T("只采集单个应用：当前会采集系统正在播放的全部声音，暂不支持只选单个应用。",
                          "Single-app capture: this build captures everything the Mac plays; picking a "
                          "single app is not supported yet."),
                        sound_settings_label(),
                        ImVec2(std::max(sc(210), button_width(sound_settings_label())), sc(34)))) {
        open_sound_settings();
    }
#else
    if (hint_and_button(T("只采集单个应用：目前需要先用虚拟声卡把该应用单独路由出去，再在这里选它。",
                          "Single-app capture: route that app to a virtual cable first, then pick the "
                          "cable here."),
                        sound_settings_label(),
                        ImVec2(std::max(sc(210), button_width(sound_settings_label())), sc(34)))) {
        open_sound_settings();
    }
#endif

    if (is_running()) {
        ImGui::Dummy(ImVec2(0, 4));
        muted(T("修改需要停止后重新启动才生效。", "Changes apply after you stop and start again."));
    }
}

static void page_link()
{
    page_header(T("链路", "Link"), T("监听地址和端口，三个方向共用同一条链路。",
                                     "Bind address and port; all directions share this one link."));

    card_begin("##bind");
    card_title(T("监听地址", "Bind address"));
    // The combo takes the row minus the port label and field, so at the 900 px window minimum the
    // port input stays inside the card instead of hanging over its right border.
    const float port_w = sc(120);
    const float port_label_w = ImGui::CalcTextSize(T("端口", "Port")).x + sc(8);
    ImGui::SetNextItemWidth(std::max(sc(180), ImGui::GetContentRegionAvail().x - port_w - port_label_w - sc(18)));
    std::string host_label = g_set.host;
    if (host_label.empty()) {
        host_label = T("选择网卡", "Choose an adapter");
    }
    if (ImGui::BeginCombo("##host", host_label.c_str())) {
        for (auto& a : g_addresses) {
            if (ImGui::Selectable(a.c_str(), a == g_set.host)) {
                g_set.host = a;
            }
        }
        if (ImGui::Selectable(T("127.0.0.1（仅本机/USB 反向）", "127.0.0.1 (local / adb reverse)"),
                              g_set.host == "127.0.0.1")) {
            g_set.host = "127.0.0.1";
        }
        if (ImGui::Selectable(T("0.0.0.0（所有网卡）", "0.0.0.0 (all adapters)"), g_set.host == "0.0.0.0")) {
            g_set.host = "0.0.0.0";
        }
        ImGui::EndCombo();
    }
    ImGui::SameLine(0, sc(18));
    ImGui::AlignTextToFramePadding();
    muted(T("端口", "Port"));
    ImGui::SameLine(0, sc(8));
    ImGui::SetNextItemWidth(port_w);
    if (ImGui::InputInt("##port", &g_set.port, 0, 0)) {
        // Uplink listens on port + 2, so 65534/65535 would wrap to 0/1 and fail to bind.
        g_set.port = std::clamp(g_set.port, 1, 65533);
    }
    ImGui::Dummy(ImVec2(0, 4));
#ifdef __APPLE__
    muted(T("手机端填电脑的局域网 IP + 这个端口。第一次运行 macOS 会询问是否允许 AudioDrop 接受传入连接，选“允许”。",
            "On the phone, enter the Mac's LAN IP plus this port. The first run asks macOS whether "
            "AudioDrop may accept incoming connections \u2014 allow it."));
#else
    muted(T("手机端填电脑的局域网 IP + 这个端口。第一次运行会弹 Windows 防火墙，选“允许”。",
            "On the phone, enter the PC LAN IP plus this port. The first run asks for Windows "
            "Firewall access \u2014 allow it."));
#endif

    ImGui::Dummy(ImVec2(0, 10 * g_scale));
    // The address gets the big display on the Status page; here one "type this" line suffices so the two cards don't look identical.
    const std::string addr = dial_address();
    ImGui::AlignTextToFramePadding();
    muted(T("手机端填：", "On the phone:"));
    ImGui::SameLine(0, sc(8));
    ImGui::Text("%s:%d", addr.empty() ? T("电脑的局域网 IP", AD_PC_LABEL " LAN IP") : addr.c_str(), display_port());
    ImGui::SameLine(0, sc(12));
    // A normal Button, not SmallButton: SmallButton drops FramePadding.y to 0, which made this the
    // only ~20 px control on a page otherwise built from 32 px ones, and it did not line up with
    // the address text next to it.
    if (ImGui::Button(T("复制##addr", "Copy##addr"), ImVec2(button_width(T("复制", "Copy")), sc(32)))) {
        std::string s = addr + ":" + std::to_string(display_port());
        ImGui::SetClipboardText(s.c_str());
    }
    if (is_running()) {
        ImGui::Dummy(ImVec2(0, 4));
        ImGui::PushStyleColor(ImGuiCol_Text, kWarn);
        ImGui::TextWrapped(T("服务正在运行，当前实际监听 %s:%d；在这里修改地址/端口后需「停止」再「启动」才生效，手机端请继续用上面显示的当前地址。",
                             "The server is running and listening on %s:%d. Address/port changes here "
                             "apply only after Stop then Start; keep using the current address above on the phone."),
                           dial_address().c_str(), display_port());
        ImGui::PopStyleColor();
    }
    card_end();

    card_begin("##lanes");
    card_title(T("三种连接方式", "Three ways to connect"));
    // bullet_wrapped, not BulletText: BulletText measures the label without wrapping, so the long
    // adb reverse bullet was cut off at the card border instead of flowing onto a second line.
    bullet_wrapped(T("Wi-Fi：同一个路由器，最方便，延迟 50–150 ms。",
                     "Wi-Fi: same router, easiest, 50\u2013150 ms latency."));
    bullet_wrapped(T("USB 网络共享：手机开“USB 共享网络”，电脑多一个网卡，最稳。",
                     "USB tethering: enable it on the phone, the " AD_PC_LABEL " gets another adapter, most stable."));
    {
        char adb[768];
        const int p0 = display_port();
        snprintf(adb, sizeof(adb),
                 T("adb reverse：USB 调试转发，电脑→手机播放与手机→电脑发送都走 TCP。"
                   "三端口都转发即可双向：adb reverse tcp:%d tcp:%d、"
                   "adb reverse tcp:%d tcp:%d、adb reverse tcp:%d tcp:%d。"
                   "旧版电脑不支持 %d 下行时只能手机→电脑。",
                   "adb reverse: USB debugging forwards TCP, and now carries both directions "
                   "(" AD_PC_LABEL " \u2192 phone playback and phone \u2192 " AD_PC_LABEL " send). "
                   "Forward all three ports: adb reverse tcp:%d tcp:%d, adb reverse tcp:%d tcp:%d, "
                   "adb reverse tcp:%d tcp:%d. An older " AD_PC_LABEL " without %d supports only "
                   "phone \u2192 " AD_PC_LABEL "."),
                 p0, p0, p0 + 1, p0 + 1, p0 + 2, p0 + 2, p0 + 1);
        bullet_wrapped(adb);
    }
    ImGui::Dummy(ImVec2(0, 4));
    muted(T("播放走系统混音器，延迟最大；注入还要再多 30–60 ms。想快就开手机设置的「低延迟模式」，"
            "「抖动缓冲」保持默认 15 ms。不支持蓝牙传输。",
            "Playback goes through the system mixer, which is the biggest delay; injection adds "
            "another 30\u201360 ms. For the best latency turn on low-latency mode on the phone and "
            "keep the jitter buffer at its default 15 ms. Bluetooth is not a supported transport."));
    card_end();
}

// ---------------------------------------------------------------- send page (phone -> PC)
/**
 * Whether a uplink lane's target device is the same one the PC captures from.
 *
 * Because capture is a loopback of a render endpoint, choosing that same endpoint here would feed
 * the phone's own audio back into the downstream stream — an audible echo on the phone.
 */
static bool uplink_echo_risk(const std::string& device)
{
#ifdef __APPLE__
    // System audio capture (ScreenCaptureKit, excludesCurrentProcessAudio) leaves this process's
    // own output out of the capture, so the uplink lanes playing on any output device can never be
    // re-captured: there is no loopback echo risk on macOS.
    (void)device;
    return false;
#endif
    const int source_kind = g_active.valid ? g_active.source_kind : g_set.source_kind;
    if (!g_audio || source_kind != 0) {
        return false;   // capture is a recording endpoint, so it cannot overlap a render one
    }
    std::string capture_id = g_active.valid ? g_active.endpoint_id : g_set.endpoint_id;
    if (capture_id.empty() || capture_id == "default") {
        capture_id = g_audio->get_default_endpoint();
    }
    std::string uplink_id = device;
    if (uplink_id.empty() || uplink_id == "default") {
        uplink_id = g_audio->get_default_endpoint();
    }
    return !capture_id.empty() && capture_id == uplink_id;
}

/**
 * Picks a render endpoint that is not the capture endpoint, for when the user left Send device on
 * "default" and that default is the very device we are recording.
 */
static std::string uplink_alternative_device()
{
    if (!g_audio) {
        return {};
    }
    const std::string selected_id = (g_active.valid ? g_active.endpoint_id : g_set.endpoint_id);
    std::string capture_id = selected_id.empty() || selected_id == "default"
                                 ? g_audio->get_default_endpoint()
                                 : selected_id;
    for (auto& [id, name] : g_audio->get_endpoint_list()) {
        if (id != capture_id) {
            return id;
        }
    }
    return {};
}

static std::string uplink_device_display(const std::string& device)
{
    if (device.empty() || device == "default") {
        return T("\u2605 系统默认播放设备", "\u2605 System default output");
    }
    for (auto& [id, name] : g_uplink_endpoints) {
        if (id == device) {
            return name.empty() ? id : name;
        }
    }
    return device;
}

/**
 * One device dropdown, used by both lanes. Each lane picks its own device; there is no
 * "same as the other lane" entry any more — two independent rows is the whole point.
 */
static bool uplink_device_combo(const char* id, std::string* device)
{
    bool changed = false;
    // Fill the row: the old -sc(124) reserved space for a button this row does not have, leaving a
    // 137-unit hole on the right of every device dropdown.
    ImGui::SetNextItemWidth(-FLT_MIN);
    if (ImGui::BeginCombo(id, uplink_device_display(*device).c_str())) {
        if (ImGui::Selectable(T("\u2605 系统默认播放设备", "\u2605 System default output"),
                              *device == "default")) {
            if (*device != "default") {
                *device = "default";
                changed = true;
            }
        }
        for (auto& [ep_id, name] : g_uplink_endpoints) {
            // Device name only. Guessing "direct playback / use as an app microphone" from the
            // friendly name tagged every entry on a machine with VoiceMeeter.
            std::string label = name.empty() ? ep_id : name;
            if (ImGui::Selectable(label.c_str(), ep_id == *device)) {
                if (*device != ep_id) {
                    *device = ep_id;
                    changed = true;
                }
            }
        }
        ImGui::EndCombo();
    }
    return changed;
}

/** Pushes an uplink target change to the running server (next uplink lane picks it up) and persists it. */
static void apply_uplink_device(uint8_t source, const std::string& device)
{
    if (g_net) {
        if (source == 1) {
            g_net->set_uplink_playback_device(device);
        } else {
            g_net->set_uplink_device(device);
        }
    }
    save_config();
}

/**
 * Echo warning. Shared by both lanes so the "use another device" button is not only on the top one.
 *
 * Why: capture is a loopback of some playback device; if phone audio is played back to that same
 * device, the PC's own voice gets captured again — an audible echo.
 */
static void uplink_echo_warning(const char* id_suffix, std::string* device, uint8_t source)
{
    if (!uplink_echo_risk(*device)) {
        return;
    }
    // Both lanes have a "use another device" button with identical labels; without a pushed ID
    // ImGui treats them as one widget and the top button edits the bottom lane.
    ImGui::PushID(id_suffix);
    if (hint_and_button(T("和「发送」页采集的是同一个设备：手机端可能听到自己的回声。",
                          "Same device the Send page captures: the phone may hear its own echo."),
                        T("换成其它设备", "Use another device"),
                        ImVec2(button_width(T("换成其它设备", "Use another device")), sc(30)), kWarn)) {
        auto alt = uplink_alternative_device();
        if (!alt.empty()) {
            *device = alt;
            apply_uplink_device(source, alt);
        }
    }
    ImGui::PopID();
}

/** One lane's target device + volume + gain. Both lanes share this function, so the two rows stay identical by construction. */
static void uplink_lane_controls(
    const char* label,
    float label_w,
    const char* combo_id,
    uint8_t source,
    std::string* device,
    int* volume_pct,
    int* gain_pct,
    const char* vol_id,
    const char* gain_id)
{
    // SameLine(offset) is measured from the window's left edge, not from where the label starts,
    // so the column has to be expressed relative to the label's own x. Using a bare width left the
    // longer English label ("Phone output") sticking out under the device dropdown.
    const float label_x = ImGui::GetCursorPosX();
    ImGui::TextUnformatted(label);
    ImGui::SameLine(label_x + label_w);
    if (uplink_device_combo(combo_id, device)) {
        // Applies to the next uplink lane that starts. Existing lanes keep the renderer they were
        // opened with, so the phone re-opens Send to move an already-running lane.
        apply_uplink_device(source, *device);
    }

    ImGui::Dummy(ImVec2(0, 4 * g_scale));
    ImGui::PushStyleColor(ImGuiCol_Text, kMuted);
    ImGui::TextUnformatted(T("音量", "Volume"));
    ImGui::PopStyleColor();
    ImGui::SameLine(label_x + label_w);
    if (percent_slider(vol_id, volume_pct, 0, 200) && g_net) {
        // Applies to the renderer that is already running; no restart needed.
        g_net->set_uplink_volume(source, *volume_pct / 100.0f);
    }

    ImGui::PushStyleColor(ImGuiCol_Text, kMuted);
    ImGui::TextUnformatted(T("增益", "Gain"));
    ImGui::PopStyleColor();
    ImGui::SameLine(label_x + label_w);
    if (percent_slider(gain_id, gain_pct, 0, 300) && g_net) {
        g_net->set_uplink_gain(source, *gain_pct / 100.0f);
    }
}

/**
 * Receive (phone → PC).
 *
 * Which PC playback device each of the phone's two sources feeds. Mirrors the Send page:
 * Send = PC to phone, Receive = phone to PC.
 */
static void page_receive()
{
    page_header(T("接收", "Receive"), T("手机的声音送到电脑：麦克风和外放各自独立，可以只开一个，也可以同时开。",
                                        "The phone's sound comes to the " AD_PC_LABEL ". Its microphone and its own output "
                                        "are independent: either one, or both at once."));

    // ---- two lanes, each with its own device, volume and gain. Same layout top and bottom.
    card_begin("##uplink_device");
    card_title(T("手机声音播放到", "Phone audio plays on"));

    // One label column wide enough for the longest of the four labels. A fixed 90 units was
    // narrower than "Phone output" in English, so the label ran under the device dropdown.
    float label_w = 0.0f;
    for (const char* s : { T("麦克风", "Microphone"), T("外放", "Phone output"),
                           T("音量", "Volume"), T("增益", "Gain") }) {
        label_w = std::max(label_w, ImGui::CalcTextSize(s).x);
    }
    label_w += sc(20);

    uplink_lane_controls(T("麦克风", "Microphone"), label_w, "##uplink_dev_mic", 0, &g_set.uplink_device,
                         &g_set.uplink_mic_volume, &g_set.uplink_mic_gain,
                         "##uplink_vol_mic", "##uplink_gain_mic");
    uplink_echo_warning("##echo_mic", &g_set.uplink_device, 0);

    ImGui::Dummy(ImVec2(0, 6 * g_scale));
    ImGui::Separator();
    ImGui::Dummy(ImVec2(0, 6 * g_scale));

    uplink_lane_controls(T("外放", "Phone output"), label_w, "##uplink_dev_out", 1,
                         &g_set.uplink_playback_device,
                         &g_set.uplink_out_volume, &g_set.uplink_out_gain,
                         "##uplink_vol_out", "##uplink_gain_out");
    uplink_echo_warning("##echo_out", &g_set.uplink_playback_device, 1);

    ImGui::Dummy(ImVec2(0, 4));
    if (ImGui::Button(T("刷新设备列表", "Refresh devices"), ImVec2(sc(150), 0))) {
        load_uplink_endpoints();
    }
    muted(T("设备选择在手机端下一次开始发送时生效（已开始的发送在手机上重开一次「发送」即可）；音量/增益立即作用于正在发送的声音。",
            "A device change applies the next time the phone starts sending (toggle Send off/on on "
            "the phone to move an already-running lane); volume/gain apply immediately."));
#ifdef __APPLE__
    muted(T("两路各选自己的设备，也可以选同一个。想让它当麦克风用：安装一个虚拟音频设备（如 BlackHole 2ch "
            "或 Loopback），把两路输出到它，再到微信、Discord 里把麦克风选成这个虚拟设备。",
            "Each lane picks its own device, or the same one. To use it as a microphone, install "
            "a virtual audio device (such as BlackHole 2ch or Loopback), play the lanes into it, "
            "then select that device as the microphone in WeChat or Discord."));
#else
    muted(T("两路各选自己的设备，也可以选同一个。想让它当麦克风用：选虚拟声卡（如 VoiceMeeter Input / "
            "CABLE Input），再到微信、Discord 里把麦克风选成对应的 Output 设备。",
            "Each lane picks its own device, or the same one. To use it as a microphone, pick a "
            "virtual cable (VoiceMeeter Input / CABLE Input), then select the matching Output "
            "device as the microphone in WeChat or Discord."));
#endif
    card_end();

    // ---- connected lanes
    card_begin("##uplink_peers");
    card_title(T("正在接收的手机", "Phones sending to us"));
    int uplink_count = g_net ? g_net->get_uplink_count() : 0;
    if (uplink_count == 0) {
        muted(T("没有。在手机主页打开「接收」即可。",
                "None. Turn on Receive on the phone's home screen."));
    } else {
        for (auto& [id, info] : g_net->get_uplink_summary()) {
            char line[256];
            snprintf(line, sizeof(line), "#%d   %s", id, info.c_str());
            bullet_wrapped(line);
        }
    }
    ImGui::Dummy(ImVec2(0, 4));
    muted(T("每路各占 768 kbit/s（单声道）/ 1.5 Mbit/s（立体声）。停止发送不影响发送页的音乐。",
            "Each lane uses 768 kbit/s (mono) or 1.5 Mbit/s (stereo). Stopping it does not affect the "
            "Send page's stream."));
    card_end();

    // ---- transport note: this is where the TCP fallback has to be explained
    card_begin("##uplink_lanes");
    card_title(T("接收怎么走", "How the receive path travels"));
    const int uplink_port = display_port() + 2;
    char line[256];
    snprintf(line, sizeof(line),
             T("Wi-Fi / USB 共享：UDP 端口 %d（主端口 + 2）。",
               "Wi-Fi / USB tethering: UDP port %d (base port + 2)."),
             uplink_port);
    bullet_wrapped(line);
    bullet_wrapped(T("adb reverse：改用 TCP 转发；电脑→手机（端口 +1）与手机→电脑（端口 +2）都可用。",
                     "adb reverse: forwarded over TCP; both " AD_PC_LABEL " \u2192 phone (port +1) and phone \u2192 " AD_PC_LABEL " "
                     "(port +2) work."));
    ImGui::Dummy(ImVec2(0, 4));
    ImGui::PushStyleColor(ImGuiCol_Text, kMuted);
    ImGui::TextWrapped(T("走 adb reverse 时在电脑上执行三条转发：adb reverse tcp:%d tcp:%d、tcp:%d tcp:%d、tcp:%d tcp:%d。"
                         "三条都转才能双向；旧版电脑不支持 +1 下行时只能手机往电脑送。",
                         "Over adb reverse run three forwards on the " AD_PC_LABEL ": adb reverse tcp:%d tcp:%d, "
                         "tcp:%d tcp:%d, tcp:%d tcp:%d. All three are needed for both directions; an "
                         "older " AD_PC_LABEL " without +1 downlink only carries phone audio into the " AD_PC_LABEL "."),
                      display_port(), display_port(), display_port() + 1, display_port() + 1, display_port() + 2, display_port() + 2);
    ImGui::PopStyleColor();
    ImGui::PushStyleColor(ImGuiCol_Text, kMuted);
    ImGui::TextWrapped("adb reverse tcp:%d tcp:%d  /  tcp:%d tcp:%d  /  tcp:%d tcp:%d",
                       display_port(), display_port(), display_port() + 1, display_port() + 1, display_port() + 2, display_port() + 2);
    ImGui::PopStyleColor();
    card_end();
}

static void page_cloud()
{
    page_header(T("云端", "Cloud"),
                T("AudioDrop Relay：经中继服务器收听和发布房间音频（可选功能，可在设置中开关）。",
                  "AudioDrop Relay: listen to and publish room audio through a relay server (optional; toggle it in Settings)."));

    const bool busy = cloud_connection_busy(g_cloud_snap);
    const auto st = g_cloud_snap.state;

    // ---- invite + connection -------------------------------------------------
    card_begin("##cloud_invite");
    card_title(T("邀请码与服务器", "Invite and server"));
    static char invite_buf[8192] = {};
    ImGui::PushStyleColor(ImGuiCol_Text, kMuted);
    ImGui::TextUnformatted(T("粘贴邀请码（AD1.…），然后点「导入」：",
                             "Paste the invite code (AD1....), then press Import:"));
    ImGui::PopStyleColor();
    ImGui::InputTextMultiline("##cloud_invite_input", invite_buf, sizeof(invite_buf), ImVec2(-1, sc(70)));
    const char* import_label = T("导入", "Import");
    if (ImGui::Button(import_label, ImVec2(std::max(sc(96), button_width(import_label)), 0))) {
        relay::invite_info inv;
        std::string err;
        if (relay::parse_invite(invite_buf, inv, &err)) {
            const bool was_busy = busy;
            g_cloud.invite = inv;
            g_cloud.have_invite = true;
            g_cloud.invite_error.clear();
            g_set.cloud_host = inv.host;
            g_set.cloud_port = inv.port;
            g_set.cloud_ca_b64 = inv.ca_b64;
            g_set.cloud_token = inv.token;
            save_config();
            // Credential hygiene: do not leave the token sitting in the paste box.
            std::memset(invite_buf, 0, sizeof(invite_buf));
            spdlog::info("cloud: invite imported host={}:{} room={} identity={} token={}", inv.host, inv.port,
                         inv.payload.room, inv.payload.id, relay::mask_token(inv.token));
            if (was_busy) {
                cloud_connect(); // reconnect with the new server details
            }
        } else {
            g_cloud.invite_error = err.empty() ? "invalid invite code" : err;
        }
    }
    ImGui::SameLine();
    {
        const char* connect_label = T("连接", "Connect");
        const char* disconnect_label = T("断开", "Disconnect");
        if (busy) {
            if (danger_button(disconnect_label, ImVec2(std::max(sc(110), button_width(disconnect_label)), 0))) {
                cloud_disconnect();
            }
        } else {
            ImGui::BeginDisabled(!g_cloud.have_invite);
            if (primary_button(connect_label, ImVec2(std::max(sc(110), button_width(connect_label)), 0))) {
                cloud_connect();
            }
            ImGui::EndDisabled();
        }
    }
    if (!g_cloud.invite_error.empty()) {
        ImGui::PushStyleColor(ImGuiCol_Text, kDangerText);
        ImGui::TextWrapped("%s%s", T("邀请码无效：", "Invalid invite: "), g_cloud.invite_error.c_str());
        ImGui::PopStyleColor();
    }
    if (g_cloud.have_invite) {
        const auto& inv = g_cloud.invite;
        ImGui::Dummy(ImVec2(0, 4 * g_scale));
        ImGui::Text("%s: %s:%u", T("服务器", "Server"), inv.host.c_str(), (unsigned)inv.port);
        ImGui::Text("%s: %s    %s: %s", T("房间", "Room"), inv.payload.room.c_str(),
                    T("身份", "Identity"), inv.payload.id.c_str());
        char grants[160] = {};
        snprintf(grants, sizeof(grants), "%s%s%s", inv.payload.pub ? T("可发布", "can publish") : "",
                 (inv.payload.pub && inv.payload.sub) ? " / " : "",
                 inv.payload.sub ? T("可收听", "can listen") : "");
        ImGui::Text("%s: %s", T("权限", "Grants"), grants[0] ? grants : T("无", "none"));
        ImGui::Text("%s: %s", T("令牌有效期至", "Token expires"), cloud_format_time(inv.payload.exp).c_str());
        if (inv.payload.exp > 0 && inv.payload.exp < (int64_t)std::time(nullptr)) {
            ImGui::PushStyleColor(ImGuiCol_Text, kWarn);
            ImGui::TextWrapped("%s", T("令牌已过期：请向管理员重新获取邀请码。",
                                       "The token has expired: ask the server admin for a new invite code."));
            ImGui::PopStyleColor();
        }
        muted(T("CA 证书 SHA-256 指纹（首次连接时可与服务器核对）：",
                "CA certificate SHA-256 fingerprint (compare with the server on first connect):"));
        ImGui::PushStyleColor(ImGuiCol_Text, kText);
        ImGui::TextUnformatted(relay::format_hex_groups(relay::ca_fingerprint_hex(inv.ca_der), 8).c_str());
        ImGui::PopStyleColor();
        muted(T("只信任这个导入的 CA；服务器证书按邀请码里的主机名/IP 校验，不提供关闭校验的选项。",
                "Only this imported CA is trusted; the server certificate is verified against the invite host/IP and there is no way to disable verification."));
    } else {
        muted(T("尚未导入邀请码。邀请码由服务器管理员用 audiodrop-server invite 生成。",
                "No invite imported yet. The server admin generates invite codes with audiodrop-server invite."));
    }
    card_end();

    // ---- connection status ---------------------------------------------------
    card_begin("##cloud_status");
    card_title(T("连接状态", "Connection status"));
    {
        const ImVec4 dot = st == relay::relay_client::state_t::connected
                               ? kGreen
                               : (st == relay::relay_client::state_t::disconnected ? kDim : kWarn);
        ImGui::PushStyleColor(ImGuiCol_Text, dot);
        ImGui::TextUnformatted("\u25CF");
        ImGui::PopStyleColor();
        ImGui::SameLine();
        char sline[256];
        if (st == relay::relay_client::state_t::reconnecting && g_cloud_snap.reconnect_in_ms > 0) {
            snprintf(sline, sizeof(sline), T("状态：%s（%u ms 后重试）", "State: %s (retrying in %u ms)"),
                     cloud_state_label(st), g_cloud_snap.reconnect_in_ms);
        } else {
            snprintf(sline, sizeof(sline), T("状态：%s", "State: %s"), cloud_state_label(st));
        }
        ImGui::TextUnformatted(sline);
    }
    if (!g_cloud_snap.last_error.empty()) {
        ImGui::PushStyleColor(ImGuiCol_Text, kDangerText);
        ImGui::TextWrapped("%s%s", T("最近错误：", "Last error: "), g_cloud_snap.last_error.c_str());
        ImGui::PopStyleColor();
    }
    if (busy) {
        draw_link_stats(g_cloud_snap);
        muted(T("云端音频只在本页收听：混音线程每 10 ms 输出一帧，写入独立创建的默认播放设备；与局域网收发互不影响。",
                "Cloud audio is played through this page's own renderer: the mixer writes one 10 ms frame into a separately created default playback device; LAN capture/receive is untouched."));
    } else {
        muted(T("未连接到中继。导入邀请码后点「连接」。", "Not connected to a relay. Import an invite and press Connect."));
    }
    card_end();

    // ---- room streams + listen mode -----------------------------------------
    card_begin("##cloud_streams");
    card_title(T("房间音源与收听方式", "Room streams and listening mode"));
    const char* mode_items[] = {
        T("只听一路（单选）", "Single stream"),
        T("混合全部", "Mix all"),
        T("只听服务器音源", "Server source only"),
    };
    int mode_idx = std::clamp(g_set.cloud_listen_mode, 0, 2);
    muted(T("收听方式", "Listen mode"));
    ImGui::SetNextItemWidth(combo_width(mode_items, 3, 320));
    if (ImGui::Combo("##cloud_mode", &mode_idx, mode_items, 3)) {
        g_set.cloud_listen_mode = mode_idx;
        save_config();
        cloud_apply_mixer_selection();
    }
    muted(T("默认只选一路主收听源；「混合全部」由你显式开启。始终不订阅本机自己发布的流，避免回声。",
            "The default is one primary source; Mix all is an explicit choice. Your own published stream is never subscribed (avoids echo)."));
    ImGui::Dummy(ImVec2(0, 4 * g_scale));

    std::vector<relay_mixer::stream_desc> descs = to_mixer_descs(g_cloud_snap.streams);
    const std::vector<uint32_t> active =
        relay_mixer::compute_active(descs, (relay_mixer::listen_mode)mode_idx,
                                    (uint32_t)std::max(0, g_set.cloud_single_stream), g_cloud_snap.own_stream_id);
    if (g_cloud_snap.streams.empty()) {
        muted(busy ? T("房间里还没有已发布的流。", "No streams are published in the room yet.")
                   : T("连接后这里会列出房间里的流。", "Room streams appear here once connected."));
    } else {
        for (const auto& s : g_cloud_snap.streams) {
            ImGui::PushID((int)s.stream_id);
            const bool own = s.stream_id == g_cloud_snap.own_stream_id;
            bool checked =
                !own && std::find(active.begin(), active.end(), s.stream_id) != active.end();
            if (mode_idx == 0 && !own) {
                if (checkbox("##sub", &checked)) {
                    g_set.cloud_single_stream = checked ? (int)s.stream_id : 0;
                    save_config();
                    cloud_apply_mixer_selection();
                }
            } else {
                ImGui::BeginDisabled(true);
                bool tmp = checked;
                checkbox("##sub", &tmp);
                ImGui::EndDisabled();
            }
            ImGui::SameLine();
            const char* label = s.label.empty() ? s.identity.c_str() : s.label.c_str();
            char line[320];
            snprintf(line, sizeof(line), "#%u  %s  ·  %s%s", s.stream_id, label,
                     s.source_kind.empty() ? T("未知音源", "unknown source") : s.source_kind.c_str(),
                     own ? T("  ·  本机发布", "  ·  this PC") : "");
            ImGui::AlignTextToFramePadding();
            ImGui::TextUnformatted(line);
            if (!s.identity.empty() && s.identity != label) {
                ImGui::SameLine();
                ImGui::PushStyleColor(ImGuiCol_Text, kMuted);
                ImGui::Text("· %s", s.identity.c_str());
                ImGui::PopStyleColor();
            }
            ImGui::PopID();
        }
    }
    if (g_mixer && g_cloud.connect_wanted) {
        draw_mixer_status(g_cloud_mix, g_mixer.get());
    }
    card_end();

    // ---- publish local capture ------------------------------------------------
    draw_publish_card(
        "##cloud_publish", T("发布本机采集到云端", "Publish local capture to the cloud"),
        T("发布本机采集到云端", "Publish local capture to the cloud"), &g_set.cloud_publish,
        &g_cloud.publish_note, busy, g_cloud_snap.publishing, g_cloud_snap.publish_in_flight,
        g_cloud_snap.own_stream_id, g_cloud_snap.last_publish_error,
        T("已开启：连接中继后开始发布。", "On: publishing starts once the relay is connected."),
        T("已发送发布请求，等待中继确认…", "Publish request sent, waiting for the relay..."),
        T("尚未发布（等待中继或权限不足）。", "Not publishing yet (waiting for relay / grant)."),
        T("开启云端发布不会自行启动采集：请用「状态」页的启动/停止控制现有采集；采集未运行或编码仍是 PCM 时没有 Opus 帧可发。",
          "Turning cloud publish on does not start capture by itself: use Start/Stop on the Status page. While capture is stopped or still encodes PCM there are no Opus frames to send."),
        cloud_apply_publish);
}

// ---------------------------------------------------------------- direct page (ADP/1)
static const char* direct_state_label(direct::direct_peer::state_t s)
{
    switch (s) {
    case direct::direct_peer::state_t::idle: return T("空闲", "Idle");
    case direct::direct_peer::state_t::listening: return T("监听中，等待对端连接", "Listening for a guest");
    case direct::direct_peer::state_t::connecting: return T("连接中…", "Connecting...");
    case direct::direct_peer::state_t::authenticating: return T("认证中…", "Authenticating...");
    case direct::direct_peer::state_t::connected: return T("已连接", "Connected");
    case direct::direct_peer::state_t::failed: return T("失败", "Failed");
    }
    return T("空闲", "Idle");
}

static ImVec4 direct_state_dot(direct::direct_peer::state_t s)
{
    switch (s) {
    case direct::direct_peer::state_t::connected:
    case direct::direct_peer::state_t::listening:
        return kGreen;
    case direct::direct_peer::state_t::connecting:
    case direct::direct_peer::state_t::authenticating:
        return kWarn;
    case direct::direct_peer::state_t::failed:
        return kDangerText;
    default:
        return kDim;
    }
}

static void page_direct()
{
    using dp = direct::direct_peer;
    page_header(T("直连", "Direct"),
                T("局域网直连（ADP/1）：两台设备在同一网络内通过 TCP 直接互联，收听和发布音频，无需中继服务器。"
                  "一方开主机，另一方输入地址、端口和 6 位配对码加入。",
                  "Direct LAN (ADP/1): two devices on the same network link directly over TCP to listen and "
                  "publish audio without a relay server. One side hosts; the other joins with its address, "
                  "port and 6-digit pairing code."));

    const auto& snap = g_direct_snap;
    const auto st = snap.state;
    const auto mode = snap.mode;
    const bool host_active = mode == dp::mode_t::host &&
                             (st == dp::state_t::listening || st == dp::state_t::authenticating ||
                              st == dp::state_t::connected);
    const bool guest_active = mode == dp::mode_t::guest &&
                              (st == dp::state_t::connecting || st == dp::state_t::authenticating ||
                               st == dp::state_t::connected);
    const bool connected = st == dp::state_t::connected && (host_active || guest_active);

    // ---- host card ------------------------------------------------------------------------
    card_begin("##direct_host");
    card_title(T("主机（本机监听，等待对端加入）", "Host (listen on this device)"));
    {
        ImGui::AlignTextToFramePadding();
        muted(T("监听端口", "Listen port"));
        ImGui::SameLine(0, sc(10));
        ImGui::SetNextItemWidth(sc(120));
        ImGui::BeginDisabled(host_active);
        if (ImGui::InputInt("##direct_port", &g_set.direct_port, 0, 0)) {
            g_set.direct_port = std::clamp(g_set.direct_port, 1, 65535);
            save_config();
        }
        ImGui::EndDisabled();
        muted(T("监听所有网卡（0.0.0.0），默认端口 42740；对端需填写相同的端口。",
                "Listens on all adapters (0.0.0.0), default port 42740; the guest enters the same port."));
        ImGui::Dummy(ImVec2(0, 4 * g_scale));

        if (host_active && !g_direct_ui.pairing_code.empty()) {
            // The code of the running host session stays visible even if the port field is edited.
            ImGui::AlignTextToFramePadding();
            muted(T("配对码（在另一台设备上输入）：", "Pairing code (enter it on the other device):"));
            ImGui::PushFont(g_font_h1);
            ImGui::TextUnformatted(g_direct_ui.pairing_code.c_str());
            ImGui::PopFont();
            ImGui::SameLine(0, sc(12));
            if (ImGui::Button(T("复制配对码", "Copy code"), sz(110, 32))) {
                ImGui::SetClipboardText(g_direct_ui.pairing_code.c_str());
            }
            muted(T("每次开始监听都会生成新的 6 位配对码。", "A fresh 6-digit code is generated every time hosting starts."));
            ImGui::Dummy(ImVec2(0, 4 * g_scale));

            // Local IPv4 addresses (including link-local 169.254.x.x for a direct Ethernet cable),
            // refreshed at most every 2 s so GetAdaptersAddresses does not run every frame.
            const double now_t = ImGui::GetTime();
            if (g_direct_ui.local_addrs.empty() || now_t >= g_direct_ui.addrs_refresh_at) {
                g_direct_ui.local_addrs = network_manager::get_address_list(true);
                g_direct_ui.addrs_refresh_at = now_t + 2.0;
            }
            muted(T("本机 IPv4 地址（含 169.254.x.x 直连网线地址）：",
                    "This device's IPv4 addresses (including 169.254.x.x direct-cable addresses):"));
            int shown = 0;
            for (const auto& a : g_direct_ui.local_addrs) {
                if (a.empty() || a.rfind("127.", 0) == 0 || a == "0.0.0.0") {
                    continue;
                }
                ImGui::PushID(a.c_str());
                ImGui::AlignTextToFramePadding();
                ImGui::Text("%s:%u", a.c_str(), static_cast<unsigned>(g_direct_ui.listen_port));
                ImGui::SameLine(0, sc(10));
                if (ImGui::Button(T("复制##addr", "Copy##addr"), sz(72, 30))) {
                    const std::string s = a + ":" + std::to_string(static_cast<unsigned>(g_direct_ui.listen_port));
                    ImGui::SetClipboardText(s.c_str());
                }
                ImGui::PopID();
                ++shown;
            }
            if (shown == 0) {
                ImGui::PushStyleColor(ImGuiCol_Text, kWarn);
                ImGui::TextWrapped("%s", T("未找到可用的局域网 IPv4 地址：请检查网线或 Wi-Fi 连接。",
                                          "No local IPv4 address found: check the Ethernet cable or Wi-Fi connection."));
                ImGui::PopStyleColor();
            }
            muted(T("在另一台设备上填上面任意一个地址 + 端口 + 配对码即可加入。",
                    "On the other device, enter one of these addresses + the port + the pairing code to join."));
            ImGui::Dummy(ImVec2(0, 4 * g_scale));
        }

        const char* start_label = T("开始监听", "Start hosting");
        const char* stop_label = T("停止监听", "Stop hosting");
        if (host_active) {
            if (danger_button(stop_label, ImVec2(std::max(sc(120), button_width(stop_label)), 0))) {
                direct_disconnect();
            }
        } else {
            ImGui::BeginDisabled(guest_active);
            if (primary_button(start_label, ImVec2(std::max(sc(120), button_width(start_label)), 0))) {
                direct_start_host();
            }
            ImGui::EndDisabled();
            if (guest_active) {
                muted(T("当前正在作为访客连接；请先断开连接，再开始监听。",
                        "You are connected as a guest; disconnect before hosting."));
            }
        }
        if (host_active) {
            if (st == dp::state_t::connected) {
                char b[256];
                snprintf(b, sizeof(b), T("对端已加入：%s", "Guest joined: %s"),
                         snap.peer_device.empty() ? T("未知设备", "unknown device") : snap.peer_device.c_str());
                ImGui::PushStyleColor(ImGuiCol_Text, kGreen);
                ImGui::TextWrapped("%s", b);
                ImGui::PopStyleColor();
            } else if (st == dp::state_t::authenticating) {
                ImGui::PushStyleColor(ImGuiCol_Text, kWarn);
                ImGui::TextWrapped("%s", T("有设备已连接，等待配对码校验…", "A device is connected, waiting for the pairing code..."));
                ImGui::PopStyleColor();
            } else {
                ImGui::PushStyleColor(ImGuiCol_Text, kGreen);
                ImGui::TextWrapped("%s", T("监听中，等待另一台设备加入…", "Listening, waiting for the other device to join..."));
                ImGui::PopStyleColor();
            }
        }
    }
    card_end();

    // ---- join card ------------------------------------------------------------------------
    card_begin("##direct_join");
    card_title(T("连接主机（作为访客加入）", "Join a host (connect as guest)"));
    static char host_buf[256] = {};
    static char code_buf[16] = {};
    static bool join_bufs_ready = false;
    if (!join_bufs_ready) {
        std::snprintf(host_buf, sizeof(host_buf), "%s", g_set.direct_host.c_str());
        std::snprintf(code_buf, sizeof(code_buf), "%s", g_set.direct_code.c_str());
        join_bufs_ready = true;
    }
    {
        ImGui::AlignTextToFramePadding();
        muted(T("主机地址", "Host address"));
        ImGui::SameLine(0, sc(10));
        ImGui::SetNextItemWidth(sc(210));
        ImGui::BeginDisabled(guest_active);
        if (ImGui::InputTextWithHint("##direct_host_addr", T("例如 192.168.1.20", "e.g. 192.168.1.20"), host_buf,
                                     sizeof(host_buf))) {
            g_set.direct_host = host_buf;
        }
        if (ImGui::IsItemDeactivatedAfterEdit()) {
            save_config();
        }
        ImGui::EndDisabled();
        ImGui::SameLine(0, sc(14));
        ImGui::AlignTextToFramePadding();
        muted(T("端口", "Port"));
        ImGui::SameLine(0, sc(8));
        ImGui::SetNextItemWidth(sc(110));
        ImGui::BeginDisabled(guest_active);
        if (ImGui::InputInt("##direct_peer_port", &g_set.direct_peer_port, 0, 0)) {
            g_set.direct_peer_port = std::clamp(g_set.direct_peer_port, 1, 65535);
            save_config();
        }
        ImGui::EndDisabled();
        ImGui::Dummy(ImVec2(0, 4 * g_scale));
        ImGui::AlignTextToFramePadding();
        muted(T("6 位配对码", "6-digit code"));
        ImGui::SameLine(0, sc(10));
        ImGui::SetNextItemWidth(sc(120));
        ImGui::BeginDisabled(guest_active);
        if (ImGui::InputTextWithHint("##direct_join_code", "000000", code_buf, sizeof(code_buf),
                                     ImGuiInputTextFlags_CharsDecimal | ImGuiInputTextFlags_CharsNoBlank)) {
            if (std::strlen(code_buf) > 6) {
                code_buf[6] = '\0';
            }
            g_set.direct_code = code_buf;
        }
        if (ImGui::IsItemDeactivatedAfterEdit()) {
            save_config();
        }
        ImGui::EndDisabled();
        muted(T("配对码显示在主机页面上，每次开始监听都会重新生成。",
                "The pairing code is shown on the host's Direct page and changes every time hosting starts."));
        ImGui::Dummy(ImVec2(0, 6 * g_scale));

        const char* join_label = T("连接", "Connect");
        const char* drop_label = T("断开", "Disconnect");
        if (guest_active) {
            if (danger_button(drop_label, ImVec2(std::max(sc(110), button_width(drop_label)), 0))) {
                direct_disconnect();
            }
        } else {
            ImGui::BeginDisabled(host_active);
            if (primary_button(join_label, ImVec2(std::max(sc(110), button_width(join_label)), 0))) {
                direct_join();
                // direct_join() trims the settings: reflect the normalized values in the fields.
                std::snprintf(host_buf, sizeof(host_buf), "%s", g_set.direct_host.c_str());
                std::snprintf(code_buf, sizeof(code_buf), "%s", g_set.direct_code.c_str());
            }
            ImGui::EndDisabled();
            if (host_active) {
                muted(T("当前正在监听；请先停止监听，再连接其他主机。",
                        "You are hosting; stop hosting before joining another host."));
            }
        }
        if (guest_active) {
            char b[256];
            if (st == dp::state_t::connected) {
                snprintf(b, sizeof(b), T("已连接到 %s:%u", "Connected to %s:%u"), g_direct_ui.join_host.c_str(),
                         static_cast<unsigned>(g_direct_ui.join_port));
            } else if (st == dp::state_t::authenticating) {
                snprintf(b, sizeof(b), T("正在认证 %s:%u …", "Authenticating with %s:%u..."),
                         g_direct_ui.join_host.c_str(), static_cast<unsigned>(g_direct_ui.join_port));
            } else {
                snprintf(b, sizeof(b), T("正在连接 %s:%u …", "Connecting to %s:%u..."), g_direct_ui.join_host.c_str(),
                         static_cast<unsigned>(g_direct_ui.join_port));
            }
            muted(b);
        }
    }
    card_end();

    // ---- status card ----------------------------------------------------------------------
    card_begin("##direct_status");
    card_title(T("连接状态", "Connection status"));
    {
        const ImVec4 dot = direct_state_dot(st);
        ImGui::PushStyleColor(ImGuiCol_Text, dot);
        ImGui::TextUnformatted("\u25CF");
        ImGui::PopStyleColor();
        ImGui::SameLine();
        char sline[256];
        if (host_active) {
            snprintf(sline, sizeof(sline), T("状态：%s（主机，端口 %u）", "State: %s (host, port %u)"),
                     direct_state_label(st),
                     static_cast<unsigned>(snap.listen_port ? snap.listen_port : g_direct_ui.listen_port));
        } else if (guest_active) {
            snprintf(sline, sizeof(sline), T("状态：%s（访客）", "State: %s (guest)"), direct_state_label(st));
        } else {
            snprintf(sline, sizeof(sline), T("状态：%s", "State: %s"), direct_state_label(st));
        }
        ImGui::TextUnformatted(sline);
    }
    if (!snap.last_error.empty()) {
        ImGui::PushStyleColor(ImGuiCol_Text, kDangerText);
        ImGui::TextWrapped("%s%s", T("最近错误：", "Last error: "), snap.last_error.c_str());
        ImGui::PopStyleColor();
    }
    if (host_active || guest_active) {
        ImGui::Text(T("对端设备：%s", "Peer device: %s"),
                    snap.peer_device.empty() ? "-" : snap.peer_device.c_str());
        draw_link_stats(snap);

        if (snap.streams.empty()) {
            muted(T("尚未收到对端的音频流。", "No audio stream received from the peer yet."));
        } else {
            for (const auto& s : snap.streams) {
                char line[360];
                snprintf(line, sizeof(line),
                         T("#%u  %s  ·  %s  ·  %u 声道 / %u ms / %u bps",
                           "#%u  %s  ·  %s  ·  %u ch / %u ms / %u bps"),
                         s.stream_id, s.label.empty() ? T("未命名流", "unnamed stream") : s.label.c_str(),
                         s.source_kind.empty() ? T("未知音源", "unknown source") : s.source_kind.c_str(), s.channels,
                         s.frame_ms, s.bitrate_bps);
                ImGui::TextUnformatted(line);
            }
        }
        if (g_direct_mixer && g_direct_ui.want_active) {
            draw_mixer_status(g_direct_mix, g_direct_mixer.get());
        }
    } else {
        muted(T("未连接。作为主机开始监听，或作为访客输入主机地址、端口和配对码后点「连接」。",
                "Not connected. Start hosting, or enter the host's address, port and pairing code and press Connect."));
    }
    ImGui::Dummy(ImVec2(0, 2 * g_scale));
    muted(T("直连为局域网内的明文传输（无加密）：配对码只用于限制加入，不能防止同一网络内的窃听；请勿在不信任的网络中使用。",
            "Direct LAN is plaintext on the local network (no encryption): the pairing code only gates joining "
            "and does not stop eavesdropping on the same network. Do not use it on an untrusted network."));
    card_end();

    // ---- publish card ---------------------------------------------------------------------
    draw_publish_card(
        "##direct_publish", T("发布本机采集（给对端收听）", "Publish local capture (for the peer to listen)"),
        T("发布本机采集（给对端收听）", "Publish local capture to the peer"), &g_set.direct_publish,
        &g_direct_ui.publish_note, connected, snap.publishing, snap.publish_in_flight, snap.own_stream_id,
        snap.last_publish_error,
        T("已开启：与对端连接后开始发布。", "On: publishing starts once a peer is connected."),
        T("已发送发布请求，等待对端确认…", "Publish request sent, waiting for the peer..."),
        T("尚未发布（等待对端连接）。", "Not publishing yet (waiting for the peer)."),
        T("开启直连发布不会自行启动采集：请用「状态」页的启动/停止控制现有采集；采集未运行或编码仍是 PCM 时没有 Opus 帧可发。",
          "Turning direct publish on does not start capture by itself: use Start/Stop on the Status page. While capture is stopped or still encodes PCM there are no Opus frames to send."),
        direct_apply_publish);
}

static void page_settings()
{
    page_header(T("设置", "Settings"), T("日志、启动行为和诊断信息。",
                                         "Logging, start-up behaviour and diagnostics."));

    card_begin("##general");
    card_title(T("启动与日志", "Start-up and log"));
    if (checkbox(T("打开程序后自动开始", "Start automatically when the app opens"), &g_set.auto_start)) {
        save_config();
    }
#ifdef __APPLE__
    muted(T("只影响本次启动后的行为，不会写入登录项。",
            "Only affects this launch; nothing is added to login items."));
#else
    muted(T("只影响本次启动后的行为，不会写入开机启动项。",
            "Only affects this launch; nothing is added to Windows start-up."));
#endif
    ImGui::Dummy(ImVec2(0, 6 * g_scale));
    // The stream is meant to run for hours, so closing the window keeps the app running in the
    // background instead of ending it. Some people want X to quit for real, hence the switch.
#ifdef __APPLE__
    if (checkbox(T("关闭窗口后继续在后台运行", "Keep running in the background after closing the window"),
                 &g_set.close_to_tray)) {
        platform_mac::set_close_to_background(g_set.close_to_tray);
        save_config();
    }
    platform_mac::set_close_to_background(g_set.close_to_tray);
    muted(T("开启时关闭窗口后程序仍在后台推流，点程序坞图标即可重新打开；关掉则关闭窗口即退出。",
            "With this on, closing the window keeps the stream running in the background \u2014 click "
            "the Dock icon to reopen. With it off, closing the window quits the app."));
#else
    // The stream is meant to run for hours, so the X button parks the app in the tray instead of
    // ending it. Some people want X to quit for real, hence the switch.
    if (checkbox(T("关闭窗口时最小化到托盘", "Minimise to the tray instead of quitting"), &g_set.close_to_tray)) {
        g_minimize_to_tray = g_set.close_to_tray;
        save_config();
    }
    g_minimize_to_tray = g_set.close_to_tray;
    muted(T("关闭后程序仍在后台推流，可从托盘图标重新打开或退出；关掉这个选项则关闭窗口即退出。",
            "With this on, closing keeps the stream running in the background \u2014 reopen or quit from "
            "the tray icon. With it off, the X button quits."));
#endif
    ImGui::Dummy(ImVec2(0, 8 * g_scale));
    // Two equal columns sized from the card, not a fixed 220. At the 900 px window minimum a fixed
    // width put the language combo past the card's right border.
    const float col_gap = sc(24);
    const float colw = std::max(sc(150), (ImGui::GetContentRegionAvail().x - col_gap) * 0.5f);
    const float col_x = ImGui::GetCursorPosX();
    muted(T("日志级别", "Log level"));
    ImGui::SameLine(col_x + colw + col_gap);
    muted(T("语言", "Language"));
    ImGui::SetNextItemWidth(colw);
    const char* lv_items[] = { T("trace（最详细）", "trace (most detailed)"), "debug", "info", "warn", "error" };
    if (ImGui::Combo("##lv", &g_set.log_level, lv_items, 5)) {
        log_level_apply();
        save_config();
    }
    ImGui::SameLine(col_x + colw + col_gap);
    ImGui::SetNextItemWidth(colw);
    const char* lang_items[] = { "简体中文", "English" };
    if (ImGui::Combo("##lang", &g_set.lang, lang_items, 2)) {
#ifdef __APPLE__
        // The macOS menu bar is built natively and carries its own language; Windows has no such
        // menu (platform_mac is only declared on Apple platforms, so this call must stay guarded).
        platform_mac::set_menu_language(g_set.lang == 1);
#endif
        save_config();
    }
    ImGui::Dummy(ImVec2(0, 12 * g_scale));
    if (ImGui::Button(T("打开日志文件夹", "Open log folder"), sz(190, 34))) {
#ifdef _WIN32
        std::wstring p = log_path();
        auto slash = p.find_last_of(L'\\');
        std::wstring dir = slash == std::wstring::npos ? p : p.substr(0, slash);
        ShellExecuteW(nullptr, L"open", dir.c_str(), nullptr, nullptr, SW_SHOWNORMAL);
#else
        platform_mac::open_path(platform_mac::config_dir());
#endif
    }
    // Own line: sharing the button's line broke the path mid-word ("...au\ndiodrop.log") at the
    // 900 px window minimum. Shows the real path.
    {
#ifdef _WIN32
        std::wstring lp = log_path();
        char buf[MAX_PATH * 2] = {};
        WideCharToMultiByte(CP_UTF8, 0, lp.c_str(), -1, buf, sizeof(buf), nullptr, nullptr);
        muted(buf);
#else
        muted(log_path().c_str());
#endif
    }
    card_end();

    card_begin("##cloud_master");
    card_title(T("云端中继（AudioDrop Relay）", "Cloud relay (AudioDrop Relay)"));
    if (checkbox(T("启用云端中继", "Enable cloud relay"), &g_set.cloud_relay_enabled)) {
        save_config();
        if (g_set.cloud_relay_enabled) {
            cloud_ensure();
        } else {
            cloud_shutdown_all();
            if (g_set.page == 6) {
                g_set.page = 0;
            }
        }
    }
    muted(T("开启后侧栏出现「云端」页：粘贴服务器邀请码，经 TLS 中继收听和发布房间音频。关闭时不创建中继客户端、不发起连接、不显示云端页；局域网功能保持不变。",
            "When on, a Cloud page appears in the sidebar: paste the server's invite code to listen to and publish room audio through the TLS relay. When off, no relay client is created, nothing connects and the Cloud page stays hidden; LAN behaviour is unchanged."));
    ImGui::Dummy(ImVec2(0, 8 * g_scale));
    card_end();

    card_begin("##about");
    card_title(T("关于", "About"));
    ImGui::Text("AudioDrop %s", kAppVersion);
    muted(T("把电脑的声音送到手机，也能把手机的声音送回电脑。\n"
            "基于 audio-share（Apache-2.0）的采集与传输核心，界面为本项目自绘。",
            AD_PC_LABEL " audio to the phone, and the phone's audio back to the " AD_PC_LABEL ".\n"
            "Capture and transport core from audio-share (Apache-2.0); this UI is written for AudioDrop."));
    ImGui::Dummy(ImVec2(0, 8));
    if (ImGui::Button(T("GitHub 发布页", "GitHub Releases"), sz(190, 34))) {
#ifdef _WIN32
        ShellExecuteW(nullptr, L"open", kReleasesUrl, nullptr, nullptr, SW_SHOWNORMAL);
#else
        platform_mac::open_url(kReleasesUrl);
#endif
    }
    muted(T("新版本和更新说明都在这里发布。", "New versions and release notes are published there."));
    card_end();
}

// ---------------------------------------------------------------- frame
static void draw_ui()
{
    // Page 5 is Direct (always present); page 6 is Cloud and only exists while its master toggle is on.
    if (g_set.page < 0 || g_set.page > 6 || (g_set.page == 6 && !g_set.cloud_relay_enabled)) {
        g_set.page = 0;
    }
    ImGuiIO& io = ImGui::GetIO();
    ImGui::SetNextWindowPos(ImVec2(0, 0));
    ImGui::SetNextWindowSize(io.DisplaySize);
    ImGui::Begin("##root", nullptr,
                 ImGuiWindowFlags_NoTitleBar | ImGuiWindowFlags_NoResize | ImGuiWindowFlags_NoMove |
                     ImGuiWindowFlags_NoCollapse | ImGuiWindowFlags_NoScrollbar |
                     ImGuiWindowFlags_NoScrollWithMouse | ImGuiWindowFlags_NoBringToFrontOnFocus |
                     ImGuiWindowFlags_NoNavFocus);

    const float sidebar_w = 200.0f * g_scale;

    // sidebar
    ImGui::PushStyleColor(ImGuiCol_ChildBg, kSidebar);
    ImGui::PushStyleColor(ImGuiCol_Border, kBorder);
    ImGui::PushStyleVar(ImGuiStyleVar_WindowPadding, ImVec2(14 * g_scale, 22 * g_scale));
    ImGui::BeginChild("##nav", ImVec2(sidebar_w, 0), ImGuiChildFlags_AlwaysUseWindowPadding | ImGuiChildFlags_Borders,
                      ImGuiWindowFlags_NoScrollbar);

    ImGui::PushFont(g_font_h1);
    ImGui::TextUnformatted("AudioDrop");
    ImGui::PopFont();
    ImGui::PushStyleColor(ImGuiCol_Text, kMuted);
    // Wrap inside the rail: "PC and phone, both ways" was wider than the compact sidebar and its
    // tail was clipped. (U+21C4/U+2194 are missing from Microsoft YaHei, hence words, not arrows.)
    ImGui::PushTextWrapPos(0.0f);
    ImGui::TextWrapped("%s", T("电脑与手机 双向", AD_PC_LABEL " and phone, both ways"));
    ImGui::PopTextWrapPos();
    ImGui::PopStyleColor();
    ImGui::Dummy(ImVec2(0, 22 * g_scale));

    // Named from the PC's side: the PC "sends" audio to the phone and "receives" audio from it.
    // Source and Link stay separate pages — they configure different things, and merging them hid
    // where the bind address lived.
    const char* nav[] = { T("状态", "Status"), T("发送", "Send"), T("链路", "Link"),
                          T("接收", "Receive"), T("设置", "Settings"), T("直连", "Direct"),
                          T("云端", "Cloud") };
    const int nav_count = g_set.cloud_relay_enabled ? 7 : 6;
    for (int i = 0; i < nav_count; i++) {
        if (nav_item(nav[i], g_set.page == i)) {
            g_set.page = i;
        }
    }

    // bottom status in sidebar
    ImGui::SetCursorPosY(ImGui::GetWindowHeight() - ImGui::GetStyle().WindowPadding.y - 46 * g_scale);
    ImGui::PushStyleColor(ImGuiCol_Text, is_running() ? kGreen : kDim);
    ImGui::TextUnformatted("\u25CF");
    ImGui::PopStyleColor();
    ImGui::SameLine(0, 7 * g_scale);
    muted(is_running() ? T("服务运行中", "Server running") : T("服务已停止", "Server stopped"));
    ImGui::PushStyleColor(ImGuiCol_Text, kMuted);
    ImGui::Text("v%s", kAppVersion);
    ImGui::PopStyleColor();

    ImGui::EndChild();
    ImGui::PopStyleVar();
    ImGui::PopStyleColor(2);

    ImGui::SameLine(0, 0);

    // content: keep the reading column at ~940 px and centre it, so cards do not stretch
    // into unreadable full-width rows on a wide monitor.
    const float content_w = ImGui::GetContentRegionAvail().x;
    const float col_max = 940.0f * g_scale;
    const float pad_x = std::max(28.0f * g_scale, (content_w - col_max) * 0.5f);

    ImGui::PushStyleColor(ImGuiCol_ChildBg, kCanvas);
    ImGui::PushStyleVar(ImGuiStyleVar_WindowPadding, ImVec2(pad_x, 22 * g_scale));
    ImGui::BeginChild("##content", ImVec2(0, 0), ImGuiChildFlags_AlwaysUseWindowPadding);

    switch (g_set.page) {
    case 0: page_status(); break;
    case 1: page_send(); break;
    case 2: page_link(); break;
    case 3: page_receive(); break;
    case 4: page_settings(); break;
    case 5: page_direct(); break;
    case 6:
        if (g_set.cloud_relay_enabled) {
            page_cloud();
        } else {
            page_status();
        }
        break;
    default: page_status(); break;
    }

    ImGui::EndChild();
    ImGui::PopStyleVar();
    ImGui::PopStyleColor();

    ImGui::End();
}

#ifdef _WIN32
// ---------------------------------------------------------------- window icon
// app.rc embeds app.ico as resource 1; load it at the two sizes
// Windows asks for instead of letting the title bar fall back to the stock white square.
static HICON load_icon(int size)
{
    return (HICON)LoadImageW(GetModuleHandleW(nullptr), MAKEINTRESOURCEW(1), IMAGE_ICON, size, size,
                             LR_DEFAULTCOLOR);
}

// ---------------------------------------------------------------- D3D11 plumbing
static void create_target()
{
    ID3D11Texture2D* back = nullptr;
    g_swap->GetBuffer(0, IID_PPV_ARGS(&back));
    if (back) {
        g_device->CreateRenderTargetView(back, nullptr, &g_target);
        back->Release();
    }
}

static void cleanup_target()
{
    if (g_target) {
        g_target->Release();
        g_target = nullptr;
    }
}

static bool create_device(HWND hwnd)
{
    DXGI_SWAP_CHAIN_DESC sd = {};
    sd.BufferCount = 2;
    sd.BufferDesc.Width = 0;
    sd.BufferDesc.Height = 0;
    sd.BufferDesc.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
    sd.BufferDesc.RefreshRate.Numerator = 60;
    sd.BufferDesc.RefreshRate.Denominator = 1;
    sd.Flags = DXGI_SWAP_CHAIN_FLAG_ALLOW_MODE_SWITCH;
    sd.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
    sd.OutputWindow = hwnd;
    sd.SampleDesc.Count = 1;
    sd.Windowed = TRUE;
    sd.SwapEffect = DXGI_SWAP_EFFECT_DISCARD;

    D3D_FEATURE_LEVEL level;
    const D3D_FEATURE_LEVEL levels[] = { D3D_FEATURE_LEVEL_11_0, D3D_FEATURE_LEVEL_10_0 };
    HRESULT hr = D3D11CreateDeviceAndSwapChain(nullptr, D3D_DRIVER_TYPE_HARDWARE, nullptr, 0, levels, 2,
                                               D3D11_SDK_VERSION, &sd, &g_swap, &g_device, &level, &g_context);
    if (FAILED(hr)) {
        return false;
    }
    create_target();
    return true;
}

static LRESULT WINAPI wnd_proc(HWND hwnd, UINT msg, WPARAM wparam, LPARAM lparam)
{
    if (ImGui_ImplWin32_WndProcHandler(hwnd, msg, wparam, lparam)) {
        return true;
    }
    switch (msg) {
    case WM_SIZE:
        if (wparam != SIZE_MINIMIZED && g_device) {
            cleanup_target();
            g_swap->ResizeBuffers(0, (UINT)LOWORD(lparam), (UINT)HIWORD(lparam), DXGI_FORMAT_UNKNOWN, 0);
            create_target();
        }
        return 0;
    case WM_GETMINMAXINFO: {
        auto* mmi = (MINMAXINFO*)lparam;
        mmi->ptMinTrackSize.x = 900;
        mmi->ptMinTrackSize.y = 620;
        return 0;
    }
    case WM_SYSCOMMAND:
        // Minimise also parks in the tray when the setting is on: a minimised window still shows in
        // the taskbar, but the point of the tray is to get the app out of the way entirely.
        if ((wparam & 0xfff0) == SC_MINIMIZE && g_minimize_to_tray) {
            hide_to_tray();
            return 0;
        }
        if ((wparam & 0xfff0) == SC_KEYMENU) {
            return 0;
        }
        break;
    case WM_QUERYENDSESSION:
        // Logoff/shutdown skips the normal exit path, so settings changed since the last
        // Start would be lost without this.
        save_config();
        return TRUE;
    case WM_CLOSE:
        if (g_set.close_to_tray) {
            hide_to_tray();
        } else {
            g_quit = true;
        }
        return 0;
    case WM_TRAYICON:
        if (LOWORD(lparam) == WM_LBUTTONUP || LOWORD(lparam) == WM_LBUTTONDBLCLK) {
            restore_from_tray();
        } else if (LOWORD(lparam) == WM_RBUTTONUP) {
            tray_menu();
        }
        return 0;
    case WM_COMMAND:
        if (LOWORD(wparam) == IDM_TRAY_SHOW) {
            restore_from_tray();
            return 0;
        }
        if (LOWORD(wparam) == IDM_TRAY_EXIT) {
            g_quit = true;
            return 0;
        }
        break;
    case WM_DESTROY:
        PostQuitMessage(0);
        return 0;
    }
    // Explorer restarted: every Shell_NotifyIcon icon is gone and has to be re-added, or the app
    // becomes unreachable after a crash of the shell.
    if (msg == g_taskbar_created_msg && g_taskbar_created_msg != 0) {
        g_tray_visible = false;
        if (!IsWindowVisible(hwnd)) {
            tray_add();
        }
        return 0;
    }
    return DefWindowProcW(hwnd, msg, wparam, lparam);
}

int WINAPI wWinMain(HINSTANCE instance, HINSTANCE, PWSTR, int)
{
    ImGui_ImplWin32_EnableDpiAwareness();

    // One instance only. Two copies would fight over the TCP/UDP port and both would capture the
    // same endpoint, so the second launch just brings the first window forward.
    HANDLE single = CreateMutexW(nullptr, FALSE, L"Local\\AudioDropInstance");
    if (single && GetLastError() == ERROR_ALREADY_EXISTS) {
        if (HWND existing = FindWindowW(L"AudioDropWindow", nullptr)) {
            ShowWindow(existing, IsIconic(existing) ? SW_RESTORE : SW_SHOW);
            SetForegroundWindow(existing);
            // Also pull it out of the tray, otherwise the restored window never appears.
            PostMessageW(existing, WM_COMMAND, IDM_TRAY_SHOW, 0);
        }
        CloseHandle(single);
        return 0;
    }

    // Fixed frame size; only the type, paddings and controls scale with the monitor, so a 125 %
    // display keeps the same window footprint instead of growing by a quarter.
    {
        float sys_scale = 1.0f;
        if (HDC sdc = GetDC(nullptr)) {
            const int dpi_x = GetDeviceCaps(sdc, LOGPIXELSX);
            ReleaseDC(nullptr, sdc);
            if (dpi_x > 0) {
                sys_scale = std::clamp((float)dpi_x / 96.0f, 1.0f, 2.5f);
            }
        }
        g_scale = sys_scale;
    }

    try {
        auto logger = spdlog::basic_logger_mt("file", log_path(), true);        spdlog::set_default_logger(logger);
        spdlog::set_pattern("[%Y-%m-%d %H:%M:%S.%e] [%l] %v");
        spdlog::flush_on(spdlog::level::info);
    } catch (...) {
        // A read-only profile should not stop the app from starting.
    }

    migrate_legacy_config();
    load_config();
    log_level_apply();
    g_minimize_to_tray = g_set.close_to_tray;

    // Dev convenience: `audiodrop.exe --page 2` opens straight on that page.
    {
        int argc = 0;
        if (LPWSTR* argv = CommandLineToArgvW(GetCommandLineW(), &argc)) {
            for (int i = 1; i + 1 < argc; ++i) {
                if (std::wcscmp(argv[i], L"--page") == 0) {
                    g_set.page = std::clamp(_wtoi(argv[i + 1]), 0, 6);
                }
            }
            LocalFree(argv);
        }
    }

    WNDCLASSEXW wc = {};
    wc.cbSize = sizeof(wc);
    wc.style = CS_OWNDC;
    wc.lpfnWndProc = wnd_proc;
    wc.hInstance = instance;
    wc.hCursor = LoadCursor(nullptr, IDC_ARROW);
    wc.hIcon = load_icon(GetSystemMetrics(SM_CXICON));
    wc.hIconSm = load_icon(GetSystemMetrics(SM_CXSMICON));
    wc.lpszClassName = L"AudioDropWindow";
    RegisterClassExW(&wc);

    // Explorer broadcasts this when the taskbar is (re)created; the tray icon has to be re-added.
    g_taskbar_created_msg = RegisterWindowMessageW(L"TaskbarCreated");

    RECT rect = { 0, 0, (LONG)g_width, (LONG)g_height };
    DWORD style = WS_OVERLAPPEDWINDOW;
    AdjustWindowRect(&rect, style, FALSE);

    HWND hwnd = CreateWindowExW(0, wc.lpszClassName, L"AudioDrop", style, CW_USEDEFAULT, CW_USEDEFAULT,
                                rect.right - rect.left, rect.bottom - rect.top, nullptr, nullptr, instance, nullptr);
    if (!hwnd) {
        return 1;
    }
    g_hwnd = hwnd;
    g_nid.hWnd = hwnd;

    // Light theme now: a dark title bar would sit on top of a white window like a leftover from
    // the old palette.
    BOOL dark_title = FALSE;
    DwmSetWindowAttribute(hwnd, 20, &dark_title, sizeof(dark_title));

    if (!create_device(hwnd)) {
        MessageBoxW(hwnd, L"无法初始化 Direct3D 11。\nFailed to initialise Direct3D 11.", L"AudioDrop", MB_ICONERROR);
        return 1;
    }

    ShowWindow(hwnd, SW_SHOWDEFAULT);
    UpdateWindow(hwnd);

    IMGUI_CHECKVERSION();
    ImGui::CreateContext();
    ImGuiIO& io = ImGui::GetIO();
    io.IniFilename = nullptr;
    io.ConfigFlags |= ImGuiConfigFlags_NavEnableKeyboard;

    float dpi = 1.0f;
    {
        HDC dc = GetDC(hwnd);
        if (dc) {
            int dpi_x = GetDeviceCaps(dc, LOGPIXELSX);
            ReleaseDC(hwnd, dc);
            if (dpi_x > 0) {
                dpi = (float)dpi_x / 96.0f;
            }
        }
    }
    dpi = std::clamp(dpi, 1.0f, 2.5f);
    g_scale = dpi;

    load_fonts(dpi);
    apply_style(dpi);

    ImGui_ImplWin32_Init(hwnd);
    ImGui_ImplDX11_Init(g_device, g_context);

    load_endpoints();
    cloud_ensure();

    if (g_set.auto_start) {
        server_start();
    }

    bool done = false;
    while (!done) {
        MSG msg;
        while (PeekMessageW(&msg, nullptr, 0, 0, PM_REMOVE)) {
            TranslateMessage(&msg);
            DispatchMessageW(&msg);
            if (msg.message == WM_QUIT) {
                done = true;
            }
        }
        if (g_quit) {
            done = true;
        }
        if (done) {
            break;
        }

        // A hidden (tray) or minimised window has nothing to draw, but a windowed swap chain does
        // not always report DXGI_STATUS_OCCLUDED for it — without this the loop keeps rendering and
        // burning ~40 % of a core while the app looks idle. The tray menu is a native popup handled
        // by the message pump above, so skipping frames here does not affect it.
        // Link polling stays outside the visibility check: Cloud/Direct sessions keep discovering
        // streams (and following publish-source changes) while the window is hidden.
        poll_links();
        if (!IsWindowVisible(hwnd) || IsIconic(hwnd)) {
            Sleep(50);
            continue;
        }

        ImGui_ImplDX11_NewFrame();
        ImGui_ImplWin32_NewFrame();
        ImGui::NewFrame();

        draw_ui();

        ImGui::Render();
        const float clear[4] = { kBg.x, kBg.y, kBg.z, 1.0f };
        g_context->OMSetRenderTargets(1, &g_target, nullptr);
        g_context->ClearRenderTargetView(g_target, clear);
        ImGui_ImplDX11_RenderDrawData(ImGui::GetDrawData());
        HRESULT present_hr = g_swap->Present(1, 0);
        // A minimized window (or one hidden in the tray) is never presented by DXGI, so
        // Present(1, ...) stops blocking on vsync and returns DXGI_STATUS_OCCLUDED immediately.
        // The loop then spins at 100 % of a core while the app looks idle. A short sleep is
        // enough to keep the tray menu responsive without burning a thread.
        if (present_hr == DXGI_STATUS_OCCLUDED) {
            Sleep(50);
        }
    }

    direct_shutdown_all();
    cloud_shutdown_all();
    if (is_running()) {
        server_stop();
    }
    save_config();
    tray_remove();

    ImGui_ImplDX11_Shutdown();
    ImGui_ImplWin32_Shutdown();
    ImGui::DestroyContext();

    cleanup_target();
    if (g_swap) {
        g_swap->Release();
    }
    if (g_context) {
        g_context->Release();
    }
    if (g_device) {
        g_device->Release();
    }
    DestroyWindow(hwnd);
    UnregisterClassW(wc.lpszClassName, instance);
    return 0;
}
#else // __APPLE__
// ---------------------------------------------------------------- macOS entry point
// The UI code above is shared verbatim; only the window, renderer and event pump come from
// macos_shell.mm (Cocoa window + CAMetalLayer + ImGui OSX/Metal backends).
static int run_app_mac(int argc, char** argv)
{
    // Hand off to an already-running copy before opening the log: the logger truncates
    // audiodrop.log on startup, which would wipe the running instance's log. LaunchServices
    // reopens that instance (also restoring a window hidden with "keep running in the background").
    if (platform_mac::handoff_to_running_instance()) {
        return 0;
    }

    // macOS lays the window out in AppKit points (1 pt = 1 logical pixel). The shared UI was tuned
    // on Windows at 100% DPI (15.5 px body text); the Mac shell renders at 0.84x (13.0 pt body,
    // 19.3 pt headings — macOS HIG body size) and opens at 720x480 pt, clamped to the screen.
    constexpr int kMacWindowW = 720;
    constexpr int kMacWindowH = 480;
    constexpr float kMacUiScale = 0.84f;

    try {
        auto logger = spdlog::basic_logger_mt("file", log_path(), true);
        spdlog::set_default_logger(logger);
        spdlog::set_pattern("[%Y-%m-%d %H:%M:%S.%e] [%l] %v");
        spdlog::flush_on(spdlog::level::info);
    } catch (...) {
        // A read-only home should not stop the app from starting.
    }

    load_config();
    log_level_apply();
    // Dev convenience: `AudioDrop --page 2` opens straight on that page (after load_config so the
    // flag wins over the saved page, matching the Windows entry point).
    for (int i = 1; i + 1 < argc; i++) {
        if (std::strcmp(argv[i], "--page") == 0) {
            g_set.page = std::clamp(std::atoi(argv[i + 1]), 0, 6);
        }
    }
    // Keep the macOS "keep running after closing the window" default aligned with the setting.
    platform_mac::set_close_to_background(g_set.close_to_tray);
    // Main-menu items follow the same language setting as the ImGui UI (safe before init()).
    platform_mac::set_menu_language(g_set.lang == 1);
    // Cmd+Q / Dock Quit / logout end the process inside AppKit's terminate path, so give the shell
    // the same stop-server + save-config step the window-close exit runs below.
    platform_mac::set_termination_handler([] {
        direct_shutdown_all();
        cloud_shutdown_all();
        if (is_running()) {
            server_stop();
        }
        save_config();
    });

    std::string shell_error;
    if (!platform_mac::init(kMacWindowW, kMacWindowH, "AudioDrop", shell_error)) {
        if (shell_error.empty()) {
            return 0; // another instance started in the meantime and was brought to the front
        }
        spdlog::error("window init failed: {}", shell_error);
        std::fprintf(stderr, "AudioDrop: %s\n", shell_error.c_str());
        // Finder launches have no terminal: show the failure instead of exiting silently.
        const std::string alert = std::string(T("窗口初始化失败：\n", "The window could not be created:\n")) +
                                  shell_error;
        platform_mac::show_error_alert(T("AudioDrop 无法启动", "AudioDrop could not start"), alert);
        return 1;
    }

    // Layout is in AppKit points; Retina density comes from ImGui's DisplayFramebufferScale, so
    // g_scale only sets the Mac type scale (0.84x -> ~13.0 pt body text), independent of display DPI.
    g_scale = kMacUiScale;

    IMGUI_CHECKVERSION();
    ImGui::CreateContext();
    ImGuiIO& io = ImGui::GetIO();
    io.IniFilename = nullptr;
    io.ConfigFlags |= ImGuiConfigFlags_NavEnableKeyboard;

    load_fonts(g_scale);
    apply_style(g_scale);
    platform_mac::set_clear_color(kBg.x, kBg.y, kBg.z);
    if (!platform_mac::init_imgui()) {
        spdlog::error("failed to initialise the Metal/OSX backends");
        platform_mac::shutdown();
        ImGui::DestroyContext();
        platform_mac::show_error_alert(
            T("AudioDrop 无法启动", "AudioDrop could not start"),
            T("图形后端初始化失败。请确认这台 Mac 支持 Metal 或 OpenGL 3.2。\n",
              "The graphics backend could not be initialised. This Mac needs Metal or OpenGL 3.2.\n"));
        return 1;
    }

    load_endpoints();
    cloud_ensure();

    if (g_set.auto_start) {
        server_start();
    }

    bool done = false;
    while (!done) {
        bool hidden = false;
        platform_mac::poll(&done, &hidden);
        if (g_quit) {
            done = true;
        }
        if (done) {
            break;
        }
        // A hidden / minimised / fully occluded window has nothing to draw: sleep like the Windows
        // loop does instead of spinning a core. Link polling runs regardless (see poll_links()).
        poll_links();
        if (hidden) {
            platform_mac::idle_wait(50);
            continue;
        }
        if (!platform_mac::begin_frame()) {
            // No drawable right now (e.g. display reconfiguration); back off briefly.
            platform_mac::idle_wait(16);
            continue;
        }
        ImGui::NewFrame();
        draw_ui();
        ImGui::Render();
        platform_mac::end_frame();
    }

    direct_shutdown_all();
    cloud_shutdown_all();
    if (is_running()) {
        server_stop();
    }
    save_config();

    platform_mac::shutdown();
    ImGui::DestroyContext();
    return 0;
}

int main(int argc, char** argv)
{
    return run_app_mac(argc, argv);
}
#endif // _WIN32
