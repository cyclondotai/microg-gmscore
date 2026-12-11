# SPDX-FileCopyrightText: 2026 microG Project Team
# SPDX-License-Identifier: Apache-2.0

cmake_minimum_required(VERSION 3.22)
project(cyclon_openscreen C CXX ASM)

# Open Screen at the pinned commit. Gradle passes the checkout fetch-openscreen.sh made.
if(NOT IS_DIRECTORY "${OPENSCREEN_DIR}/cast/streaming")
  message(FATAL_ERROR "OPENSCREEN_DIR (${OPENSCREEN_DIR}) is not an Open Screen checkout. See fetch-openscreen.sh.")
endif()
file(STRINGS openscreen.pin pins REGEX "_COMMIT=")
foreach(pin ${pins})
  string(REGEX MATCH "^([A-Z]+)_COMMIT=([0-9a-f]+)$" _ "${pin}")
  set(commit ${CMAKE_MATCH_2})
  set(dir ${OPENSCREEN_DIR})
  if(CMAKE_MATCH_1 STREQUAL BORINGSSL)
    string(APPEND dir /third_party/boringssl/src)
  endif()
  execute_process(COMMAND git -C ${dir} rev-parse HEAD OUTPUT_VARIABLE head OUTPUT_STRIP_TRAILING_WHITESPACE)
  if(NOT head STREQUAL commit)
    message(FATAL_ERROR "${dir} is at ${head} instead of ${commit}")
  endif()
endforeach()

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_C_VISIBILITY_PRESET hidden)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)
# Encrypts and packetizes every frame: always optimized and without debug checks, in debug builds of the app too.
add_compile_options(-O2 -ffunction-sections -fdata-sections)
# The same library wherever the sources are.
add_compile_options(-ffile-prefix-map=${OPENSCREEN_DIR}=openscreen -ffile-prefix-map=${CMAKE_SOURCE_DIR}=.)
add_compile_definitions(NDEBUG)

set(BUILD_TESTING OFF CACHE BOOL "" FORCE)
add_subdirectory(${OPENSCREEN_DIR}/third_party/boringssl/src boringssl EXCLUDE_FROM_ALL)

set(streaming
  impl/bandwidth_estimator.cc impl/clock_drift_smoother.cc impl/clock_offset_estimator_impl.cc
  impl/compound_rtcp_parser.cc impl/frame_crypto.cc impl/ntp_time.cc impl/packet_util.cc impl/rtcp_common.cc
  impl/rtcp_session.cc impl/rtp_defines.cc impl/rtp_packetizer.cc impl/sender_impl.cc impl/sender_report_builder.cc
  impl/statistics_collector.cc impl/statistics_common.cc impl/statistics_dispatcher.cc public/constants.cc
  public/encoded_frame.cc public/environment.cc public/frame_id.cc public/sender.cc public/session_config.cc rtp_time.cc
  sender_packet_router.cc ssrc.cc)
list(TRANSFORM streaming PREPEND ${OPENSCREEN_DIR}/cast/streaming/)
# Without impl/logging_posix.cc, which writes to stderr: logging.cc implements platform/api/logging.h.
set(platform
  api/runtime_options.cc api/task_runner_deleter.cc api/tls_connection.cc api/trace_event.cc api/trace_logging_platform.cc
  api/udp_socket.cc base/error.cc base/interface_info.cc base/ip_address.cc base/location.cc base/tls_credentials.cc
  base/trace_logging_activation.cc base/trace_logging_types.cc base/trivial_clock_traits.cc base/udp_packet.cc
  impl/network_interface.cc impl/network_interface_linux.cc impl/platform_client_posix.cc impl/socket_address_posix.cc
  impl/socket_handle_posix.cc impl/socket_handle_waiter.cc impl/socket_handle_waiter_posix.cc impl/stream_socket_posix.cc
  impl/task_runner.cc impl/time.cc impl/timeval_posix.cc impl/tls_connection_posix.cc impl/tls_data_router_posix.cc
  impl/tls_write_buffer.cc impl/udp_socket_posix.cc impl/udp_socket_reader_posix.cc)
list(TRANSFORM platform PREPEND ${OPENSCREEN_DIR}/platform/)
set(util alarm.cc big_endian.cc bit_vector.cc crypto/openssl_util.cc crypto/random_bytes.cc simple_fraction.cc)
list(TRANSFORM util PREPEND ${OPENSCREEN_DIR}/util/)

add_library(openscreen_sender STATIC ${streaming} ${platform} ${util})
target_include_directories(openscreen_sender SYSTEM PUBLIC ${OPENSCREEN_DIR} stub)
target_compile_definitions(openscreen_sender PUBLIC ENABLE_UDP_GSO=0)
# Upstream relies on headers that only Chromium's libc++ includes everywhere.
target_compile_options(openscreen_sender PUBLIC $<$<COMPILE_LANGUAGE:CXX>:-includecstring> -fno-rtti PRIVATE -w)
target_link_libraries(openscreen_sender PUBLIC crypto)

add_library(cyclon_openscreen SHARED openscreen_jni.cc logging.cc)
target_compile_options(cyclon_openscreen PRIVATE -Wall -Wextra -Werror)
target_link_options(cyclon_openscreen PRIVATE
  -Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map -Wl,--exclude-libs,ALL -Wl,--gc-sections -Wl,--no-undefined
  -Wl,-z,max-page-size=16384)
set_target_properties(cyclon_openscreen PROPERTIES LINK_DEPENDS ${CMAKE_CURRENT_SOURCE_DIR}/exports.map)
target_link_libraries(cyclon_openscreen PRIVATE openscreen_sender)
if(ANDROID)
  target_link_libraries(cyclon_openscreen PRIVATE log)
  # Gradle only strips libraries if the app module has an NDK, and this one is 17 MB with debug info.
  target_link_options(cyclon_openscreen PRIVATE -Wl,--strip-all)
else()
  find_package(JNI REQUIRED)
  find_package(Threads REQUIRED)
  target_include_directories(cyclon_openscreen PRIVATE ${JNI_INCLUDE_DIRS})
  target_link_libraries(cyclon_openscreen PRIVATE Threads::Threads)
endif()
