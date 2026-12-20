// Native macOS shell for the AudioDrop desktop UI (Cocoa window + Metal renderer, with an OpenGL
// 3.2 Core fallback when Metal is unavailable). main.cpp stays plain C++: everything AppKit /
// Objective-C lives in macos_shell.mm.
//
// Layout units are AppKit points: the caller opens a 1030x650 pt window at g_scale 0.9 (the Mac
// type scale). ImGui's DisplayFramebufferScale comes from the window's backingScaleFactor, so
// Retina screens render and rasterize text at native density. The window is clamped to the screen's
// visible area, kept at least 880x560 pt, and its frame is remembered between launches.

#pragma once

#ifdef __APPLE__

#include <string>

namespace platform_mac {

/**
 * Creates NSApplication, the main menu, the window (clamped to the screen's visible area, frame
 * restored from the last run when available) and the view, then initialises ImGui's OSX platform
 * backend (and caller's renderer backend). Uses Metal (CAMetalLayer) when MTLCreateSystemDefaultDevice()
 * is available, otherwise falls back to NSOpenGLView + imgui_impl_opengl3. Returns false when neither
 * renderer is available (err filled) or when another instance of the app is already running (err left
 * empty: the other instance was brought to the front).
 */
bool init(int width, int height, const char* title, std::string& err);

/** Initialises the ImGui OSX + Metal (or OSX + OpenGL3) backends. Call after ImGui::CreateContext()
 *  and font setup. */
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
