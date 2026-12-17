#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 Cyclon
# SPDX-License-Identifier: Apache-2.0
"""Side-by-side read-only AuthZen / CryptAuth v2 / InstanceID / Chime parity comparator.

Inspects a stock Google Play services reference device and/or a Cyclon microG candidate device
over ADB (root required on userdebug devices). Never modifies device state, never emits audible
sound, and never prints tokens, keys, account names, or other PII.
"""
import argparse
import base64
import hashlib
import json
import os
import sqlite3
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

AUTHZEN_FEATURE_METADATA_HEX = "0801121e1a1c0a16636f6d2e676f6f676c652e616e64726f69642e676d7312020802"
DEVICE_ACCOUNT_ADDRESSES = {"cyclondevice@gmail.com"}


def adb_shell(serial, cmd):
    proc = subprocess.run(
        ["adb", "-s", serial, "shell", cmd],
        capture_output=True,
        text=True,
        timeout=30,
    )
    return proc.returncode, proc.stdout, proc.stderr


def adb_cat(serial, path):
    rc, out, _ = adb_shell(serial, f"cat '{path}' 2>/dev/null")
    return out if rc == 0 and out.strip() else None


def parse_prefs(xml_text):
    if not xml_text:
        return {}
    root = ET.fromstring(xml_text)
    out = {}
    for child in root:
        name = child.attrib.get("name")
        if child.tag == "string":
            out[name] = child.text or ""
        elif child.tag in ("long", "int"):
            out[name] = int(child.attrib.get("value", "0"))
        elif child.tag == "boolean":
            out[name] = child.attrib.get("value") == "true"
        elif child.tag == "set":
            out[name] = [c.text or "" for c in child]
    return out


def instance_id_from_spki_b64(pub_b64):
    if not pub_b64:
        return None
    norm = pub_b64.strip().replace("-", "+").replace("_", "/")
    norm += "=" * ((4 - len(norm) % 4) % 4)
    raw = base64.b64decode(norm)
    digest = bytearray(hashlib.sha1(raw).digest()[:8])
    digest[0] = (0x70 + (digest[0] & 0x0F)) & 0xFF
    return base64.urlsafe_b64encode(bytes(digest)).decode("ascii").rstrip("=")


def visible_google_account_count(serial):
    rc, out, _ = adb_shell(serial, "dumpsys account")
    if rc != 0:
        return None
    accounts = []
    for line in out.splitlines():
        s = line.strip()
        if s.startswith("Account {name=") and "type=com.google}" in s:
            name = s.split("Account {name=", 1)[1].split(", type=com.google}", 1)[0].strip().lower()
            if name not in DEVICE_ACCOUNT_ADDRESSES:
                accounts.append(name)
    return len(set(accounts))


