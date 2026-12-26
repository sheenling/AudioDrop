cmake_minimum_required(VERSION 3.20.0)

# macOS deployment target: 12.0 (Monterey). System audio capture (ScreenCaptureKit audio) needs
# 13.0+ and is guarded at runtime; microphone capture, uplink playback and the UI work on 12.0.
if(APPLE AND NOT CMAKE_OSX_DEPLOYMENT_TARGET)
    set(CMAKE_OSX_DEPLOYMENT_TARGET "12.0" CACHE STRING "Minimum macOS version" FORCE)
endif()

project(audiodrop VERSION 0.3.0 LANGUAGES CXX)

if(APPLE)
    enable_language(OBJCXX)
else()
    enable_language(RC)
endif()

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

find_package(Protobuf CONFIG REQUIRED)
find_package(OpenSSL REQUIRED)
find_package(asio CONFIG REQUIRED)
find_package(spdlog CONFIG REQUIRED)
find_package(fmt CONFIG REQUIRED)
find_package(imgui CONFIG REQUIRED)
find_package(Opus CONFIG REQUIRED)
find_package(Threads REQUIRED)
find_path(SOXR_INCLUDE_DIR NAMES soxr.h REQUIRED)
find_library(SOXR_LIBRARY NAMES soxr REQUIRED)

protobuf_generate_cpp(PROTO_SRCS PROTO_HDRS ../../protos/client.proto)
protobuf_generate_cpp(RELAY_PROTO_SRCS RELAY_PROTO_HDRS ../../protos/relay.proto)

set(CORE_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../core/src)

if(APPLE)
    # Bundle the macOS app icon and licence/notice texts into Contents/Resources;
    # Info.plist points at the icon via CFBundleIconFile. The licence texts live
    # under desktop/macos/bundle/ and are also shipped in the DMG.
    set(AD_MACOS_BUNDLE_RESOURCES
        AppIcon.icns
        ../macos/bundle/LICENSE.txt
        ../macos/bundle/NOTICE.txt
        ../macos/bundle/THIRD-PARTY-NOTICES.txt
    )
    add_executable(audiodrop MACOSX_BUNDLE
        src/main.cpp
        src/macos_shell.mm
        ${AD_MACOS_BUNDLE_RESOURCES}
        ${CORE_DIR}/audio_manager.cpp
        ${CORE_DIR}/network_manager.cpp
        ${CORE_DIR}/render_manager.cpp
        ${CORE_DIR}/pcm_v2.cpp
        ${CORE_DIR}/opus_codec.cpp
        ${CORE_DIR}/uplink_jitter.cpp
        ${CORE_DIR}/relay_client.cpp
        ${CORE_DIR}/relay_mixer.cpp
        ${CORE_DIR}/direct_peer.cpp
        ${CORE_DIR}/macos/audio_manager_impl.mm
        ${CORE_DIR}/macos/render_manager_impl.mm
        ${PROTO_SRCS}
        ${RELAY_PROTO_SRCS}
    )

    # Our own Objective-C++ (AppKit / ScreenCaptureKit / AUHAL) is ARC-managed. The imgui
    # backends come from the vcpkg imgui port (osx-binding + metal-binding) which compiles them
    # with its own flags.
    set_source_files_properties(${AD_MACOS_BUNDLE_RESOURCES} PROPERTIES MACOSX_PACKAGE_LOCATION "Resources")
    set_source_files_properties(
        src/macos_shell.mm
        ${CORE_DIR}/macos/audio_manager_impl.mm
        ${CORE_DIR}/macos/render_manager_impl.mm
        PROPERTIES COMPILE_OPTIONS "-fobjc-arc"
    )
    target_compile_definitions(audiodrop PRIVATE GL_SILENCE_DEPRECATION)

    target_include_directories(audiodrop PRIVATE
        ${CORE_DIR}
        ${CMAKE_CURRENT_SOURCE_DIR}/../core
        ${CMAKE_CURRENT_BINARY_DIR}
        ${SOXR_INCLUDE_DIR}
    )

    # ScreenCaptureKit (system audio capture, macOS 13+) only exists in the macOS 13+ SDK.
    # audio_manager_impl.mm guards the same header with __has_include; link the framework
    # conditionally so the app still builds with the macOS 12 SDK (microphone capture only).
    find_library(AD_SCREEN_CAPTURE_KIT_FRAMEWORK ScreenCaptureKit)
    set(AD_MACOS_FRAMEWORKS
        "-framework Cocoa"
        "-framework Metal"
        "-framework QuartzCore"
        "-framework GameController"
        "-framework CoreAudio"
        "-framework AudioToolbox"
        "-framework AudioUnit"
        "-framework CoreFoundation"
        "-framework CoreMedia"
        "-framework CoreText"
        "-framework AVFoundation"
        "-framework OpenGL"
    )
    if(AD_SCREEN_CAPTURE_KIT_FRAMEWORK)
        list(APPEND AD_MACOS_FRAMEWORKS "-framework ScreenCaptureKit")
    else()
        message(STATUS "ScreenCaptureKit not found in the active SDK: building microphone-only capture")
    endif()

    target_link_libraries(audiodrop PRIVATE
        Opus::opus
        ${SOXR_LIBRARY}
        asio::asio
        OpenSSL::SSL
        OpenSSL::Crypto
        spdlog::spdlog_header_only
        protobuf::libprotobuf
        imgui::imgui
        fmt::fmt
        Threads::Threads
        ${AD_MACOS_FRAMEWORKS}
    )

    set_target_properties(audiodrop PROPERTIES
        OUTPUT_NAME "AudioDrop"
        MACOSX_BUNDLE_BUNDLE_NAME "AudioDrop"
        MACOSX_BUNDLE_GUI_IDENTIFIER "io.github.sheenling.AudioDrop"
        MACOSX_BUNDLE_BUNDLE_VERSION "${PROJECT_VERSION}"
        MACOSX_BUNDLE_SHORT_VERSION_STRING "${PROJECT_VERSION}"
        MACOSX_BUNDLE_ICON_FILE "AppIcon"
        MACOSX_BUNDLE_INFO_STRING "AudioDrop ${PROJECT_VERSION}"
        MACOSX_BUNDLE_COPYRIGHT "Copyright 2026 the AudioDrop authors"
        MACOSX_BUNDLE_INFO_PLIST "${CMAKE_CURRENT_SOURCE_DIR}/Info.plist.in"
    )
