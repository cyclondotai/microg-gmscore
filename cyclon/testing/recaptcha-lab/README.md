# Android reCAPTCHA assessment lab

Use this separate Gradle app to compare the same official SDK 18.8.0 APK and
LOGIN action on a stock physical Play-certified Android phone, the current
Cyclon build and a signed Cyclon candidate. An emulator is useful for testing
the harness. Record its results separately. The lab never needs a third-party
account or a phone number.

## Build and run

From the microG checkout, with JDK 17 or 21 and Android SDK 36 installed:

```sh
lab=cyclon/testing/recaptcha-lab
./gradlew -p "$lab" assembleDebug lintDebug
python3 -B -m unittest discover -s "$lab"
apk="$lab/build/outputs/apk/debug/RecaptchaLab-debug.apk"
sha256sum "$apk"
```

Use an Android key limited to `ai.cyclon.recaptchalab` with non-Play distribution
enabled for the sideloaded lab APK. Use a normal assessment key with no fixed
test score. The local host needs an active gcloud account with assessment
creation access. The following starts the host component of the lab with
the existing dev-project key.

```sh
export LAB_PROJECT=cyclon-android-dev
LAB_SITE_KEY=$(gcloud recaptcha keys list --project="$LAB_PROJECT" \
  --filter='displayName="Cyclon reCAPTCHA Android Lab"' --format='value(name.basename())')
export LAB_SITE_KEY
test -n "$LAB_SITE_KEY" && python3 -B "$lab/assessment.py"
```

Claim an available silent lab phone before using it. Check for an existing
reverse mapping first. With a local adb server, in the build shell:

```sh
adb -s "$SERIAL" install -r "$apk"
adb -s "$SERIAL" reverse --no-rebind tcp:8765 tcp:8765
adb -s "$SERIAL" logcat -T 1 -s RecaptchaBase:D
```

Launch reCAPTCHA Lab and tap **Run assessment** once. The Android app
contacts the SDK and submits its response through the loopback tunnel.
Only the host calls Google's [assessment API](https://docs.cloud.google.com/recaptcha/docs/create-assessment-mobile).
Each press uses assessment quota. Keep this endpoint on a local test host
and remove only the mapping you created after the run. Stop the host with
Ctrl-C and release the phone.

```sh
adb -s "$SERIAL" reverse --remove tcp:8765
```

## Interpret the evidence

Record the APK hash, phone build, GmsCore version, run time, SDK outcome
and the returned summary. On the candidate check for both `init reply` and
`execute reply` for `ai.cyclon.recaptchalab`, status 0 and an execute result.
A warm client can reuse initialization. Capture from before its first run.
Missing Base activity makes the run inconclusive for service 380.

Check validity, package and action matches, invalid reason when present,
and client signal failures independently. A null field means Google omitted
it. A valid token can coexist with failed signals. Scores and reasons are
observations, not a universal passing threshold. No result from this app
establishes another app's registration decision.
