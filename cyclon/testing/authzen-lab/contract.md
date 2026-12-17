# AuthZen / CryptAuth v2 / Google Prompt Parity Contract

Derived from decompiled Google Play services `26.45.31 (264531035)` and verified against live stock Google Play
services `26.34.67 (263467035)` on a Pixel 7a (`userdebug`, read-only inspection).

Tracking: CYC-316 / `useoxygen/cyclon#842`.

## 1. Key Findings from GMS 26.45.31

1. **Native AuthZen `replytx` / `synctx` is disabled in GMS 26.45.31 itself.**
   `TransactionReplyIntentOperation` signcrypts the reply, discards it, and logs `"Calling server is disabled."`.
   Zero `replytx` or `synctx` network RPCs exist in GMS 26.45.31. All live "Is it you?" sign-in prompts arrive via
   **GNOTS / Chime** (`gcmb=notifications` -> `GmsGnotsFetchByIdentifier` -> `GunsNotificationActivity` /
   `OctarineWebviewActivity` / `GunsBrowserActivity`).
2. **GMS 26.45.31 still actively enrolls `["PublicKey", "authzen"]` + `FeatureMetadata(AUTHZEN)` via CryptAuth v2**
   for every Google account on boot, account change, GCM registration change, screenlock change, and periodic
   `ClientDirective` re-enrollment (`AuthZenInitIntentOperation` -> `SyncKeys` / `EnrollKeys` on
   `google.cryptauth.enrollment.v1.Enrollment`).
3. **One unified GMS InstanceID (`dbvc`) owns all `com.google.android.gms` push tokens.**
   Sender `745476177629` (GcmInGms / Chime / Constellation `READ_ONLY`), `16502139086` (CryptAuth), and
   `496232013492` (Constellation) all share one persistent RSA-2048 keypair and 11-character InstanceID prefix.
   `com.google.android.gcm` `regId` is identical to `|T|745476177629|GCM`.
4. **GNOTS notifications use both field 8 (`intentActions`) and field 5 (`action`).**
   Modern GNOTS payloads (including Google security alerts verified on stock GMS) omit field 8 (`intentActions`)
   entirely and carry their target in field 5 (`action.intent.intentPayload` for `OctarineWebviewActivity`, and
   `action.metadata.actionUrl` with `useWebView=true`). Pushes may also carry inline `content` (field 4).

## 2. Wire Contracts

### 2.1 Unified GMS InstanceID
- Persistent RSA-2048 keypair; InstanceID = base64url-nopad of first 8 bytes of `SHA-1(SPKI)` with
  `id[0] = 0x70 | (id[0] & 0x0f)` (11 characters).
- Token cache keyed by `(sender, scope)` with 7-day TTL, invalidated on `androidId` change, `versionCode` change,
  `CMD=RST` / `CMD=RST_FULL` (`from=google.com/iid`), or `from=gcm.googleapis.com/refresh`.
- Invariant: `gcm_reg_id == iid_token("745476177629", "GCM")` and starts with `"<instanceId>:"`.
- Invariant: `cryptauth_iid_token == iid_token("16502139086", "GCM")` and starts with `"<instanceId>:"`.

### 2.2 CryptAuth v2 Enrollment (`google.cryptauth.enrollment.v1.Enrollment`)
- Endpoint: `https://cryptauthenrollment.googleapis.com`
- RPCs:
  - `/google.cryptauth.enrollment.v1.Enrollment/SyncKeys`
  - `/google.cryptauth.enrollment.v1.Enrollment/EnrollKeys`
- Auth & headers:
  - `Authorization: Bearer <oauth2:https://www.googleapis.com/auth/cryptauth>`
  - `X-Goog-Api-Key: AIzaSyAP-gfH3qvi6vgHZbSYwQ_XHqV_mXHhzIk`
  - `X-Android-Package: com.google.android.gms`
  - `X-Android-Cert: 58E1C4133F7441EC3D2C270270A14802DA47BA0E`
  - `X-Goog-Spatula: <appCert>` (when available; optional)
