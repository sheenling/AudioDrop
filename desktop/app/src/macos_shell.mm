// Native macOS shell for AudioDrop's ImGui UI: Cocoa window + CAMetalLayer + Metal rendering.
// Built as Objective-C++ with ARC; main.cpp only sees the plain C++ functions in macos_shell.h.

#ifdef __APPLE__

#define GL_SILENCE_DEPRECATION 1
#import <Cocoa/Cocoa.h>
#import <CoreText/CoreText.h>
#import <Metal/Metal.h>
#import <QuartzCore/CAMetalLayer.h>
#import <OpenGL/OpenGL.h>
#import <OpenGL/gl3.h>
#include <dispatch/dispatch.h>

#include "imgui.h"
#include "imgui_impl_metal.h"
#include "imgui_impl_opengl3.h"
#include "imgui_impl_osx.h"
#include "macos_shell.h"

#include <algorithm>
#include <cerrno>
#include <chrono>
#include <cmath>
#include <csignal>
#include <cstdio>
#include <fcntl.h>
#include <functional>
#include <string>
#include <sys/file.h>
#include <thread>
#include <unistd.h>

// ---------------------------------------------------------------- view / delegate

/**
 * Layer-backed Metal view. AppKit owns the layer tree and creates our CAMetalLayer through
 * -makeBackingLayer (the documented "custom Metal view" pattern). This matters because
 * ImGui_ImplOSX_Init() adds its KeyEventResponder as a subview: assigning view.layer directly
 * after wantsLayer=YES would turn the view into a layer-hosting view, which does not support
 * subviews or AppKit's layer management.
 */
@interface ADMainView : NSView
@end

@implementation ADMainView
- (CALayer*)makeBackingLayer
{
    return [CAMetalLayer layer];
}
- (BOOL)wantsUpdateLayer
{
    return YES;
}
- (BOOL)isOpaque
{
    return YES;
}
- (BOOL)acceptsFirstResponder
{
    return YES;
}
- (BOOL)acceptsFirstMouse:(NSEvent*)event
{
    (void)event;
    return YES;
}
@end

/** OpenGL fallback view (macOS VMs / GPUs without Metal): NSOpenGLView + ImGui OpenGL3 backend. */
@interface ADGLView : NSOpenGLView
@end

@implementation ADGLView
- (BOOL)isOpaque
{
    return YES;
}
- (BOOL)acceptsFirstResponder
{
    return YES;
}
- (BOOL)acceptsFirstMouse:(NSEvent*)event
{
    (void)event;
    return YES;
}
@end

@interface ADAppDelegate : NSObject <NSApplicationDelegate, NSWindowDelegate>
@property(nonatomic, assign) BOOL shouldQuit;
@end

// ---------------------------------------------------------------- globals (ARC-managed)

static NSWindow* g_window = nil;
static NSView* g_view = nil;
static CAMetalLayer* g_layer = nil;
static id<MTLDevice> g_device = nil;
static id<MTLCommandQueue> g_queue = nil;
static id<CAMetalDrawable> g_drawable = nil;
static MTLRenderPassDescriptor* g_pass = nil;
static ADAppDelegate* g_delegate = nil;
static bool g_use_metal = false;
static bool g_imgui_ready = false;
static NSOpenGLContext* g_gl_context = nil;
static bool g_close_to_background = true;
static bool g_termination_handled = false;
static std::function<void()> g_termination_handler;
static volatile std::sig_atomic_t g_signal_quit = 0;
static float g_clear_color[3] = { 0.976f, 0.996f, 1.0f };
static int g_instance_lock_fd = -1;
static bool g_menu_english = false;

/** macOS 14 deprecates activateIgnoringOtherApps: in favour of the cooperative activate request. */
static void activate_app()
{
    if (@available(macOS 14.0, *)) {
        [NSApp activate];
    } else {
        [NSApp activateIgnoringOtherApps:YES];
    }
}

/** SIGINT / SIGTERM / SIGHUP ask the main loop to take the normal shutdown path (stop the
 *  server, save the config); a second signal while that is still running exits immediately. */
static void handle_quit_signal(int sig)
{
    if (g_signal_quit != 0) {
        _exit(128 + sig);
    }
    g_signal_quit = sig;
}