def inspect_stock_gms(serial):
    gcm = parse_prefs(adb_cat(serial, "/data/data/com.google.android.gms/shared_prefs/com.google.android.gcm.xml"))
    appid = parse_prefs(adb_cat(serial, "/data/data/com.google.android.gms/shared_prefs/com.google.android.gms.appid.xml"))
    gcm_reg = gcm.get("regId", "")
    iid = instance_id_from_spki_b64(appid.get("|S||P|"))

    token_prefixes = set()
    iid_745 = None
    has_16502139086 = False
    for k, v in appid.items():
        if "|T|" in k and isinstance(v, str) and ":" in v:
            prefix = v.split(":", 1)[0]
            if len(prefix) == 11:
                token_prefixes.add(prefix)
            if k == "|T|745476177629|GCM":
                iid_745 = v
            if k == "|T|16502139086|GCM":
                has_16502139086 = True

    pk_enrolled = False
    pk_handle = None
    az_enrolled = False
    az_type = None
    az_handle_len = 0
    az_handle_msb = -1
    az_feature_hex = None
    cryptauth_accounts = set()

    with tempfile.TemporaryDirectory() as td:
        dbp = os.path.join(td, "cryptauthkeys.db")
        subprocess.run(
            ["adb", "-s", serial, "pull", "/data/data/com.google.android.gms/databases/cryptauthkeys.db", dbp],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            check=False,
        )
        if os.path.exists(dbp):
            con = sqlite3.connect(dbp)
            cur = con.cursor()
            pk_accts = set()
            az_accts = set()
            for acct, kname, kform, ktype, active, kh, mk, pk in cur.execute(
                "SELECT account, key_name, key_form, key_type, active_status, key_handle, master_key, public_key FROM keys WHERE active_status=1"
            ):
                kh_bytes = base64.urlsafe_b64decode(kh + "===") if kh else b""
                if kname == "PublicKey" and pk:
                    pk_enrolled = True
                    pk_accts.add(acct)
                    if all(32 <= b < 127 for b in kh_bytes):
                        pk_handle = kh_bytes.decode("ascii")
                elif kname == "authzen" and mk:
                    az_enrolled = True
                    az_accts.add(acct)
                    az_type = ktype
                    az_handle_len = len(kh_bytes)
                    az_handle_msb = (kh_bytes[0] >> 7) if kh_bytes else -1
            cryptauth_accounts = pk_accts & az_accts
            for ident, meta in cur.execute("SELECT identifier, client_metadata FROM metadata WHERE identifier='feature_1'"):
                if meta:
                    az_feature_hex = base64.urlsafe_b64decode(meta + "===").hex()
            con.close()

        chime_db = os.path.join(td, "chime_gms_database")
        subprocess.run(
            ["adb", "-s", serial, "pull", "/data/data/com.google.android.gms/databases/chime_gms_database", chime_db],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            check=False,
        )
        for suf in ("-wal", "-shm"):
            subprocess.run(
                ["adb", "-s", serial, "pull", f"/data/data/com.google.android.gms/databases/chime_gms_database{suf}", chime_db + suf],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                check=False,
            )
        chime_count = 0
        if os.path.exists(chime_db):
            con = sqlite3.connect(chime_db)
            chime_count = con.execute(
                "SELECT count(*) FROM chime_gms_accounts WHERE registration_status IN (1, '1', 'REGISTERED', 'STATUS_REGISTERED')"
            ).fetchone()[0]
            con.close()

    visible = visible_google_account_count(serial)
    return {
        "provider": "stock-gms",
        "instance_id_prefix_count": len(token_prefixes),
        "gcm_reg_id_has_iid_prefix": bool(iid and gcm_reg.startswith(f"{iid}:")),
        "gcm_reg_id_matches_iid_745476177629": bool(gcm_reg and iid_745 and gcm_reg == iid_745),
        "cryptauth_iid_token_cached": has_16502139086,
        "cryptauth_public_key_enrolled": pk_enrolled,
        "cryptauth_public_key_handle": pk_handle,
        "cryptauth_authzen_key_enrolled": az_enrolled,
        "cryptauth_authzen_key_type": az_type,
        "cryptauth_authzen_handle_len": az_handle_len,
        "cryptauth_authzen_handle_msb": az_handle_msb,
        "authzen_feature_metadata_hex": az_feature_hex,
        "chime_accounts_match_visible": visible is not None and chime_count == visible,
        "cryptauth_accounts_match_visible": visible is not None and len(cryptauth_accounts) == visible,
    }


