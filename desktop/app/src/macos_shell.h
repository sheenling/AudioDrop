// Native macOS shell for the AudioDrop desktop UI (Cocoa window + Metal renderer, with an OpenGL
// 3.2 Core fallback when Metal is unavailable). main.cpp stays plain C++: everything AppKit /
// Objective-C lives in macos_shell.mm.
//
// Layout units are AppKit points: the caller opens a 720x480 pt window at g_scale 0.84 (the Mac
// type scale). ImGui's DisplayFramebufferScale comes from the window's backingScaleFactor, so
// Retina screens render and rasterize text at native density. The window is clamped to the screen's
// visible area, kept at least 680x430 pt, and its frame is remembered between launches.
//
// The app is light-only (forced Aqua appearance even in Dark Mode). Cmd+Q / Dock Quit / logout run
// the registered termination handler and then let AppKit end the process; closing the window with
// "keep running in the background" off, SIGINT/SIGTERM/SIGHUP return to main() for a full shutdown.

#pragma once

#ifdef __APPLE__

#include <functional>
#include <string>

namespace platform_mac {

/**
 * Single-instance handoff. Takes an exclusive flock on <config_dir>/instance.lock; if this process
 * gets it, returns false and holds the lock for the rest of the process lifetime. If another copy
 * already holds it, asks that copy (by PID from the lock file, via LaunchServices reopen) to show
 * its window and come to the front, then returns true so the caller exits before opening the log.
 */
bool handoff_to_running_instance();

/**
 * Localized main menu (About/Hide/Quit/Window items). Safe to call before init(): stores the
 * language; init() builds the menu with it. Safe to call after init(): rebuilds app.mainMenu.
 */
void set_menu_language(bool english);

/** Shows a modal AppKit alert (used when the shell cannot initialise from a Finder launch). */
void show_error_alert(const std::string& title, const std::string& message);

/**
 * Creates NSApplication, the main menu, the window (clamped to the screen's visible area, frame
 * restored from the last run when available) and the view, then initialises ImGui's OSX platform
 * backend (and caller's renderer backend). Uses Metal (CAMetalLayer) when MTLCreateSystemDefaultDevice()
 * is available, otherwise falls back to NSOpenGLView + imgui_impl_opengl3. Returns false when neither
 * renderer is available (err filled).
 */
bool init(int width, int height, const char* title, std::string& err);

/** Initialises the ImGui OSX + Metal (or OSX + OpenGL3) backends. Call after ImGui::CreateContext()
 *  and font setup. */
bool init_imgui();

/** Drains the NSApplication event queue and reports whether the app should quit (window close
 *  with "keep running in the background" off, or SIGINT/SIGTERM/SIGHUP) and whether the window is
 *  hidden, minimised or fully occluded. Cmd+Q / Dock Quit / logout do not travel through here:
 *  AppKit ends the process inside the terminate path after calling the termination handler. */
void poll(bool* should_quit, bool* window_hidden);

/** Starts one frame (acquires a drawable, sets the clear pass, runs the ImGui backend NewFrame).
 *  Returns false when there is nothing to draw right now (no drawable). */
bool begin_frame();

/** Renders the current ImGui draw data into the acquired drawable and presents it. */
void end_frame();

/** Shuts the ImGui backends down and releases the window. Call before ImGui::DestroyContext(). */
void shutdown();

/** Registers the cleanup run on the main thread when AppKit is about to end the process (Cmd+Q,
 *  Dock Quit, logout/shutdown), just before -[NSApplication terminate:] exits. It must stop the
 *  server and save the config, matching main()'s own exit path; keep it bounded and non-UI.
 *  Window-close quits and signals do not use it: those return to main() and run the full shutdown. */
void set_termination_handler(std::function<void()> handler);

/** Sleep for `ms` milliseconds (idle path when the window is hidden/occluded). */
void idle_wait(int ms);

/** Background RGB (0..1) used to clear each frame. */
void set_clear_color(float r, float g, float b);

/** Closing the window hides it (true) or quits the app (false). */
void set_close_to_background(bool enabled);

/** ~/Library/Application Support/AudioDrop, created on demand. */
std::string config_dir();

/** A CJK-capable system font file plus the face index inside a .ttc collection (0 usually). */
struct UiFont {
    std::string path;
    int face_index = 0;
};
UiFont resolve_ui_font();

/** Opens a folder/file in Finder or a URL in the default browser. */
void open_path(const std::string& path);
void open_url(const std::string& url);

/** Opens System Settings on the Sound pane. */
void open_sound_settings();

} // namespace platform_mac

#endif // __APPLE__
