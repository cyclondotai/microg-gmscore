# Android reCAPTCHA assessment lab

Use this standalone Gradle project to compare identical APKs on a stock
physical Play-certified Android phone, the current Cyclon build and a signed
Cyclon candidate. Record emulator results separately. Both lab apps use the
[official Android SDK](https://docs.cloud.google.com/recaptcha/docs/instrument-android-apps).
The actions are labels for SDK calls. No account, phone number or purchase is involved.

| Client | Package | Google APIs | Host port |
| --- | --- | --- | --- |
| `coroutines` | `ai.cyclon.recaptchalab` | `fetchClient`, `execute` | 8765 |
| `tasks` | `ai.cyclon.recaptchataskslab` | `fetchTaskClient`, `executeTask` | 8766 |

Each client builds with SDK 18.7.1, 18.8.0 and 18.9.4. The client, package
and key change together. Compare the same variant across devices to avoid
attributing a difference between keys to the SDK. All three SDKs depend on
`play-services-recaptchabase:16.1.0`, so these builds exercise one Base client
version. The original 18.8.0 LOGIN APK still works with the coroutines backend.

## Build and run

Build from the microG checkout with JDK 17 or 21 and Android SDK 36 installed.

```sh
lab=cyclon/testing/recaptcha-lab
./gradlew -p "$lab" assembleDebug lintDebug
python3 -B -m unittest discover -s "$lab"
sha256sum "$lab"/build/outputs/apk/*Sdk*/debug/*.apk
```

Each app needs a separate Android key restricted to its package with non-Play
distribution enabled for sideloading and no fixed test score. The local host
needs an active gcloud account with assessment creation access. Start one
host process per client in separate terminals using the corresponding dev key.

```sh
export LAB_PROJECT=cyclon-android-dev
export LAB_CLIENT=coroutines  # or tasks
case "$LAB_CLIENT" in
  coroutines) name="Cyclon reCAPTCHA Android Lab" ;;
  tasks) name="Cyclon reCAPTCHA Android Tasks Lab" ;;
esac
LAB_SITE_KEY=$(gcloud recaptcha keys list --project="$LAB_PROJECT" \
  --filter="displayName=\"$name\"" --format='value(name.basename())')
export LAB_SITE_KEY
test -n "$LAB_SITE_KEY" && python3 -B "$lab/assessment.py"
```

Claim an available silent lab phone before using it. Check that the package
and tunnel are available. Use the matching port and APK in the build shell.
The example selects the coroutines client with SDK 18.8.0.

```sh
port=8765
apk="$lab/build/outputs/apk/coroutinesSdk1880/debug/RecaptchaLab-coroutines-sdk1880-debug.apk"
adb -s "$SERIAL" reverse --list
adb -s "$SERIAL" install -r "$apk"
adb -s "$SERIAL" reverse --no-rebind tcp:$port tcp:$port
adb -s "$SERIAL" logcat -T 1 -s RecaptchaBase:D
```

Launch reCAPTCHA Lab and check the SDK and client shown. Use **Run LOGIN**
for one assessment or **Run series** for four in order. The series runs LOGIN
twice, then SIGNUP and a custom `checkout` action, all on one client. Each
execution submits a fresh token through the loopback tunnel. The host sets
the expected action from the route and checks the package for that listener.
Only the host calls Google's [assessment API](https://docs.cloud.google.com/recaptcha/docs/create-assessment-mobile).
Each assessment consumes quota. A complete series across all six APKs uses
24 assessments per device build. Keep the endpoint local and remove only
the mapping you created after the run. Stop the host with Ctrl-C, restore
the original apps and release the phone.

```sh
adb -s "$SERIAL" reverse --remove tcp:$port
```

## Interpret the evidence

Record the APK hash, phone build, GmsCore version, run time, SDK outcome
and the returned summary. On the candidate check for both `init reply` and
`execute reply` for the selected package, status 0 and an execute result.
A warm client can reuse initialization. Capture from before its first run.
Missing Base activity makes the run inconclusive for service 380.

Check validity, package and action matches, invalid reason when present,
and client signal failures independently. A null field means Google omitted
it. A valid token can coexist with failed signals. Scores and reasons are
observations, not a universal passing threshold. No result from this app
establishes another app's registration decision.

## Matched runs

Keep the lab APK (check SHA-256), SDK, action, key and backend constant.
Match the network and OS where possible and document differences. Use
the same Cyclon phone for the installed and candidate builds.
Record the GmsCore APK hash as well as its version, since a private build
can have the same version code. Verify the original APK hash after restoring it.

For each build, start observing the service before opening a fresh lab process.
Start a series or run LOGIN twice without leaving the app. Label the new
client and reused client separately. A fresh process does not reset
device or server caches. Keep the lab's SDK error stage if execution fails.
If execution succeeds, record the corresponding server summary for that
execution. If a series fails partway through, retain the completed results
and record which step stopped the run. Count retries separately. Record
whether app data was retained across an SDK change and keep the install
order consistent. Avoid mixing devices on one tunnel.

| Evidence | What it establishes |
| --- | --- |
| The lab binds Base on stock Android | The reference run exercised the service |
| Candidate initialization and execution reply successfully for the lab | The candidate served the SDK calls |
| Google reports a valid token, the right package and action, and no client signal failure | The assessment met the lab's criteria for that run |
| SDK succeeds but the service was skipped | SDK compatibility in that case only |
| A required field or service observation is missing | That part of the comparison is inconclusive |

Keep scores and risk reasons alongside the observations. Google describes
[how traffic and key age affect mobile scores](https://docs.cloud.google.com/recaptcha/docs/interpret-assessment-mobile).
A score difference alone does not establish a protocol difference. Report
the devices, builds and cases that matched, plus any failures or missing evidence.
