<!--
  ~ SPDX-FileCopyrightText: 2026 microG Project Team
  ~ SPDX-License-Identifier: Apache-2.0
  -->

# Cast screen mirroring

Mirrors the screen and the sound of apps to Cast devices, from the system's cast settings and quick settings tile
(`CastRemoteDisplayProviderService_Persistent`) and for Google's apps (`CastMirroringService`, service 27).

A mirroring starts in `MirroringController`. `CastMirroringConsentActivity` asks the user whether the screen may be
captured, and `CastMirroringForegroundService` then runs a `MirroringSession`:

1. `PooledCastV2Channel` connects to the device, with the connection that `play-services-cast-core` shares between everyone who
   uses the device (`CastConnectionPool`), and `MirroringReceiver` starts its mirroring app: `674A0243`, or `8E6C866D` if
   it only has a speaker.
2. They agree on the streams and their key (`MirroringOffer`, `MirroringAnswer`).
3. `ScreenMedia` captures and encodes: the screen to H.264 (`MirroringVideoEncoder`), what apps play to AAC
   (`MirroringAudioCapture`).
4. `VideoFrameSender` and `AudioFrameSender` hand the frames to Open Screen (`OpenScreenSession`), which encrypts them and
   sends them over UDP. `MirroringRateController` adapts the video to the network.

It ends when the user stops it, the screen is locked (the system then stops the capture), or the receiver ends it.

## Native library

`libcyclon_openscreen.so` is the Cast Streaming sender of [Open Screen](https://chromium.googlesource.com/openscreen) with
the JNI functions in `src/main/cpp/openscreen_jni.cc`. Gradle builds it with NDK 30.0.16248370 from the commits in
`src/main/cpp/openscreen.pin` (Open Screen `dd57df508f463f65df35ee297564707969e1e789`). It fetches them, unless the property
`cyclon.openscreenDir` or the environment variable `OPENSCREEN_DIR` has a checkout, for example one that
`src/main/cpp/fetch-openscreen.sh <directory>` made. Their licenses are in `NOTICE`.

To build it without Gradle and check its exports, 16 KB alignment and dependencies:

    src/main/cpp/check-native.sh arm64-v8a <Open Screen checkout> <build directory>

Its messages are in logcat with the tag `CyclonOpenScreen`.

## Tests

    ./gradlew :play-services-cast-mirroring:testDebugUnitTest

`OpenScreenTest` and `MirroringLoopbackTest` are skipped unless they have the library for this machine and a receiver:

    src/main/cpp/check-native.sh host <Open Screen checkout> /tmp/openscreen-host
    export CAST_LOOPBACK_LIBRARY_DIR=/tmp/openscreen-host

`MirroringLoopbackTest` sends `v.h264` and `a.aac` (ADTS) from `CAST_LOOPBACK_MEDIA_DIR` to Open Screen's `cast_receiver` on
port `CAST_LOOPBACK_PORT` of this machine. The receiver has to be patched to accept both apps and to append the frames it
gets to `ssrc-<SSRC>.bin` in `CAST_LOOPBACK_DUMP_DIR`.

## System image

The APK has to be a privileged app with the permissions `REMOTE_DISPLAY_PROVIDER` and `CAPTURE_AUDIO_OUTPUT` allowed, and the
system needs the library `com.android.media.remotedisplay`. `src/remotedisplay-stubs` has the parts of that library that this
module uses, as it is not in the SDK.
