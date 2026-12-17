# AuthZen / CryptAuth v2 / Google Prompt Parity Lab

Side-by-side read-only parity inspector comparing a stock Google Play services reference device against a Cyclon
microG candidate device. Never modifies device state, never emits audible sound, and never prints tokens, keys,
account names, or PII.

See [contract.md](contract.md) for the wire protocol specification derived from GMS `26.45.31 (264531035)`.

## Host parity tests

Run from the microG root with JDK 17:

```sh
JAVA_HOME="$JAVA17_HOME" ./gradlew :play-services-core:testMapboxDefaultDebugUnitTest \
    --tests 'org.microg.gms.cryptauth.*' \
    --tests 'org.microg.gms.constellation.ConstellationIidTokensTest' \
    --tests 'org.microg.gms.auth.gcm.*' \
    --tests 'org.microg.gms.auth.authzen.*' \
    --tests 'org.microg.gms.gcm.registeration.*'
```

## Device parity comparator

Both phones must be `userdebug` with `adb root` enabled (claim dev phones first with `dev_phone.py claim`):

```sh
# Compare stock GMS reference phone vs microG candidate phone:
python3 cyclon/testing/authzen-lab/compare.py \
    --reference <STOCK_GMS_SERIAL> \
    --candidate <MICROG_SERIAL>

# Inspect a single microG candidate against the GMS 26.45.31 parity invariants:
python3 cyclon/testing/authzen-lab/compare.py --candidate <MICROG_SERIAL>
```

The comparator exits `0` when all observed parity invariants match and non-zero with explicit `DIFF` lines otherwise.
For live end-to-end Google prompt approval/denial verification, pair this with `cyclon/google-prompt-e2e/`.
