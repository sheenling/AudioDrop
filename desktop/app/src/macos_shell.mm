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
#include <chrono>
#include <cmath>
#include <csignal>
#include <functional>
#include <string>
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

static bool handoff_to_running_instance_impl()
{
    // Single instance: two copies would fight over the TCP/UDP ports. Hand off to LaunchServices,
    // which sends the running copy a reopen request (showing a window that was hidden with "keep
    // running in the background") and brings it to the front; the caller then exits quietly.
    NSString* bundle_id = [[NSBundle mainBundle] bundleIdentifier];
    if (!bundle_id) {
        return false;
    }
    const pid_t self_pid = getpid();
    for (NSRunningApplication* other in
         [NSRunningApplication runningApplicationsWithBundleIdentifier:bundle_id]) {
        if (other.processIdentifier != self_pid && !other.terminated) {
            // Target the running copy's own bundle, not ours: the two launches may come from
            // different paths (e.g. Applications and a mounted DMG) with the same bundle id.
            NSURL* bundle_url = other.bundleURL;
            if (bundle_url) {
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
            } else {
                [other activateWithOptions:NSApplicationActivateAllWindows];
            }
            return true;
        }
    }
    return false;
}

bool handoff_to_running_instance()
{
    @autoreleasepool {
        return handoff_to_running_instance_impl();
    }
}

