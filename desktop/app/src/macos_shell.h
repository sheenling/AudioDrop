// Native macOS shell for the AudioDrop desktop UI (Cocoa window + Metal renderer).
// main.cpp stays plain C++: everything AppKit/Objective-C lives in macos_shell.mm.
//
// Layout units are AppKit points (window 1160x720 pt); ImGui's DisplayFramebufferScale comes from
// the window's backingScaleFactor, so Retina screens render/text rasterize at native density while
// g_scale stays 1.0.

#pragma once

#ifdef __APPLE__

#include <string>

namespace platform_mac {

/**
 * Creates NSApplication, the main menu, the window, the Metal device and the CAMetalLayer-backed
 * view. Returns false when Metal is unavailable (err filled) or when another instance of the app
 * is already running (err left empty: the other instance was brought to the front).
 */
bool init(int width, int height, const char* title, std::string& err);

/** Initialises the ImGui OSX + Metal backends. Call after ImGui::CreateContext() and font setup. */
bool init_imgui();

/** Drains the NSApplication event queue and reports whether the app should quit / window is idle. */
void poll(bool* should_quit, bool* window_hidden);

/** Starts one frame (acquires a drawable, sets the clear pass, runs the ImGui backend NewFrame).
 *  Returns false when there is nothing to draw right now (no drawable). */
bool begin_frame();

/** Renders the current ImGui draw data into the acquired drawable and presents it. */
void end_frame();

/** Shuts the ImGui backends down and releases the window. Call before ImGui::DestroyContext(). */
void shutdown();

/** Sleep for `ms` milliseconds (idle path when the window is hidden/occluded). */
void idle_wait(int ms);

/** Background RGB (0..1) used to clear each frame. */
void set_clear_color(float r, float g, float b);

/** Closing the window hides it (true) or quits the app (false). */
void set_close_to_background(bool enabled);

/** ~/Library/Application Support/AudioDrop, created on demand. */
std::string config_dir();

/** Path of a CJK-capable system font file ("" if none was found). */
std::string resolve_ui_font();

/** Opens a folder/file in Finder or a URL in the default browser. */
void open_path(const std::string& path);
void open_url(const std::string& url);

/** Opens System Settings on the Sound pane. */
void open_sound_settings();

} // namespace platform_mac

#endif // __APPLE__