/** Hardware-accelerated OpenGL 3.2 Core if available, else the Apple Software Renderer. */
static NSOpenGLPixelFormat* create_gl_pixel_format()
{
    NSOpenGLPixelFormatAttribute hw_attrs[] = {
        NSOpenGLPFAOpenGLProfile, NSOpenGLProfileVersion3_2Core,
        NSOpenGLPFAColorSize, 24,
        NSOpenGLPFAAlphaSize, 8,
        NSOpenGLPFADepthSize, 24,
        NSOpenGLPFADoubleBuffer,
        NSOpenGLPFAAccelerated,
        0
    };
    NSOpenGLPixelFormat* pf = [[NSOpenGLPixelFormat alloc] initWithAttributes:hw_attrs];
    if (pf) {
        return pf;
    }
    NSOpenGLPixelFormatAttribute sw_attrs[] = {
        NSOpenGLPFAOpenGLProfile, NSOpenGLProfileVersion3_2Core,
        NSOpenGLPFAColorSize, 24,
        NSOpenGLPFAAlphaSize, 8,
        NSOpenGLPFADepthSize, 24,
        NSOpenGLPFADoubleBuffer,
        NSOpenGLPFARendererID, (NSOpenGLPixelFormatAttribute)kCGLRendererGenericFloatID,
        0
    };
    return [[NSOpenGLPixelFormat alloc] initWithAttributes:sw_attrs];
}

@implementation ADAppDelegate

- (BOOL)windowShouldClose:(NSWindow*)sender
{
    if (g_close_to_background) {
        // Stay running in the background (streams keep flowing); click the Dock icon to reopen.
        [sender orderOut:nil];
        return NO;
    }
    self.shouldQuit = YES;
    return YES;
}

- (BOOL)applicationShouldHandleReopen:(NSApplication*)sender hasVisibleWindows:(BOOL)flag
{
    (void)sender;
    if (!flag && g_window) {
        if (g_window.isMiniaturized) {
            [g_window deminiaturize:nil];
        }
        [g_window makeKeyAndOrderFront:nil];
    }
    activate_app();
    return YES;
}

- (NSApplicationTerminateReply)applicationShouldTerminate:(NSApplication*)sender
{
    (void)sender;
    // Cmd+Q / Dock "Quit" / logout: AppKit ends the process as soon as this returns
    // NSTerminateNow, so run the same stop-the-server + save-the-config step that main() runs on
    // a window-close quit. Cleanup has to happen here rather than from the main loop: returning
    // NSTerminateLater parks -[NSApplication terminate:] in a nested AppKit loop waiting for the
    // reply, so a manual main loop would never get control back to send it. Repeated requests
    // during the same quit simply proceed to terminate.
    if (g_termination_handled) {
        return NSTerminateNow;
    }
    g_termination_handled = true;
    if (g_termination_handler) {
        try {
            g_termination_handler();
        } catch (...) {
            // Never let a cleanup exception stop AppKit from terminating.
        }
    }
    return NSTerminateNow;
}

- (BOOL)applicationSupportsSecureRestorableState:(NSApplication*)app
{
    (void)app;
    return YES;
}

@end

