cmake_minimum_required(VERSION 3.20.0)

project(audiodrop VERSION 0.1.1 LANGUAGES CXX)

enable_language(RC)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

find_package(Protobuf CONFIG REQUIRED)
find_package(asio CONFIG REQUIRED)
find_package(spdlog CONFIG REQUIRED)
find_package(wil CONFIG REQUIRED)
find_package(fmt CONFIG REQUIRED)
find_package(imgui CONFIG REQUIRED)

protobuf_generate_cpp(PROTO_SRCS PROTO_HDRS ../../protos/client.proto)

set(CORE_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../core/src)

add_executable(audiodrop WIN32
	src/main.cpp
	app.rc
	${CORE_DIR}/audio_manager.cpp
	${CORE_DIR}/network_manager.cpp
	${CORE_DIR}/render_manager.cpp
	${CORE_DIR}/win32/audio_manager_impl.cpp
	${CORE_DIR}/win32/render_manager_impl.cpp
	${PROTO_SRCS}
)

target_include_directories(audiodrop PRIVATE
	${CORE_DIR}
	${CMAKE_CURRENT_SOURCE_DIR}/../core
	${CMAKE_CURRENT_BINARY_DIR}
)

target_compile_definitions(audiodrop PRIVATE
	_UNICODE UNICODE WIN32_LEAN_AND_MEAN NOMINMAX SPDLOG_WCHAR_FILENAMES
)

target_link_libraries(audiodrop PRIVATE
	asio::asio
	spdlog::spdlog_header_only
	protobuf::libprotobuf
	imgui::imgui
	WIL::WIL
	fmt::fmt
	d3d11 dxgi dwmapi shell32 ole32 oleaut32 propsys uuid
	iphlpapi ws2_32 mswsock
)

install(TARGETS audiodrop)