else()
    find_package(wil CONFIG REQUIRED)

    add_executable(audiodrop WIN32
        src/main.cpp
        app.rc
        ${CORE_DIR}/audio_manager.cpp
        ${CORE_DIR}/network_manager.cpp
        ${CORE_DIR}/render_manager.cpp
        ${CORE_DIR}/pcm_v2.cpp
        ${CORE_DIR}/opus_codec.cpp
        ${CORE_DIR}/uplink_jitter.cpp
        ${CORE_DIR}/relay_client.cpp
        ${CORE_DIR}/relay_mixer.cpp
        ${CORE_DIR}/direct_peer.cpp
        ${CORE_DIR}/win32/audio_manager_impl.cpp
        ${CORE_DIR}/win32/render_manager_impl.cpp
        ${PROTO_SRCS}
        ${RELAY_PROTO_SRCS}
    )

    target_include_directories(audiodrop PRIVATE
        ${CORE_DIR}
        ${CMAKE_CURRENT_SOURCE_DIR}/../core
        ${CMAKE_CURRENT_BINARY_DIR}
        ${SOXR_INCLUDE_DIR}
    )

    target_compile_definitions(audiodrop PRIVATE
        _UNICODE UNICODE WIN32_LEAN_AND_MEAN NOMINMAX SPDLOG_WCHAR_FILENAMES
    )

    target_link_libraries(audiodrop PRIVATE
        Opus::opus
        ${SOXR_LIBRARY}
        asio::asio
        OpenSSL::SSL
        OpenSSL::Crypto
        spdlog::spdlog_header_only
        protobuf::libprotobuf
        imgui::imgui
        WIL::WIL
        fmt::fmt
        d3d11 dxgi dwmapi shell32 ole32 oleaut32 propsys uuid
        iphlpapi ws2_32 mswsock winmm avrt
    )
endif()