namespace platform_mac {

/** Brings a specific running PID's window back (including one hidden with "keep running"). */
static bool activate_existing_pid(pid_t pid)
{
    NSRunningApplication* other = [NSRunningApplication runningApplicationWithProcessIdentifier:pid];
    if (!other || other.terminated) {
        return false;
    }
    // Target the running copy's own bundle, not ours: the two launches may come from different
    // paths (e.g. Applications and a mounted DMG) with the same bundle id. LaunchServices delivers
    // a reopen event, which shows a hidden window through applicationShouldHandleReopen.
    NSURL* bundle_url = other.bundleURL;
    if (!bundle_url) {
        [other activateWithOptions:NSApplicationActivateAllWindows];
        return true;
    }
    NSWorkspaceOpenConfiguration* config = [NSWorkspaceOpenConfiguration configuration];
    config.activates = YES;
    dispatch_semaphore_t sem = dispatch_semaphore_create(0);
    [[NSWorkspace sharedWorkspace]
        openApplicationAtURL:bundle_url
               configuration:config
           completionHandler:^(NSRunningApplication* app, NSError* error) {
             (void)app;
             (void)error;
             dispatch_semaphore_signal(sem);
           }];
    // The completion handler runs on an internal queue, not the main thread.
    if (dispatch_semaphore_wait(sem, dispatch_time(DISPATCH_TIME_NOW,
                                                   (int64_t)(2 * NSEC_PER_SEC))) != 0) {
        [other activateWithOptions:NSApplicationActivateAllWindows];
    }
    return true;
}

/** Fallback for a home where the lock file cannot be created: scan running apps by bundle id. */
static bool handoff_to_running_instance_impl()
{
    NSString* bundle_id = [[NSBundle mainBundle] bundleIdentifier];
    if (!bundle_id) {
        return false;
    }
    const pid_t self_pid = getpid();
    for (NSRunningApplication* other in
         [NSRunningApplication runningApplicationsWithBundleIdentifier:bundle_id]) {
        if (other.processIdentifier != self_pid && !other.terminated) {
            return activate_existing_pid(other.processIdentifier);
        }
    }
    return false;
}

bool handoff_to_running_instance()
{
    @autoreleasepool {
        // Two copies would fight over the TCP/UDP ports and both truncate audiodrop.log. An
        // exclusive flock is race-free (unlike scanning NSRunningApplication twice, which let two
        // simultaneous launches both see the other and both exit). The lock is held for the whole
        // process lifetime by keeping g_instance_lock_fd open.
        const std::string lock_path = config_dir() + "/instance.lock";
        const int fd = ::open(lock_path.c_str(), O_RDWR | O_CREAT | O_CLOEXEC, 0600);
        if (fd < 0) {
            return handoff_to_running_instance_impl();
        }
        if (::flock(fd, LOCK_EX | LOCK_NB) == 0) {
            if (::ftruncate(fd, 0) == 0) {
                const std::string pid_text = std::to_string((long)getpid()) + "\n";
                const ssize_t ignored = ::write(fd, pid_text.data(), pid_text.size());
                (void)ignored;
            }
            g_instance_lock_fd = fd;
            return false;
        }
        const int err = errno;
        ::close(fd);
        if (err != EWOULDBLOCK && err != EAGAIN) {
            return handoff_to_running_instance_impl();
        }
        // Another copy owns the lock. Its PID is written right after acquiring the flock; poll
        // briefly in case we lost the race to that write, then ask it to show its window.
        for (int attempt = 0; attempt < 60; ++attempt) {
            pid_t owner = 0;
            if (FILE* f = ::fopen(lock_path.c_str(), "r")) {
                long v = 0;
                if (::fscanf(f, "%ld", &v) == 1 && v > 0) {
                    owner = (pid_t)v;
                }
                ::fclose(f);
            }
            if (owner > 0) {
                NSRunningApplication* app =
                    [NSRunningApplication runningApplicationWithProcessIdentifier:owner];
                if (app && !app.terminated) {
                    activate_existing_pid(owner);
                    return true;
                }
            }
            ::usleep(20 * 1000);
        }
        // The owner is still starting up (or exited between flock and the PID write): do not
        // launch a third copy; this process simply exits.
        return true;
    }
}

/** Localized Cocoa main menu. Kept in sync with the in-app language selector. */
static void build_main_menu()
{
    NSApplication* app = [NSApplication sharedApplication];
    const bool en = g_menu_english;
    NSMenu* menubar = [[NSMenu alloc] init];
    NSMenuItem* app_item = [[NSMenuItem alloc] init];
    [menubar addItem:app_item];
    NSMenu* app_menu = [[NSMenu alloc] initWithTitle:@"AudioDrop"];
    [app_menu addItemWithTitle:(en ? @"About AudioDrop" : @"关于 AudioDrop")
                        action:@selector(orderFrontStandardAboutPanel:)
                 keyEquivalent:@""];
    [app_menu addItem:[NSMenuItem separatorItem]];
    [app_menu addItemWithTitle:(en ? @"Hide AudioDrop" : @"隐藏 AudioDrop")
                        action:@selector(hide:)
                 keyEquivalent:@"h"];
    NSMenuItem* hide_others = [app_menu addItemWithTitle:(en ? @"Hide Others" : @"隐藏其他")
                                                  action:@selector(hideOtherApplications:)
                                           keyEquivalent:@"h"];
    hide_others.keyEquivalentModifierMask = NSEventModifierFlagCommand | NSEventModifierFlagOption;
    [app_menu addItemWithTitle:(en ? @"Show All" : @"全部显示")
                        action:@selector(unhideAllApplications:)
                 keyEquivalent:@""];
    [app_menu addItem:[NSMenuItem separatorItem]];
    [app_menu addItemWithTitle:(en ? @"Quit AudioDrop" : @"退出 AudioDrop")
                        action:@selector(terminate:)
                 keyEquivalent:@"q"];
    app_item.submenu = app_menu;

    NSMenuItem* window_item = [[NSMenuItem alloc] init];
    [menubar addItem:window_item];
    NSMenu* window_menu = [[NSMenu alloc] initWithTitle:(en ? @"Window" : @"窗口")];
    [window_menu addItemWithTitle:(en ? @"Close" : @"关闭")
                           action:@selector(performClose:)
                    keyEquivalent:@"w"];
    [window_menu addItemWithTitle:(en ? @"Minimize" : @"最小化")
                           action:@selector(performMiniaturize:)
                    keyEquivalent:@"m"];
    [window_menu addItemWithTitle:(en ? @"Zoom" : @"缩放")
                           action:@selector(performZoom:)
                    keyEquivalent:@""];
    [window_menu addItem:[NSMenuItem separatorItem]];
    [window_menu addItemWithTitle:(en ? @"Bring All to Front" : @"前置全部窗口")
                           action:@selector(arrangeInFront:)
                    keyEquivalent:@""];
    window_item.submenu = window_menu;
    app.mainMenu = menubar;
    app.windowsMenu = window_menu;
}

void set_menu_language(bool english)
{
    g_menu_english = english;
    if (g_window) {
        @autoreleasepool {
            build_main_menu();
        }
    }
}

void show_error_alert(const std::string& title, const std::string& message)
{
    @autoreleasepool {
        NSApplication* app = [NSApplication sharedApplication];
        NSAlert* alert = [[NSAlert alloc] init];
        alert.messageText = [NSString stringWithUTF8String:(title.empty() ? "AudioDrop" : title.c_str())];
        alert.informativeText = [NSString stringWithUTF8String:message.c_str()];
        [alert addButtonWithTitle:@"OK"];
        activate_app();
        [alert runModal];
        (void)app;
    }
}

bool init(int width, int height, const char* title, std::string& err)
{
    @autoreleasepool {
        NSApplication* app = [NSApplication sharedApplication];
        [app setActivationPolicy:NSApplicationActivationPolicyRegular];

        // The stream should always get to run main.cpp's stop-and-save path before the process
        // exits; sudden termination would let the system kill a responsive app without asking.
        [[NSProcessInfo processInfo] disableSuddenTermination];
        std::signal(SIGINT, handle_quit_signal);
        std::signal(SIGTERM, handle_quit_signal);
        std::signal(SIGHUP, handle_quit_signal);

        // The UI is light-only; force Aqua so Dark Mode does not pair a dark title bar and dark
        // system panels with a light canvas (NSRequiresAquaSystemAppearance is deprecated).
        NSAppearance* aqua = [NSAppearance appearanceNamed:NSAppearanceNameAqua];
        app.appearance = aqua;

        g_delegate = [[ADAppDelegate alloc] init];
        app.delegate = g_delegate;

        // Main menu: without one Cmd+Q / Cmd+H do nothing in a hand-built app. There is
        // deliberately no Edit menu: ImGui handles Cmd+C/V/X/A/Z itself, and AppKit items bound to
        // paste:/copy: would find no responder in the ImGui view and beep. The Window menu wires
        // Cmd+W / Cmd+M to NSWindow's own actions. Rebuilt when the in-app language changes.
        build_main_menu();

        [app finishLaunching];

        // A Metal device whose command queue cannot be created is unusable; fall through to the
        // OpenGL 3.2 path instead of aborting startup (VM / virtual GPU edge cases).
        g_device = MTLCreateSystemDefaultDevice();
        if (g_device) {
            g_queue = [g_device newCommandQueue];
            if (!g_queue) {
                g_device = nil;
            }
        }
        g_use_metal = g_device != nil && g_queue != nil;

        // Minimum content size: below 680x430 pt (820x520 at the old 0.85 scale) the source chips
        // and card rows get cramped.
        static const CGFloat kMinContentW = 680.0;
        static const CGFloat kMinContentH = 430.0;
        NSWindowStyleMask style = NSWindowStyleMaskTitled | NSWindowStyleMaskClosable |
                                  NSWindowStyleMaskMiniaturizable | NSWindowStyleMaskResizable;
        NSRect content_rect = NSMakeRect(0, 0, width, height);
        // Keep the default window inside the screen's visible frame (the caller asks for
        // 720x480 pt; smaller screens get a slightly smaller window instead of one that hangs
        // under the Dock or off the right edge).
        if (NSScreen* screen = [NSScreen mainScreen]) {
            const NSRect visible = screen.visibleFrame;
            const NSRect frame_rect = [NSWindow frameRectForContentRect:content_rect styleMask:style];
            const CGFloat chrome_w = frame_rect.size.width - content_rect.size.width;
            const CGFloat chrome_h = frame_rect.size.height - content_rect.size.height;
            const CGFloat max_w = std::max(kMinContentW + chrome_w, visible.size.width - 48.0);
            const CGFloat max_h = std::max(kMinContentH + chrome_h, visible.size.height - 48.0);
            content_rect.size.width = std::min(frame_rect.size.width, max_w) - chrome_w;
            content_rect.size.height = std::min(frame_rect.size.height, max_h) - chrome_h;
        }
        g_window = [[NSWindow alloc] initWithContentRect:content_rect
                                                styleMask:style
                                                  backing:NSBackingStoreBuffered
                                                    defer:NO];
        g_window.title = [NSString stringWithUTF8String:(title ? title : "AudioDrop")];
        g_window.releasedWhenClosed = NO;
        g_window.appearance = aqua;
        // ImGui's OSX backend tracks hover/tooltips/cursor changes through mouse-moved events,
        // which NSWindow does not generate unless asked to.
        g_window.acceptsMouseMovedEvents = YES;
        // Single-window utility: skip AppKit's generic state restoration and remember just the
        // frame (macOS convention: reopen at the size and position last used).
        g_window.restorable = NO;
        g_window.contentMinSize = NSMakeSize(kMinContentW, kMinContentH);
        g_window.delegate = g_delegate;
        static NSString* const kFrameAutosaveName = @"AudioDropMainWindow";
        if (![g_window setFrameUsingName:kFrameAutosaveName]) {
            [g_window center];
        }
        [g_window setFrameAutosaveName:kFrameAutosaveName];
        // A restored frame may come from a larger display or an older layout: enforce the minimum
        // content size and keep the whole frame inside the current screen's visible area.
        if (NSScreen* screen = g_window.screen ?: [NSScreen mainScreen]) {
            const NSRect visible = screen.visibleFrame;
            const NSRect min_frame =
                [NSWindow frameRectForContentRect:NSMakeRect(0, 0, kMinContentW, kMinContentH)
                                        styleMask:style];
            NSRect frame = g_window.frame;
            frame.size.width = std::max(frame.size.width, min_frame.size.width);
            frame.size.height = std::max(frame.size.height, min_frame.size.height);
            frame.size.width = std::min(frame.size.width, visible.size.width);
            frame.size.height = std::min(frame.size.height, visible.size.height);
            frame.origin.x = std::max(visible.origin.x,
                                      std::min(frame.origin.x, visible.origin.x + visible.size.width -
                                                                   frame.size.width));
            frame.origin.y = std::max(visible.origin.y,
                                      std::min(frame.origin.y, visible.origin.y + visible.size.height -
                                                                   frame.size.height));
            if (!NSEqualRects(frame, g_window.frame)) {
                [g_window setFrame:frame display:NO];
            }
        }

        const NSRect view_frame = NSMakeRect(0, 0, content_rect.size.width, content_rect.size.height);
        if (g_use_metal) {
            // Layer-backed view: wantsLayer makes AppKit call makeBackingLayer, which hands back
            // our CAMetalLayer (see ADMainView). The layer stays owned by AppKit, so ImGui's
            // KeyEventResponder subview and resize/backing-scale management keep working.
            ADMainView* metal_view = [[ADMainView alloc] initWithFrame:view_frame];
            metal_view.autoresizingMask = NSViewWidthSizable | NSViewHeightSizable;
            metal_view.wantsLayer = YES;
            CALayer* backing = metal_view.layer;
            if ([backing isKindOfClass:[CAMetalLayer class]]) {
                CAMetalLayer* layer = (CAMetalLayer*)backing;
                layer.device = g_device;
                layer.pixelFormat = MTLPixelFormatBGRA8Unorm;
                layer.framebufferOnly = YES;
                layer.opaque = YES;
                layer.allowsNextDrawableTimeout = YES;
                layer.displaySyncEnabled = YES;
                layer.contentsScale = g_window.backingScaleFactor;
                // Shaders write sRGB-encoded values into a BGRA8Unorm texture; tag the drawable as
                // sRGB so Core Animation maps the colours correctly on wide-gamut (P3) displays.
                CGColorSpaceRef srgb = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
                if (srgb) {
                    layer.colorspace = srgb;
                    CGColorSpaceRelease(srgb);
                }
                g_layer = layer;
                g_view = metal_view;
            } else {
                // AppKit did not hand back a CAMetalLayer: use the OpenGL fallback below rather
                // than refusing to start.
                g_use_metal = false;
                g_device = nil;
                g_queue = nil;
                g_layer = nil;
            }
        }
        if (!g_use_metal) {
            // No usable Metal device/layer (e.g. a VMware / virtual GPU): fall back to OpenGL 3.2
            // Core, which macOS provides through the Apple Software Renderer even without Metal.
            NSOpenGLPixelFormat* pf = create_gl_pixel_format();
            if (!pf) {
                err = "neither Metal nor OpenGL 3.2 is available on this Mac";
                return false;
            }
            ADGLView* gl_view = [[ADGLView alloc] initWithFrame:view_frame
                                                    pixelFormat:pf];
            gl_view.autoresizingMask = NSViewWidthSizable | NSViewHeightSizable;
            gl_view.wantsBestResolutionOpenGLSurface = YES;
            g_gl_context = gl_view.openGLContext;
            if (!g_gl_context) {
                err = "could not create an OpenGL 3.2 context";
                return false;
            }
            [g_gl_context makeCurrentContext];
            // Sync buffer swaps to the display refresh (same as ImGui's apple_opengl3 example);
            // on a software renderer this also keeps the manual draw loop from spinning flat out.
            GLint swap_interval = 1;
            [g_gl_context setValues:&swap_interval forParameter:NSOpenGLContextParameterSwapInterval];
            g_view = gl_view;
        }
        g_window.contentView = g_view;
        [g_window makeFirstResponder:g_view];
        [g_window makeKeyAndOrderFront:nil];
        activate_app();
        return true;
    }
}

bool init_imgui()
{
    @autoreleasepool {
        if (!g_view) {
            return false;
        }
        if (g_use_metal) {
            if (!g_device) {
                return false;
            }
            if (!ImGui_ImplOSX_Init(g_view)) {
                return false;
            }
            if (!ImGui_ImplMetal_Init(g_device)) {
                ImGui_ImplOSX_Shutdown();
                return false;
            }
            g_imgui_ready = true;
            return true;
        }
        if (!g_gl_context) {
            return false;
        }
        [g_gl_context makeCurrentContext];
        if (!ImGui_ImplOSX_Init(g_view)) {
            return false;
        }
        if (!ImGui_ImplOpenGL3_Init("#version 150")) {
            ImGui_ImplOSX_Shutdown();
            return false;
        }
        g_imgui_ready = true;
        return true;
    }
}

void poll(bool* should_quit, bool* window_hidden)
{
    @autoreleasepool {
        for (;;) {
            NSEvent* ev = [NSApp nextEventMatchingMask:NSEventMaskAny
                                              untilDate:[NSDate distantPast]
                                                 inMode:NSDefaultRunLoopMode
                                                dequeue:YES];
            if (!ev) {
                break;
            }
            [NSApp sendEvent:ev];
        }
        if (should_quit) {
            if ((g_delegate && [g_delegate shouldQuit]) || g_signal_quit != 0) {
                *should_quit = true;
            }
        }
        if (window_hidden) {
            bool hidden = true;
            if (g_window && g_window.isVisible && !g_window.isMiniaturized &&
                (g_window.occlusionState & NSWindowOcclusionStateVisible) != 0) {
                hidden = false;
            }
            *window_hidden = hidden;
        }
    }
}

bool begin_frame()
{
    @autoreleasepool {
        if (!g_window || !g_view) {
            return false;
        }
        if (!g_window.isVisible || g_window.isMiniaturized ||
            (g_window.occlusionState & NSWindowOcclusionStateVisible) == 0) {
            return false;
        }
        const NSRect bounds = g_view.bounds;
        if (bounds.size.width < 1.0 || bounds.size.height < 1.0) {
            return false;
        }
        if (!g_use_metal) {
            if (!g_gl_context) {
                return false;
            }
            [g_gl_context makeCurrentContext];
            [g_gl_context update];
            ImGui_ImplOSX_NewFrame(g_view);
            ImGui_ImplOpenGL3_NewFrame();
            return true;
        }
        if (!g_layer || !g_queue || !g_device) {
            return false;
        }
        // Backing-pixel drawable size: convertSizeToBacking follows the window as it moves between
        // Retina and non-Retina displays (window.backingScaleFactor changes there too).
        const NSSize backing = [g_view convertSizeToBacking:bounds.size];
        const CGSize drawable_size = CGSizeMake(std::max<CGFloat>(1.0, (CGFloat)std::round(backing.width)),
                                                std::max<CGFloat>(1.0, (CGFloat)std::round(backing.height)));
        const CGFloat scale = g_window.backingScaleFactor;
        if (g_layer.contentsScale != scale) {
            g_layer.contentsScale = scale;
        }
        if (!CGSizeEqualToSize(g_layer.drawableSize, drawable_size)) {
            g_layer.drawableSize = drawable_size;
        }
        id<CAMetalDrawable> drawable = [g_layer nextDrawable];
        if (!drawable) {
            return false;
        }
        MTLRenderPassDescriptor* pass = [MTLRenderPassDescriptor renderPassDescriptor];
        pass.colorAttachments[0].texture = drawable.texture;
        pass.colorAttachments[0].loadAction = MTLLoadActionClear;
        pass.colorAttachments[0].storeAction = MTLStoreActionStore;
        pass.colorAttachments[0].clearColor = MTLClearColorMake(g_clear_color[0], g_clear_color[1],
                                                                g_clear_color[2], 1.0);
        g_drawable = drawable;
        g_pass = pass;
        // Renderer backend first (it reads the pass descriptor), then the platform backend (which
        // sets io.DisplaySize / DisplayFramebufferScale from the view), same order as the
        // upstream imgui_impl_glfw_metal example.
        ImGui_ImplMetal_NewFrame(pass);
        ImGui_ImplOSX_NewFrame(g_view);
        return true;
    }
}

void end_frame()
{
    @autoreleasepool {
        if (!g_use_metal) {
            if (!g_gl_context) {
                return;
            }
            [g_gl_context makeCurrentContext];
            ImDrawData* draw_data = ImGui::GetDrawData();
            if (!draw_data) {
                return;
            }
            const NSRect backing = [g_view convertRectToBacking:g_view.bounds];
            glViewport(0, 0, (GLsizei)backing.size.width, (GLsizei)backing.size.height);
            glClearColor(g_clear_color[0], g_clear_color[1], g_clear_color[2], 1.0f);
            glClear(GL_COLOR_BUFFER_BIT);
            ImGui_ImplOpenGL3_RenderDrawData(draw_data);
            [g_gl_context flushBuffer];
            return;
        }
        if (!g_drawable || !g_pass || !g_queue) {
            g_drawable = nil;
            g_pass = nil;
            return;
        }
        ImDrawData* draw_data = ImGui::GetDrawData();
        if (!draw_data) {
            g_drawable = nil;
            g_pass = nil;
            return;
        }
        id<MTLCommandBuffer> cmd = [g_queue commandBuffer];
        MTLRenderPassDescriptor* pass = g_pass;
        id<MTLRenderCommandEncoder> enc = [cmd renderCommandEncoderWithDescriptor:pass];
        if (enc) {
            ImGui_ImplMetal_RenderDrawData(draw_data, cmd, enc);
            [enc endEncoding];
        }
        [cmd presentDrawable:g_drawable];
        [cmd commit];
        g_drawable = nil;
        g_pass = nil;
    }
}

void shutdown()
{
    @autoreleasepool {
        if (g_imgui_ready) {
            if (g_use_metal) {
                ImGui_ImplMetal_Shutdown();
                ImGui_ImplOSX_Shutdown();
            } else {
                if (g_gl_context) {
                    [g_gl_context makeCurrentContext];
                }
                ImGui_ImplOpenGL3_Shutdown();
                ImGui_ImplOSX_Shutdown();
                [NSOpenGLContext clearCurrentContext];
            }
            g_imgui_ready = false;
        }
        g_drawable = nil;
        g_pass = nil;
        if (g_window) {
            g_window.delegate = nil;
            [g_window orderOut:nil];
        }
        g_window = nil;
        g_view = nil;
        g_layer = nil;
        g_gl_context = nil;
        g_queue = nil;
        g_device = nil;
        g_delegate = nil;
        g_termination_handler = nullptr;
    }
}

void set_termination_handler(std::function<void()> handler)
{
    g_termination_handler = std::move(handler);
}

void idle_wait(int ms)
{
    std::this_thread::sleep_for(std::chrono::milliseconds(ms > 0 ? ms : 1));
}

void set_clear_color(float r, float g, float b)
{
    g_clear_color[0] = r;
    g_clear_color[1] = g;
    g_clear_color[2] = b;
}

void set_close_to_background(bool enabled)
{
    g_close_to_background = enabled;
}

std::string config_dir()
{
    @autoreleasepool {
        NSFileManager* fm = [NSFileManager defaultManager];
        NSURL* url = [fm URLForDirectory:NSApplicationSupportDirectory
                                inDomain:NSUserDomainMask
                       appropriateForURL:nil
                                  create:YES
                                   error:nil];
        // URLForDirectory can fail on a broken home directory; fall back to the conventional path
        // instead of silently writing settings next to the current working directory.
        NSString* base = url ? [url path]
                             : [[NSHomeDirectory() stringByAppendingPathComponent:@"Library"]
                                   stringByAppendingPathComponent:@"Application Support"];
        if (!base) {
            return ".";
        }
        NSString* dir = [base stringByAppendingPathComponent:@"AudioDrop"];
        if (![fm fileExistsAtPath:dir]) {
            [fm createDirectoryAtPath:dir withIntermediateDirectories:YES attributes:nil error:nil];
        }
        const char* p = dir.UTF8String;
        return p ? std::string(p) : std::string(".");
    }
}

/** Index of the face named `postscript_name` inside a .ttc/.ttf at `url` (0 if not found). */
static int font_face_index(NSURL* url, NSString* postscript_name)
{
    if (!url || !postscript_name) {
        return 0;
    }
    CFArrayRef descs = CTFontManagerCreateFontDescriptorsFromURL((__bridge CFURLRef)url);
    if (!descs) {
        return 0;
    }
    int found = 0;
    const CFIndex count = CFArrayGetCount(descs);
    for (CFIndex i = 0; i < count; i++) {
        CTFontDescriptorRef desc = (CTFontDescriptorRef)CFArrayGetValueAtIndex(descs, i);
        CFTypeRef attr = CTFontDescriptorCopyAttribute(desc, kCTFontNameAttribute);
        if (!attr) {
            continue;
        }
        NSString* desc_name = (__bridge NSString*)attr;
        const bool match = [desc_name caseInsensitiveCompare:postscript_name] == NSOrderedSame;
        CFRelease(attr);
        if (match) {
            found = (int)i;
            break;
        }
    }
    CFRelease(descs);
    return found;
}

static UiFont font_for_name(NSString* name)
{
    UiFont out;
    CTFontRef font = CTFontCreateWithName((__bridge CFStringRef)name, 12.0, NULL);
    if (!font) {
        return out;
    }
    CFStringRef ps_ref = CTFontCopyPostScriptName(font);
    CFTypeRef attr = CTFontCopyAttribute(font, kCTFontURLAttribute);
    CFRelease(font);
    if (!attr) {
        if (ps_ref) {
            CFRelease(ps_ref);
        }
        return out;
    }
    NSURL* url = (__bridge NSURL*)attr;
    NSString* path = [url path];
    if (path && [[NSFileManager defaultManager] fileExistsAtPath:path] && path.UTF8String) {
        out.path = path.UTF8String;
        if (ps_ref) {
            out.face_index = font_face_index(url, (__bridge NSString*)ps_ref);
        }
    }
    if (ps_ref) {
        CFRelease(ps_ref);
    }
    CFRelease(attr);
    return out;
}

UiFont resolve_ui_font()
{
    @autoreleasepool {
        // Ask CoreText for the actual font file and face: the PingFang / Hiragino file names and
        // locations changed across macOS releases, and the .ttc collections hold several regional
        // faces (face 0 of PingFang.ttc is Hong Kong, not Simplified Chinese).
        NSArray<NSString*>* names = @[
            @"PingFangSC-Regular", @"PingFangSC-Medium", @"HiraginoSansGB-W3", @"STHeitiSC-Medium",
            @"STHeitiSC-Light"
        ];
        for (NSString* name in names) {
            UiFont f = font_for_name(name);
            if (!f.path.empty()) {
                return f;
            }
        }
        struct PathFace {
            const char* path;
            int face;
        };
        static const PathFace paths[] = {
            { "/System/Library/Fonts/PingFang.ttc", 3 },
            { "/System/Library/Fonts/Hiragino Sans GB.ttc", 0 },
            { "/System/Library/Fonts/STHeiti Medium.ttc", 1 },
            { "/System/Library/Fonts/STHeiti Light.ttc", 1 },
            { "/System/Library/Fonts/Supplemental/Songti.ttc", 0 },
            { "/System/Library/Fonts/Supplemental/Arial Unicode.ttf", 0 },
            { "/Library/Fonts/Arial Unicode.ttf", 0 },
        };
        NSFileManager* fm = [NSFileManager defaultManager];
        for (const PathFace& pf : paths) {
            NSString* p = [NSString stringWithUTF8String:pf.path];
            if (p && [fm fileExistsAtPath:p]) {
                UiFont out;
                out.path = pf.path;
                out.face_index = pf.face;
                return out;
            }
        }
        return {};
    }
}

void open_path(const std::string& path)
{
    @autoreleasepool {
        if (path.empty()) {
            return;
        }
        NSURL* url = [NSURL fileURLWithPath:[NSString stringWithUTF8String:path.c_str()]];
        if (url) {
            [[NSWorkspace sharedWorkspace] openURL:url];
        }
    }
}

void open_url(const std::string& url_string)
{
    @autoreleasepool {
        if (url_string.empty()) {
            return;
        }
        NSURL* url = [NSURL URLWithString:[NSString stringWithUTF8String:url_string.c_str()]];
        if (url) {
            [[NSWorkspace sharedWorkspace] openURL:url];
        }
    }
}

void open_sound_settings()
{
    @autoreleasepool {
        NSWorkspace* ws = [NSWorkspace sharedWorkspace];
        // Ventura (13) moved System Preferences to System Settings and renamed the Sound pane's
        // extension identifier; Monterey and older still use the legacy preference pane id.
        NSURL* primary = nil;
        NSURL* fallback = nil;
        if (@available(macOS 13.0, *)) {
            primary = [NSURL URLWithString:@"x-apple.systempreferences:com.apple.Sound-Settings.extension"];
            fallback = [NSURL URLWithString:@"x-apple.systempreferences:com.apple.preference.sound"];
        } else {
            primary = [NSURL URLWithString:@"x-apple.systempreferences:com.apple.preference.sound"];
            fallback = [NSURL URLWithString:@"x-apple.systempreferences:com.apple.Sound-Settings.extension"];
        }
        if (primary && [ws openURL:primary]) {
            return;
        }
        if (fallback) {
            [ws openURL:fallback];
        }
    }
}

} // namespace platform_mac

#endif // __APPLE__
