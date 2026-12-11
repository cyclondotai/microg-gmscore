// SPDX-FileCopyrightText: 2026 microG Project Team
// SPDX-License-Identifier: Apache-2.0
//
// The native methods of org.microg.gms.cast.mirroring.OpenScreen: sends encoded frames to a Cast receiver with Open
// Screen's Cast Streaming sender. The functions and their arguments are those of the OpenScreen class in Google Play
// Services.
//
// Open Screen stops the process when a caller breaks one of its rules, and that process is Google Play Services. So every
// argument is checked here first, and a call that would break a rule fails instead.

#include <jni.h>
#ifdef __ANDROID__
#include <sys/resource.h>
#endif

#include <array>
#include <chrono>
#include <cstdint>
#include <future>
#include <map>
#include <memory>
#include <mutex>
#include <shared_mutex>
#include <utility>
#include <vector>

#include "cast/streaming/impl/rtp_defines.h"
#include "cast/streaming/impl/sender_impl.h"
#include "cast/streaming/public/encoded_frame.h"
#include "cast/streaming/public/environment.h"
#include "cast/streaming/public/session_config.h"
#include "cast/streaming/sender_packet_router.h"
#include "platform/impl/platform_client_posix.h"
#include "util/osp_logging.h"

namespace {

using openscreen::ByteView;
using openscreen::Clock;
using openscreen::ErrorOr;
using openscreen::IPAddress;
using openscreen::IPEndpoint;
using openscreen::PlatformClientPosix;
using openscreen::TaskRunner;
using openscreen::cast::EncodedFrame;
using openscreen::cast::Environment;
using openscreen::cast::FrameId;
using openscreen::cast::IsRtpPayloadType;
using openscreen::cast::RtpPayloadType;
using openscreen::cast::RtpTimeDelta;
using openscreen::cast::RtpTimeTicks;
using openscreen::cast::SenderImpl;
using openscreen::cast::SenderPacketRouter;
using openscreen::cast::SessionConfig;
using openscreen::cast::StreamType;

constexpr int kInvalidHandle = -1;
// Results of enqueueFrame besides Open Screen's own (0 to 3).
constexpr int kUnknownSender = 10000;
constexpr int kInvalidFrame = 10001;

constexpr int kVideoTimebase = 90000;
constexpr int kMaxPlayoutDelayMs = 65535;

struct Session {
  Session(TaskRunner& runner, const IPEndpoint& remote)
      : environment(&Clock::now, runner, remote.address.IsV6() ? IPEndpoint::kAnyV6() : IPEndpoint::kAnyV4()),
        // Reads the packet size, which depends on the IP version, from the endpoint.
        router((environment.set_remote_endpoint(remote), environment)) {}

  Environment environment;
  SenderPacketRouter router;
};

struct Stream {
  Stream(int session_handle, Session& session, const SessionConfig& config, RtpPayloadType payload_type)
      : session(session_handle), receiver_ssrc(config.receiver_ssrc), sender(session.environment, session.router, config, payload_type) {}

  const int session;
  const uint32_t receiver_ssrc;
  SenderImpl sender;
  // Of the last accepted frame. Open Screen requires it to grow.
  int64_t rtp_timestamp = INT64_MIN;
};

// Only used on the task runner.
std::map<int, std::unique_ptr<Session>> g_sessions;
std::map<int, std::unique_ptr<Stream>> g_streams;
int g_last_handle = 0;

// Shared while the platform is in use, exclusive while it starts or stops.
std::shared_mutex g_platform_mutex;

// Runs a function on Open Screen's task runner and waits for its result, which is `fallback` if the platform does not run.
template <typename R, typename F>
R OnTaskRunner(R fallback, F function) {
  std::shared_lock lock(g_platform_mutex);
  PlatformClientPosix* platform = PlatformClientPosix::GetInstance();
  if (!platform) return fallback;
  std::promise<R> result;
  platform->GetTaskRunner().PostTask([&] { result.set_value(function()); });
  return result.get_future().get();
}

template <typename R, typename F>
R WithSender(jint handle, R fallback, F function) {
  return OnTaskRunner(fallback, [&]() -> R {
    auto it = g_streams.find(handle);
    return it == g_streams.end() ? fallback : function(it->second->sender);
  });
}

bool ReadKey(JNIEnv* env, jbyteArray array, std::array<uint8_t, 16>& key) {
  if (!array || env->GetArrayLength(array) != static_cast<jsize>(key.size())) return false;
  env->GetByteArrayRegion(array, 0, key.size(), reinterpret_cast<jbyte*>(key.data()));
  return true;
}

Clock::time_point TimeOf(jlong ms) {
  return Clock::time_point(std::chrono::milliseconds(ms));
}

void ReleaseAll() {
  g_streams.clear();
  g_sessions.clear();
}

}  // namespace

