// SPDX-FileCopyrightText: 2026 microG Project Team
// SPDX-License-Identifier: Apache-2.0
//
// Implements Open Screen's platform/api/logging.h: its messages go to logcat.

#include "platform/api/logging.h"

#include <cstdlib>
#include <string>
#include <string_view>

#ifdef __ANDROID__
#include <android/log.h>
#else
#include <cstdio>
#endif

namespace openscreen {
namespace {

constexpr char kTag[] = "CyclonOpenScreen";

#ifdef __ANDROID__
android_LogPriority PriorityOf(LogLevel level) {
  switch (level) {
    case LogLevel::kVerbose:
      return ANDROID_LOG_VERBOSE;
    case LogLevel::kInfo:
      return ANDROID_LOG_INFO;
    case LogLevel::kWarning:
      return ANDROID_LOG_WARN;
    case LogLevel::kError:
      return ANDROID_LOG_ERROR;
    case LogLevel::kFatal:
      return ANDROID_LOG_FATAL;
  }
  return ANDROID_LOG_ERROR;
}
#endif

std::string_view BaseName(std::string_view file) {
  return file.substr(file.rfind('/') + 1);
}

}  // namespace

bool IsLoggingOn(LogLevel level, const std::string_view file) {
  // The sender warns about each frame it refuses, and a refused frame is offered again every millisecond. The caller
  // already learns about it from enqueueFrame.
  if (BaseName(file) == "sender_impl.cc") return level >= LogLevel::kError;
  return level >= LogLevel::kWarning;
}

void LogWithLevel(LogLevel level, const char* file, int line, std::stringstream message) {
  if (!IsLoggingOn(level, file)) return;
  const std::string text = message.str();
  const std::string name(BaseName(file));
#ifdef __ANDROID__
  __android_log_print(PriorityOf(level), kTag, "%s:%d %s", name.c_str(), line, text.c_str());
#else
  std::fprintf(stderr, "%s: %s:%d %s\n", kTag, name.c_str(), line, text.c_str());
#endif
}

[[noreturn]] void Break() {
  std::abort();
}

}  // namespace openscreen