def inspect_microg(serial):
    gcm = parse_prefs(adb_cat(serial, "/data/data/com.google.android.gms/shared_prefs/com.google.android.gcm.xml"))
    cid = parse_prefs(adb_cat(serial, "/data/data/com.google.android.gms/shared_prefs/constellation_iid.xml"))
    chime = parse_prefs(adb_cat(serial, "/data/data/com.google.android.gms/shared_prefs/chime_gms_accounts.xml"))

    gcm_reg = gcm.get("regId", "")
    iid = instance_id_from_spki_b64(cid.get("rsa_public"))

    token_prefixes = set()
    if ":" in gcm_reg and len(gcm_reg.split(":", 1)[0]) == 11:
        token_prefixes.add(gcm_reg.split(":", 1)[0])
    iid_745 = None
    has_16502139086 = False
    for k, v in cid.items():
        if k.startswith("token|") and isinstance(v, str):
            parts = v.split("|", 3)
            tok = parts[3] if len(parts) == 4 else ""
            if ":" in tok and len(tok.split(":", 1)[0]) == 11:
                token_prefixes.add(tok.split(":", 1)[0])
            if k == "token|745476177629":
                iid_745 = tok
            if k == "token|16502139086":
                has_16502139086 = True

    # Inspect enrolled CryptAuth PublicKey & AuthZen symmetric keys (redacted; never print key bytes!)
    rc_pk, out_pk, _ = adb_shell(serial, "ls /data/data/com.google.android.gms/no_backup/cryptauth_keys/ 2>/dev/null")
    pk_files = [f.strip() for f in out_pk.splitlines() if f.strip() and not f.strip().endswith(".tmp")] if rc_pk == 0 else []
    pk_enrolled = len(pk_files) > 0
    pk_handle = None

    # Check CryptAuth enrollment state files (stores handle name, feature metadata hex, last directive)
    rc_st, out_st, _ = adb_shell(serial, "ls /data/data/com.google.android.gms/no_backup/cryptauth_state/ 2>/dev/null")
    state_files = [f.strip() for f in out_st.splitlines() if f.strip() and f.strip().endswith(".json")] if rc_st == 0 else []
    az_feature_hex = None
    enrolled_state_count = 0
    for sf in state_files:
        raw = adb_cat(serial, f"/data/data/com.google.android.gms/no_backup/cryptauth_state/{sf}")
        if not raw:
            continue
        try:
            obj = json.loads(raw)
        except Exception:
            continue
        if obj.get("publicKeyHandleAscii"):
            pk_handle = obj["publicKeyHandleAscii"]
        if obj.get("authzenFeatureMetadataHex"):
            az_feature_hex = obj["authzenFeatureMetadataHex"]
        if obj.get("publicKeyEnrolled") and obj.get("authzenKeyEnrolled"):
            enrolled_state_count += 1

    # Inspect AuthZenKeyRegistry files under no_backup/authzen/keys-*
    rc_az, out_az, _ = adb_shell(serial, "ls /data/data/com.google.android.gms/no_backup/authzen/ 2>/dev/null")
    az_files = [f.strip() for f in out_az.splitlines() if f.strip().startswith("keys-") and not f.strip().endswith(".tmp")] if rc_az == 0 else []
    az_enrolled = False
    az_type = None
    az_handle_len = 0
    az_handle_msb = -1
    az_active_accounts = 0
    for af in az_files:
        raw = adb_cat(serial, f"/data/data/com.google.android.gms/no_backup/authzen/{af}")
        if not raw:
            continue
        try:
            obj = json.loads(raw)
        except Exception:
            continue
        if obj.get("publicKeyHandle") and pk_handle is None:
            pkh = base64.b64decode(obj["publicKeyHandle"])
            if all(32 <= b < 127 for b in pkh):
                pk_handle = pkh.decode("ascii")
        for kentry in obj.get("keys", []):
            if kentry.get("status") == "ACTIVE":
                az_enrolled = True
                az_active_accounts += 1
                az_type = kentry.get("type")
                hb = base64.b64decode(kentry["handle"])
                az_handle_len = len(hb)
                az_handle_msb = (hb[0] >> 7) if hb else -1
                break

    chime_registered = 0
    for k, v in chime.items():
        if k.startswith("__") or not isinstance(v, str):
            continue
        try:
            j = json.loads(v)
            if j.get("registrationStatus") == 1:
                chime_registered += 1
        except Exception:
            pass

    visible = visible_google_account_count(serial)
    cryptauth_enrolled_accounts = min(len(pk_files), az_active_accounts) if enrolled_state_count == 0 else enrolled_state_count
    return {
        "provider": "microg",
        "instance_id_prefix_count": len(token_prefixes),
        "gcm_reg_id_has_iid_prefix": bool(iid and gcm_reg.startswith(f"{iid}:")),
        "gcm_reg_id_matches_iid_745476177629": bool(gcm_reg and iid_745 and gcm_reg == iid_745),
        "cryptauth_iid_token_cached": has_16502139086,
        "cryptauth_public_key_enrolled": pk_enrolled,
        "cryptauth_public_key_handle": pk_handle,
        "cryptauth_authzen_key_enrolled": az_enrolled,
        "cryptauth_authzen_key_type": az_type,
        "cryptauth_authzen_handle_len": az_handle_len,
        "cryptauth_authzen_handle_msb": az_handle_msb,
        "authzen_feature_metadata_hex": az_feature_hex,
        "chime_accounts_match_visible": visible is not None and chime_registered == visible,
        "cryptauth_accounts_match_visible": visible is not None and cryptauth_enrolled_accounts == visible,
    }


EXPECTED_BASELINE = {
    "instance_id_prefix_count": 1,
    "gcm_reg_id_has_iid_prefix": True,
    "gcm_reg_id_matches_iid_745476177629": True,
    "cryptauth_iid_token_cached": True,
    "cryptauth_public_key_enrolled": True,
    "cryptauth_public_key_handle": "device_key",
    "cryptauth_authzen_key_enrolled": True,
    "cryptauth_authzen_key_type": "RAW256",
    "cryptauth_authzen_handle_len": 32,
    "cryptauth_authzen_handle_msb": 0,
    "authzen_feature_metadata_hex": AUTHZEN_FEATURE_METADATA_HEX,
    "chime_accounts_match_visible": True,
    "cryptauth_accounts_match_visible": True,
}


def diff_maps(expected, actual):
    diffs = []
    for k in sorted(expected.keys()):
        if k == "provider":
            continue
        if expected.get(k) != actual.get(k):
            diffs.append(f"{k}: expected={expected.get(k)!r} actual={actual.get(k)!r}")
    return diffs


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--reference", help="Stock GMS reference device serial")
    parser.add_argument("--candidate", help="Cyclon microG candidate device serial")
    args = parser.parse_args()
    if not args.reference and not args.candidate:
        parser.error("Provide --reference and/or --candidate")

    ref_data = None
    if args.reference:
        ref_data = inspect_stock_gms(args.reference)
        print("REFERENCE", json.dumps(ref_data, sort_keys=True))
    cand_data = None
    if args.candidate:
        cand_data = inspect_microg(args.candidate)
        print("CANDIDATE", json.dumps(cand_data, sort_keys=True))

    target = ref_data if ref_data is not None else EXPECTED_BASELINE
    if cand_data is not None:
        diffs = diff_maps(target, cand_data)
    else:
        diffs = diff_maps(EXPECTED_BASELINE, ref_data)

    for d in diffs:
        print("DIFF", d)
    print(f"{len(diffs)} parity differences")
    return int(bool(diffs))


if __name__ == "__main__":
    sys.exit(main())
