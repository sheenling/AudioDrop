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
#include <string>
#include <thread>

// ---------------------------------------------------------------- view / delegate

/** Plain layer-backed view: AppKit never draws into it, the Metal layer is presented directly. */
@interface ADMainView : NSView
@end

@implementation ADMainView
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
static float g_clear_color[3] = { 0.976f, 0.996f, 1.0f };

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
        [g_window makeKeyAndOrderFront:nil];
    }
    [NSApp activateIgnoringOtherApps:YES];
    return YES;
}

- (NSApplicationTerminateReply)applicationShouldTerminate:(NSApplication*)sender
{
    (void)sender;
    // Cmd+Q / Dock "Quit" must run the normal shutdown path in main.cpp (stop server, save config).
    self.shouldQuit = YES;
    return NSTerminateCancel;
}

@end

namespace platform_mac {

bool init(int width, int height, const char* title, std::string& err)
{
    @autoreleasepool {
        NSApplication* app = [NSApplication sharedApplication];
        [app setActivationPolicy:NSApplicationActivationPolicyRegular];

        // Single instance: two copies would fight over the TCP/UDP ports. Bring the existing one
        // forward and let the caller exit quietly (err stays empty).
        NSString* bundle_id = [[NSBundle mainBundle] bundleIdentifier];
        if (bundle_id) {
            const pid_t self_pid = [NSRunningApplication currentApplication].processIdentifier;
            for (NSRunningApplication* other in
                 [NSRunningApplication runningApplicationsWithBundleIdentifier:bundle_id]) {
                if (other.processIdentifier != self_pid && !other.terminated) {
                    [other activateWithOptions:NSApplicationActivateIgnoringOtherApps];
                    return false;
                }
            }
        }

        g_delegate = [[ADAppDelegate alloc] init];
        app.delegate = g_delegate;

        // Minimal main menu: without one Cmd+Q / Cmd+H do nothing in a hand-built app.
        NSMenu* menubar = [[NSMenu alloc] init];
        NSMenuItem* app_item = [[NSMenuItem alloc] init];
        [menubar addItem:app_item];
        NSMenu* app_menu = [[NSMenu alloc] initWithTitle:@"AudioDrop"];
        [app_menu addItemWithTitle:@"About AudioDrop"
                            action:@selector(orderFrontStandardAboutPanel:)
                     keyEquivalent:@""];
        [app_menu addItem:[NSMenuItem separatorItem]];
        [app_menu addItemWithTitle:@"Hide AudioDrop" action:@selector(hide:) keyEquivalent:@"h"];
        [app_menu addItem:[NSMenuItem separatorItem]];
        [app_menu addItemWithTitle:@"Quit AudioDrop" action:@selector(terminate:) keyEquivalent:@"q"];
        app_item.submenu = app_menu;
        app.mainMenu = menubar;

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

        // Minimum content size: below ~880x560 pt the source chips and card rows get cramped.
        static const CGFloat kMinContentW = 880.0;
        static const CGFloat kMinContentH = 560.0;
        NSWindowStyleMask style = NSWindowStyleMaskTitled | NSWindowStyleMaskClosable |
                                  NSWindowStyleMaskMiniaturizable | NSWindowStyleMaskResizable;
        NSRect content_rect = NSMakeRect(0, 0, width, height);
        // Keep the default window inside the screen's visible frame (the caller asks for
        // 1030x650 pt, which fits a 1280x800 display; smaller screens get a slightly smaller
        // window instead of one that hangs under the Dock or off the right edge).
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
            g_view = [[ADMainView alloc] initWithFrame:view_frame];
            g_view.autoresizingMask = NSViewWidthSizable | NSViewHeightSizable;
            g_view.wantsLayer = YES;
            g_layer = [CAMetalLayer layer];
            g_layer.device = g_device;
            g_layer.pixelFormat = MTLPixelFormatBGRA8Unorm;
            g_layer.framebufferOnly = YES;
            g_layer.contentsScale = g_window.backingScaleFactor;
            g_layer.allowsNextDrawableTimeout = YES;
            g_layer.displaySyncEnabled = YES;
            g_view.layer = g_layer;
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
        [app activateIgnoringOtherApps:YES];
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
        if (g_delegate && [g_delegate shouldQuit] && should_quit) {
            *should_quit = true;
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
        const CGFloat scale = g_window.backingScaleFactor;
        g_layer.contentsScale = scale;
        const CGSize drawable_size = CGSizeMake(bounds.size.width * scale, bounds.size.height * scale);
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
    }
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
        if (!url) {
            return ".";
        }
        NSString* dir = [[url path] stringByAppendingPathComponent:@"AudioDrop"];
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
        NSURL* modern = [NSURL URLWithString:@"x-apple.systempreferences:com.apple.Sound-Settings.extension"];
        if (!modern || ![ws openURL:modern]) {
            NSURL* legacy = [NSURL URLWithString:@"x-apple.systempreferences:com.apple.preference.sound"];
            if (legacy) {
                [ws openURL:legacy];
            }
        }
    }
}

} // namespace platform_mac

#endif // __APPLE__