#define JNI(type, name) \
  extern "C" JNIEXPORT type JNICALL Java_org_microg_gms_cast_mirroring_OpenScreen_##name

JNI(jint, initializeNative)(JNIEnv*, jclass) {
  std::unique_lock lock(g_platform_mutex);
  if (PlatformClientPosix::GetInstance()) return 0;
  PlatformClientPosix::Create(std::chrono::milliseconds(50));
#ifdef __ANDROID__
  // As Open Screen asks embedders to, in PlatformClientPosix::RunNetworkLoopUntilStopped: the packets are sent from here.
  PlatformClientPosix::GetInstance()->GetTaskRunner().PostTask([] { setpriority(PRIO_PROCESS, 0, -16); });
#endif
  return 0;
}

JNI(void, shutdownNative)(JNIEnv*, jclass) {
  OnTaskRunner(false, [] {
    ReleaseAll();
    return true;
  });
  std::unique_lock lock(g_platform_mutex);
  if (!PlatformClientPosix::GetInstance()) return;
  // A session can have been created since.
  std::promise<void> released;
  PlatformClientPosix::GetInstance()->GetTaskRunner().PostTask([&] {
    ReleaseAll();
    released.set_value();
  });
  released.get_future().wait();
  PlatformClientPosix::ShutDown();
}

// The interface name is unused. Google Play Services passes an empty one.
JNI(jint, createSenderSessionNative)(JNIEnv* env, jclass, jstring, jstring remote_ip, jint port) {
  if (!remote_ip || port <= 0 || port > UINT16_MAX) return kInvalidHandle;
  const char* chars = env->GetStringUTFChars(remote_ip, nullptr);
  if (!chars) return kInvalidHandle;
  const ErrorOr<IPAddress> address = IPAddress::Parse(chars);
  env->ReleaseStringUTFChars(remote_ip, chars);
  if (!address) return kInvalidHandle;
  const IPEndpoint remote{address.value(), static_cast<uint16_t>(port)};
  return OnTaskRunner(kInvalidHandle, [&] {
    auto session = std::make_unique<Session>(PlatformClientPosix::GetInstance()->GetTaskRunner(), remote);
    if (session->environment.GetBoundLocalEndpoint().port == 0) {
      OSP_LOG_ERROR << "No UDP socket to send from";
      return kInvalidHandle;
    }
    g_sessions[++g_last_handle] = std::move(session);
    return g_last_handle;
  });
}

JNI(void, releaseSenderSessionNative)(JNIEnv*, jclass, jint handle) {
  OnTaskRunner(false, [&] {
    std::erase_if(g_streams, [&](const auto& entry) { return entry.second->session == handle; });
    return g_sessions.erase(handle) > 0;
  });
}

JNI(jint, createOpenScreenSender)
(JNIEnv* env, jclass, jint session_handle, jint sender_ssrc, jint receiver_ssrc, jint timebase, jint channels, jint target_delay_ms,
 jbyteArray aes_key, jbyteArray aes_iv_mask, jint payload_type) {
  std::array<uint8_t, 16> key, iv_mask;
  if (!ReadKey(env, aes_key, key) || !ReadKey(env, aes_iv_mask, iv_mask)) return kInvalidHandle;
  if (target_delay_ms <= 0 || target_delay_ms > kMaxPlayoutDelayMs) return kInvalidHandle;
  if (payload_type <= 0 || payload_type > 127 || !IsRtpPayloadType(static_cast<uint8_t>(payload_type))) return kInvalidHandle;
  const SessionConfig config(static_cast<uint32_t>(sender_ssrc), static_cast<uint32_t>(receiver_ssrc), timebase, channels,
                             std::chrono::milliseconds(target_delay_ms), key, iv_mask, /*is_pli_enabled=*/true,
                             timebase == kVideoTimebase ? StreamType::kVideo : StreamType::kAudio);
  if (!config.IsValid() || config.sender_ssrc == config.receiver_ssrc) return kInvalidHandle;
  return OnTaskRunner(kInvalidHandle, [&] {
    auto session = g_sessions.find(session_handle);
    if (session == g_sessions.end()) return kInvalidHandle;
    for (const auto& [handle, stream] : g_streams) {
      if (stream->session == session_handle && stream->receiver_ssrc == config.receiver_ssrc) return kInvalidHandle;
    }
    g_streams[++g_last_handle] =
        std::make_unique<Stream>(session_handle, *session->second, config, static_cast<RtpPayloadType>(payload_type));
    return g_last_handle;
  });
}

