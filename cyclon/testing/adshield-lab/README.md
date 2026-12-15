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

A pass returns instrumentation code `-1`. The probe checks the Binder's
class loader, supplies a fresh local key for the SDK's key request, and
opens only its own test nonce in memory. It checks for one nontrivial `ms`
field and parses its outer envelope. It reports `nonceLength`, `signalLength`,
`signalBytes`, `signalBlocks` (256-byte payload blocks) and
`signalMetadataBytes` (the companion digest). It never prints the nonce,
signal, decoded bytes or keys.

## Differential comparison

Each invocation starts a fresh publisher process because PAL caches its
collector. All options accept `true` or `false` and default to `false`.

- `-e lifecycle true` uses the same client across two activity instances.
  Each registers an attached view and sends a down and move event. The first
  completes with up and the second with cancel. The probe checks the view and
  view-click envelopes, waits for each activity to be destroyed, verifies
  detachment and checks another view response with wrapped nulls. Compare
  `viewBlocks0/1`, `viewClickBlocks0/1` and `detachedViewBlocks` between runs.
  These Binder calls use an empty test view and never request or click an ad.
- `-e noCache true` makes the publisher context return null for both the
  cache and the dex directory. This exercises reduced collection.
- `-e noGass true` rejects binds to the emulator's installed GASS service.
  The probe checks that at least one attempt was rejected and reports
  `rejectedGassBinds`. This isolates a possible source of additional data.
  It does not emulate a particular GASS implementation.
- `-e adsModule true` selects the standalone AdsDynamite split's Chimera
  creator. Omit this when testing microG so a missing public creator fails.

After installing the microG fixture above, run the four cases. Then build
the same fixture using a local Google AdsDynamite split as input and repeat.

```sh
run_adshield_cases() {
    for cache in false true; do
        for gass in false true; do
            adb -s "$ANDROID_SERIAL" shell am instrument -w -e adsModule "$1" \
                -e lifecycle true -e noCache "$cache" -e noGass "$gass" org.microg.test.adshield/.NonceProbe
        done
    done
}
run_adshield_cases false
./gradlew -p cyclon/testing/adshield-lab assembleDebug -PservicesApk="$ADS_DYNAMITE_APK"
adb -s "$ANDROID_SERIAL" install -r -t cyclon/testing/adshield-lab/build/outputs/apk/debug/adshield-lab-debug.apk
run_adshield_cases true
```

Compare the [Binder contract](contract.md) and the block counts for each
pair of runs. The probe does not assume a fixed block count or total signal
length. Matching structure does not establish identical signal contents or
ad-server acceptance.

The lab APK includes Google's publisher SDK and a local copy of the APK being
tested. Keep it local. The production microG build has no dependency on the
lab. This test does not verify ad-server acceptance, the installed package's
signing configuration, or a signed-in Pandora session.