bool init(int width, int height, const char* title, std::string& err)
{
    @autoreleasepool {
        // Also checked at the top of main() before the log is opened; repeated here so init() never
        // registers a second Dock tile or window if another copy appeared in between.
        if (handoff_to_running_instance_impl()) {
            return false;
        }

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
        // Cmd+W / Cmd+M to NSWindow's own actions.
        NSMenu* menubar = [[NSMenu alloc] init];
        NSMenuItem* app_item = [[NSMenuItem alloc] init];
        [menubar addItem:app_item];
        NSMenu* app_menu = [[NSMenu alloc] initWithTitle:@"AudioDrop"];
        [app_menu addItemWithTitle:@"About AudioDrop"
                            action:@selector(orderFrontStandardAboutPanel:)
                     keyEquivalent:@""];
        [app_menu addItem:[NSMenuItem separatorItem]];
        [app_menu addItemWithTitle:@"Hide AudioDrop" action:@selector(hide:) keyEquivalent:@"h"];
        NSMenuItem* hide_others = [app_menu addItemWithTitle:@"Hide Others"
                                                      action:@selector(hideOtherApplications:)
                                               keyEquivalent:@"h"];
        hide_others.keyEquivalentModifierMask =
            NSEventModifierFlagCommand | NSEventModifierFlagOption;
        [app_menu addItemWithTitle:@"Show All" action:@selector(unhideAllApplications:) keyEquivalent:@""];
        [app_menu addItem:[NSMenuItem separatorItem]];
        [app_menu addItemWithTitle:@"Quit AudioDrop" action:@selector(terminate:) keyEquivalent:@"q"];
        app_item.submenu = app_menu;

        NSMenuItem* window_item = [[NSMenuItem alloc] init];
        [menubar addItem:window_item];
        NSMenu* window_menu = [[NSMenu alloc] initWithTitle:@"Window"];
        [window_menu addItemWithTitle:@"Close" action:@selector(performClose:) keyEquivalent:@"w"];
        [window_menu addItemWithTitle:@"Minimize" action:@selector(performMiniaturize:) keyEquivalent:@"m"];
        [window_menu addItemWithTitle:@"Zoom" action:@selector(performZoom:) keyEquivalent:@""];
        [window_menu addItem:[NSMenuItem separatorItem]];
        [window_menu addItemWithTitle:@"Bring All to Front"
                               action:@selector(arrangeInFront:)
                        keyEquivalent:@""];
        window_item.submenu = window_menu;
        app.mainMenu = menubar;
        app.windowsMenu = window_menu;

        [app finishLaunching];

        g_device = MTLCreateSystemDefaultDevice();
        g_use_metal = g_device != nil;
        if (g_use_metal) {
            g_queue = [g_device newCommandQueue];
            if (!g_queue) {
                err = "could not create a Metal command queue";
                return false;
            }
        }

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

        const NSRect view_frame = NSMakeRect(0, 0, content_rect.size.width, content_rect.size.height);
        if (g_use_metal) {
            // Layer-backed view: wantsLayer makes AppKit call makeBackingLayer, which hands back
            // our CAMetalLayer (see ADMainView). The layer stays owned by AppKit, so ImGui's
            // KeyEventResponder subview and resize/backing-scale management keep working.
            ADMainView* metal_view = [[ADMainView alloc] initWithFrame:view_frame];
            metal_view.autoresizingMask = NSViewWidthSizable | NSViewHeightSizable;
            metal_view.wantsLayer = YES;
            CALayer* backing = metal_view.layer;
            if (![backing isKindOfClass:[CAMetalLayer class]]) {
                err = "could not create a Metal layer";
                return false;
            }
            CAMetalLayer* layer = (CAMetalLayer*)backing;
            layer.device = g_device;
            layer.pixelFormat = MTLPixelFormatBGRA8Unorm;
            layer.framebufferOnly = YES;
            layer.opaque = YES;
            layer.allowsNextDrawableTimeout = YES;
            layer.displaySyncEnabled = YES;
            layer.contentsScale = g_window.backingScaleFactor;
            // Shaders write sRGB-encoded values into a BGRA8Unorm texture; tag the drawable as sRGB
            // so Core Animation maps the colours correctly on wide-gamut (P3) displays.
            CGColorSpaceRef srgb = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
            if (srgb) {
                layer.colorspace = srgb;
                CGColorSpaceRelease(srgb);
            }
            g_layer = layer;
            g_view = metal_view;
        } else {
            // No Metal device (e.g. a VMware / virtual GPU): fall back to OpenGL 3.2 Core, which
            // macOS provides through the Apple Software Renderer even without a Metal GPU.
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

static std::string font_file_for_name(NSString* name)
{
    CTFontRef font = CTFontCreateWithName((__bridge CFStringRef)name, 12.0, NULL);
    if (!font) {
        return {};
    }
    CFTypeRef attr = CTFontCopyAttribute(font, kCTFontURLAttribute);
    CFRelease(font);
    if (!attr) {
        return {};
    }
    CFURLRef url = (CFURLRef)attr;
    NSString* path = [(__bridge NSURL*)url path];
    std::string out;
    if (path && [[NSFileManager defaultManager] fileExistsAtPath:path] && path.UTF8String) {
        out = path.UTF8String;
    }
    CFRelease(url);
    return out;
}

std::string resolve_ui_font()
{
    @autoreleasepool {
        // Ask CoreText for the actual font file: the PingFang / Hiragino file names and locations
        // changed across macOS releases, PostScript names did not.
        NSArray<NSString*>* names = @[
            @"PingFangSC-Regular", @"PingFangSC-Medium", @"HiraginoSansGB-W3", @"STHeitiSC-Medium",
            @"STHeitiSC-Light"
        ];
        for (NSString* name in names) {
            std::string p = font_file_for_name(name);
            if (!p.empty()) {
                return p;
            }
        }
        NSArray<NSString*>* paths = @[
            @"/System/Library/Fonts/PingFang.ttc",
            @"/System/Library/Fonts/Hiragino Sans GB.ttc",
            @"/System/Library/Fonts/STHeiti Medium.ttc",
            @"/System/Library/Fonts/STHeiti Light.ttc",
            @"/System/Library/Fonts/Supplemental/Songti.ttc",
            @"/System/Library/Fonts/Supplemental/Arial Unicode.ttf",
            @"/Library/Fonts/Arial Unicode.ttf"
        ];
        NSFileManager* fm = [NSFileManager defaultManager];
        for (NSString* p in paths) {
            if ([fm fileExistsAtPath:p] && p.UTF8String) {
                return std::string(p.UTF8String);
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