JNI(void, releaseOpenScreenSender)(JNIEnv*, jclass, jint handle) {
  OnTaskRunner(false, [&] { return g_streams.erase(handle) > 0; });
}

JNI(jint, enqueueFrame)
(JNIEnv* env, jclass, jint handle, jint frame_id, jint referenced_frame_id, jlong rtp_timestamp, jlong reference_time_ms,
 jboolean is_key_frame, jint new_playout_delay_ms, jlong capture_begin_ms, jlong capture_end_ms, jbyteArray data) {
  const jsize size = data ? env->GetArrayLength(data) : 0;
  if (size <= 0 || rtp_timestamp < 0 || new_playout_delay_ms < 0 || new_playout_delay_ms > kMaxPlayoutDelayMs) return kInvalidFrame;
  if (referenced_frame_id < 0 || (is_key_frame ? referenced_frame_id != frame_id : referenced_frame_id >= frame_id)) return kInvalidFrame;
  std::vector<uint8_t> bytes(size);
  env->GetByteArrayRegion(data, 0, size, reinterpret_cast<jbyte*>(bytes.data()));

  EncodedFrame frame;
  frame.dependency = is_key_frame ? EncodedFrame::Dependency::kKeyFrame : EncodedFrame::Dependency::kDependent;
  frame.frame_id = FrameId::first() + frame_id;
  frame.referenced_frame_id = FrameId::first() + referenced_frame_id;
  frame.rtp_timestamp = RtpTimeTicks() + RtpTimeDelta::FromTicks(rtp_timestamp);
  frame.reference_time = TimeOf(reference_time_ms);
  frame.new_playout_delay = std::chrono::milliseconds(new_playout_delay_ms);
  if (capture_begin_ms > 0) frame.capture_begin_time = TimeOf(capture_begin_ms);
  if (capture_end_ms > 0) frame.capture_end_time = TimeOf(capture_end_ms);
  frame.data = ByteView(bytes.data(), bytes.size());

  return OnTaskRunner(kUnknownSender, [&]() -> int {
    auto it = g_streams.find(handle);
    if (it == g_streams.end()) return kUnknownSender;
    Stream& stream = *it->second;
    if (frame.frame_id != stream.sender.GetNextFrameId() || rtp_timestamp <= stream.rtp_timestamp) return kInvalidFrame;
    const auto result = stream.sender.EnqueueFrame(frame);
    if (result == SenderImpl::OK) stream.rtp_timestamp = rtp_timestamp;
    return result;
  });
}

JNI(jint, getNextFrameId)(JNIEnv*, jclass, jint handle) {
  return WithSender(handle, kInvalidHandle, [](SenderImpl& sender) { return static_cast<int>(sender.GetNextFrameId() - FrameId::first()); });
}

// The statistics would be a protobuf message. There are none.
JNI(jbyteArray, getSenderStatsNative)(JNIEnv* env, jclass, jint) {
  return env->NewByteArray(0);
}

// In bits per second, 0 if unknown.
JNI(jint, getEstimatedNetworkBandwidthNative)(JNIEnv*, jclass, jint session_handle) {
  return OnTaskRunner(0, [&] {
    auto it = g_sessions.find(session_handle);
    return it == g_sessions.end() ? 0 : it->second->router.ComputeNetworkBandwidth();
  });
}

JNI(jint, getInFlightFrameCount)(JNIEnv*, jclass, jint handle) {
  return WithSender(handle, 0, [](SenderImpl& sender) { return static_cast<int>(sender.GetInFlightFrameCount()); });
}

JNI(void, cancelInFlightData)(JNIEnv*, jclass, jint handle) {
  WithSender(handle, false, [](SenderImpl& sender) {
    sender.CancelInFlightData();
    return true;
  });
}

JNI(jboolean, needsKeyFrame)(JNIEnv*, jclass, jint handle) {
  return WithSender(handle, false, [](SenderImpl& sender) { return sender.NeedsKeyFrame(); });
}