- `SyncKeysRequest`:
  - `application_name = "com.google.android.gms"`, `client_version = "1.0.0"`
  - `sync_single_key_requests`: `["PublicKey", "authzen"]` (with existing key handles; empty if unenrolled)
  - `client_metadata.invocation_reason`: `INITIALIZATION`, `PERIODIC`, `NEW_ACCOUNT`, `ADDRESS_CHANGE`, `MANUAL`, etc.
  - `client_app_metadata`: serialized `cryptauthv2.ClientAppMetadata`:
    - `application_specific_metadata[0]`:
      - `gcm_registration_id`: UTF-8 bytes of unified `745476177629` `regId` (NOT the `16502139086` token)
      - `notification_enabled`: `NotificationManagerCompat.areNotificationsEnabled()`
      - `device_software_version`, `device_software_version_code`, `device_software_package = "com.google.android.gms"`
    - `instance_id`: unified 11-char InstanceID
    - `instance_id_token`: unified `16502139086` token
    - `android_device_id`: check-in Android ID
    - `using_secure_screenlock`, `hardware_user_presence_supported` (StrongBox), `dedicated_secure_element_supported`
      (StrongBox), `biometrics_enrolled` (field 32), `mandatory_biometrics` (field 33)
    - `droid_guard_response` (field 31): flow `"cryptauth_synckeys_request"` with
      `instanceId = hex(SHA-256(utf8(instanceId)))`, `deviceId = hex(SHA-256(le64(androidId)))` (optional fallback `""`)
    - `feature_metadata` (field 23): `AUTHZEN` entry whose exact wire encoding is 34 bytes:
      `0801121e1a1c0a16636f6d2e676f6f676c652e616e64726f69642e676d7312020802`
- `EnrollKeysRequest` (only when `SyncKeysResponse` requests `key_creation` = `ACTIVE` or `INACTIVE`):
  - `random_session_id`: echoed verbatim from `SyncKeysResponse.random_session_id`
  - `client_ephemeral_dh`: serialized `GenericPublicKey(EC_P256)` of fresh ephemeral P-256 keypair (present whenever any
    symmetric key is enrolled)
  - For `"PublicKey"` (`P256`):
    - `new_key_handle`: `"device_key"` (UTF-8, 10 bytes)
    - `key_material`: serialized `GenericPublicKey(EC_P256)`
    - `key_proof`: `SHA256withECDSA(priv, "CryptAuth Key Proof" || random_session_id)`
  - For `"authzen"` (`RAW256` / `RAW128`):
    - `shared_secret = SHA-256(ECDH(client_ephemeral_priv, decodeGenericPublicKey(server_ephemeral_dh)))`
    - `master_key = HKDF-SHA256(ikm = shared_secret, salt = "CryptAuth Enrollment", info = "authzen", len = 32|16)`
    - `new_key_handle`: 32 random bytes with `handle[0] &= 0x7F` (MSB cleared)
    - `key_material`: `master_key` (verified in GMS 26.45.31 `ahbl.a()` and `ahcb.g()` DEX bytecode)
    - `key_proof`: `HMAC-SHA256(HKDF-SHA256(ikm = master_key, salt = "CryptAuth Key Proof", info = "authzen", len = 32|16), random_session_id)`
- Key actions from `SyncSingleKeyResponse.key_actions` (`ACTIVATE`, `DEACTIVATE`, `DELETE`) and `ClientDirective`
  (`checkin_delay_millis`, `retry_attempts`, `retry_period_millis`, `create_time_millis`) are applied and persisted.

### 2.3 Chime `MultiLoginUpdate` & GNOTS Notifications
- Only visible user Google accounts (`DeviceAccount.googleAccounts`) are registered with Chime and CryptAuth; Cyclon's
  hidden device account is excluded.
- `MultiLoginUpdate` includes `channels`, `channel_groups`, `userSerialNumber`, stored `representativeTargetId`, and
  stored `internalTargetId`, and re-registers whenever the normalized registration request fingerprint changes.
- GNOTS handling supports inline `content` pushes, field 8 (`intentActions.primaryPayload`, immediate prompt
  presentation), field 5.2 (`action.intent.intentPayload`, e.g. `OctarineWebviewActivity`), and field 5.1
  (`action.metadata.actionUrl`).

## 3. Parity Matrix Checked by `compare.py`

| Field | Stock GMS 26.34.67 | MicroG Target |
|---|---|---|
| `instance_id_prefix_count` | `1` | `1` |
| `gcm_reg_id_has_iid_prefix` | `true` | `true` |
| `gcm_reg_id_matches_iid_745476177629` | `true` | `true` |
| `cryptauth_public_key_enrolled` | `true` | `true` |
| `cryptauth_public_key_handle` | `device_key` | `device_key` |
| `cryptauth_authzen_key_enrolled` | `true` | `true` |
| `cryptauth_authzen_key_type` | `RAW256` | `RAW256` |
| `cryptauth_authzen_handle_msb` | `0` | `0` |
| `authzen_feature_metadata_hex` | `0801121e...0802` | `0801121e...0802` |
| `chime_accounts_match_visible` | `true` | `true` |
| `cryptauth_accounts_match_visible` | `true` | `true` |
