# Offline AdShield publisher test

This standalone debug application exercises PAL 20.0.1 on Android 14 and newer.
It loads a local GmsCore APK with a sibling class loader and supplies it to the
publisher SDK through the package context. The installed Play services package
stays in place. Use a disposable emulator with working Google Play services and
Play Store availability checks. The test has no internet permission.

From the microG root with the Android SDK and JDK 17 configured, run

```sh
./gradlew :play-services-core:assembleMapboxDefaultDebug
./gradlew -p cyclon/testing/adshield-lab assembleDebug \
    -PservicesApk="$(realpath play-services-core/build/outputs/apk/mapboxDefault/debug/*.apk)"
adb -s "$ANDROID_SERIAL" install -r -t cyclon/testing/adshield-lab/build/outputs/apk/debug/adshield-lab-debug.apk
adb -s "$ANDROID_SERIAL" shell am instrument -w org.microg.test.adshield/.NonceProbe
```

A pass returns instrumentation code `-1` with `nonceLength` and `signalLength`.
The probe checks the actual Binder's class loader. It supplies a fresh local
public key for the SDK's key request, opens only its own test nonce in memory
and verifies that the payload includes one nontrivial `ms` field. It never
prints the nonce, signal or keys. The test client uses private field names
from PAL 20.0.1 to check which Binder was selected.

For a comparison run against a local Google AdsDynamite split, use that
split as the input APK and pass the explicit module option below. It directs
the publisher to the split's Chimera creator, which is normally reached
through the base GMS package. Omit the option when testing microG so a
missing public creator fails the test.

```sh
./gradlew -p cyclon/testing/adshield-lab assembleDebug -PservicesApk="$ADS_DYNAMITE_APK"
adb -s "$ANDROID_SERIAL" install -r -t cyclon/testing/adshield-lab/build/outputs/apk/debug/adshield-lab-debug.apk
adb -s "$ANDROID_SERIAL" shell am instrument -w -e adsModule true org.microg.test.adshield/.NonceProbe
```

Compare the [Binder contract](contract.md) and signal presence. Nonces are
randomized and the two collectors can return different signal lengths.

The lab APK includes Google's publisher SDK and a local copy of the APK being
tested. Keep it local. The production microG build has no dependency on the
lab. This test does not verify ad-server acceptance, the installed package's
signing configuration, or a signed-in Pandora session.
