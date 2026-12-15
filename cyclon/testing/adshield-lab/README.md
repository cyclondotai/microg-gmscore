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

## Compare the installed services with a combined candidate

Use an APK built with the AdShield creator, persistent App Set and GASS
changes together. The lab stages the APK only in its debug build. A test
using the creator alone can still bind to the installed Google GASS service.

```sh
python3 cyclon/testing/adshield-lab/compare.py --serial "$ANDROID_SERIAL"
```

The runner uses the same installed publisher APK for both providers. In
`installed` mode it uses the installed GMS package context and service
broker. In `localServices` mode the creator comes from the staged APK and
two non-exported fixture services load its GASS and App Set classes in
separate processes. The fixture uses the lab UID and permissions. Play
services availability still depends on the installed system. This isolates
the implementation without testing the candidate's system signature,
permissions or cross-UID policy. Use `--mode installed` on a signed image
or `--mode localServices` to run the candidate alone on an older image.

The runner performs these checks for each provider.

* Bind to App Set, compare two reads and a rebind, then compare a local
  SHA-256 verifier across fresh publisher processes. Check the returned
  scope and report whether the ID stayed stable. No ID or verifier is printed.
* Verify the GASS publisher digest against the installed lab APK. Record
  GMS version, usage field presence and the unavailable attestation marker
  when present. A digest mismatch immediately after an APK replacement
  can reflect a stale result. The run fails and a new run checks again.
* Call the legacy creator with a framework-only loader to measure the
  response when the publisher SDK is undiscoverable. Zero blocks means
  no signal. The lab still contains PAL for the separate nonce tests.
* Run each cache and GASS combination in a fresh process. By default
  `--samples 100` makes 100 nonce requests on one loader and 100 sequences
  on each of two activities. Each sequence exercises a view, touch, a
  view-click and a legacy click. A histogram such as `2x100` means all
  100 returned two payload blocks. First-request time includes loader
  creation. Warm p50 and p95 exclude the first request and test decryption.

The runner exits nonzero on instrumentation failure, incomplete requests,
unstable ID or observed differences. It prints comparisons only after both
runs succeed. It excludes timing, version, bind counts and nonce length
from equality checks. Matching envelopes alone cannot prove acceptance.

### Test a publisher's packaged PAL 20.0.1

For a local, trusted publisher base APK, add the optional Gradle property
and reinstall the lab. The publisher APK stays inside the debug fixture.
Keep both APKs local. Only its SDK classes are used in the direct Binder
test. The publisher's application and account are never started.

```sh
./gradlew -p cyclon/testing/adshield-lab assembleDebug \
    -PservicesApk="$CANDIDATE_APK" -PpublisherApk="$PUBLISHER_APK"
adb -s "$ANDROID_SERIAL" install -r -t cyclon/testing/adshield-lab/build/outputs/apk/debug/adshield-lab-debug.apk
python3 cyclon/testing/adshield-lab/compare.py --serial "$ANDROID_SERIAL" --packaged
python3 cyclon/testing/adshield-lab/compare.py --serial "$ANDROID_SERIAL" --mode localServices --cold-starts 20
```

The last command starts 20 fresh lab processes and checks the packaged SDK
once in each. Signed-in app startup and playback require separate testing.

## Individual probes

Each invocation starts a fresh publisher process because PAL caches its
collector. Boolean options default to `false`. Use `-e samples N` for 1 to 100 requests.

- `-e installed true` and `-e localServices true` select the two provider
  modes above. Omit both to use a staged creator with installed services.
- `-e servicesOnly true`, `-e packagedSdk true` and `-e withoutSdk true`
  select one direct probe instead of the public nonce flow.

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