# Optional unit tests (desktop/tests/pcm_v2_test.cpp). Not installed; build with `--target pcm_v2_test`.
if(EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/../tests/pcm_v2_test.cpp")
    add_executable(pcm_v2_test
        ../tests/pcm_v2_test.cpp
        ${CORE_DIR}/pcm_v2.cpp
        ${CORE_DIR}/opus_codec.cpp
        ${CORE_DIR}/uplink_jitter.cpp
    )
    target_include_directories(pcm_v2_test PRIVATE ${CORE_DIR} ${SOXR_INCLUDE_DIR})
    if(APPLE)
        target_link_libraries(pcm_v2_test PRIVATE Opus::opus ${SOXR_LIBRARY} spdlog::spdlog_header_only fmt::fmt Threads::Threads)
    else()
        target_compile_definitions(pcm_v2_test PRIVATE _UNICODE UNICODE WIN32_LEAN_AND_MEAN NOMINMAX)
        target_link_libraries(pcm_v2_test PRIVATE Opus::opus ${SOXR_LIBRARY} spdlog::spdlog_header_only fmt::fmt winmm)
    endif()
endif()

# Relay framing / invite helpers test (desktop/tests/relay_frame_test.cpp). No sockets are opened.
if(EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/../tests/relay_frame_test.cpp")
    add_executable(relay_frame_test
        ../tests/relay_frame_test.cpp
        ${CORE_DIR}/relay_client.cpp
        ${CORE_DIR}/pcm_v2.cpp
        ${CORE_DIR}/opus_codec.cpp
        ${RELAY_PROTO_SRCS}
    )
    target_include_directories(relay_frame_test PRIVATE
        ${CORE_DIR}
        ${CMAKE_CURRENT_SOURCE_DIR}/../core
        ${CMAKE_CURRENT_BINARY_DIR}
        ${SOXR_INCLUDE_DIR}
    )
    target_link_libraries(relay_frame_test PRIVATE
        OpenSSL::SSL
        OpenSSL::Crypto
        protobuf::libprotobuf
        Opus::opus
        ${SOXR_LIBRARY}
        asio::asio
        spdlog::spdlog_header_only
        fmt::fmt
        Threads::Threads
    )
    if(NOT APPLE)
        target_compile_definitions(relay_frame_test PRIVATE _UNICODE UNICODE WIN32_LEAN_AND_MEAN NOMINMAX)
        target_link_libraries(relay_frame_test PRIVATE ws2_32 mswsock)
    endif()
endif()

# Loopback TLS session test (desktop/tests/relay_loopback_test.cpp): a minimal OpenSSL ARP/1
# server on 127.0.0.1 drives the real relay_client end to end, including negative CA/IP checks.
if(EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/../tests/relay_loopback_test.cpp")
    add_executable(relay_loopback_test
        ../tests/relay_loopback_test.cpp
        ${CORE_DIR}/relay_client.cpp
        ${CORE_DIR}/pcm_v2.cpp
        ${CORE_DIR}/opus_codec.cpp
        ${RELAY_PROTO_SRCS}
    )
    target_include_directories(relay_loopback_test PRIVATE
        ${CORE_DIR}
        ${CMAKE_CURRENT_SOURCE_DIR}/../core
        ${CMAKE_CURRENT_BINARY_DIR}
        ${SOXR_INCLUDE_DIR}
    )
    target_link_libraries(relay_loopback_test PRIVATE
        OpenSSL::SSL
        OpenSSL::Crypto
        protobuf::libprotobuf
        Opus::opus
        ${SOXR_LIBRARY}
        asio::asio
        spdlog::spdlog_header_only
        fmt::fmt
        Threads::Threads
    )
    if(NOT APPLE)
        target_compile_definitions(relay_loopback_test PRIVATE _UNICODE UNICODE WIN32_LEAN_AND_MEAN NOMINMAX)
        target_link_libraries(relay_loopback_test PRIVATE ws2_32 mswsock crypt32)
    endif()
endif()

# Direct LAN (ADP/1) loopback test (desktop/tests/direct_loopback_test.cpp): real sockets on
# 127.0.0.1 drive host/guest direct_peer instances plus a raw-socket peer for protocol errors.
# direct_peer.cpp reuses relay::frame helpers from relay_client.cpp (which needs OpenSSL).
if(EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/../tests/direct_loopback_test.cpp")
    add_executable(direct_loopback_test
        ../tests/direct_loopback_test.cpp
        ${CORE_DIR}/direct_peer.cpp
        ${CORE_DIR}/relay_client.cpp
        ${CORE_DIR}/pcm_v2.cpp
        ${CORE_DIR}/opus_codec.cpp
        ${RELAY_PROTO_SRCS}
    )
    target_include_directories(direct_loopback_test PRIVATE
        ${CORE_DIR}
        ${CMAKE_CURRENT_SOURCE_DIR}/../core
        ${CMAKE_CURRENT_BINARY_DIR}
        ${SOXR_INCLUDE_DIR}
    )
    target_link_libraries(direct_loopback_test PRIVATE
        OpenSSL::SSL
        OpenSSL::Crypto
        protobuf::libprotobuf
        Opus::opus
        ${SOXR_LIBRARY}
        asio::asio
        spdlog::spdlog_header_only
        fmt::fmt
        Threads::Threads
    )
    if(NOT APPLE)
        target_compile_definitions(direct_loopback_test PRIVATE _UNICODE UNICODE WIN32_LEAN_AND_MEAN NOMINMAX)
        target_link_libraries(direct_loopback_test PRIVATE ws2_32 mswsock crypt32)
    endif()
endif()

if(APPLE)
    install(TARGETS audiodrop BUNDLE DESTINATION .)
else()
    install(TARGETS audiodrop)
endif()
