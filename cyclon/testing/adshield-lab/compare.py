#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Compare offline publisher results. No ad requests or device package changes."""
import argparse
import itertools
import os
import subprocess
import sys


def run_probe(serial, mode, **options):
    command = ["adb", "-s", serial, "shell", "am", "instrument", "-w", "-e", mode, "true"]
    for name, value in options.items():
        command.extend(["-e", name, str(value).lower()])
    command.append("org.microg.test.adshield/.NonceProbe")
    output = subprocess.run(command, capture_output=True, text=True, timeout=300, check=True).stdout
    result = {}
    for line in output.splitlines():
        if line.startswith("INSTRUMENTATION_RESULT: "):
            key, _, value = line.removeprefix("INSTRUMENTATION_RESULT: ").partition("=")
            result[key] = value
    print(mode, options, result, flush=True)
    if result.get("digestMatches") == "false":
        raise RuntimeError("GASS digest differs from the installed APK. Check for a recent reinstall.")
    if "INSTRUMENTATION_CODE: -1" not in output.splitlines():
        raise RuntimeError("Instrumentation failed")
    if result["services"] != ("fixture" if mode == "localServices" else "installed"):
        raise RuntimeError("Unexpected provider")
    return result


def cold_starts(args, mode):
    counts = {}
    for _ in range(args.cold_starts):
        result = run_probe(args.serial, mode, packagedSdk=True)
        if result.get("ready") != "true":
            raise RuntimeError("Packaged collector unavailable")
        shape = result["packagedSdk"]
        counts[shape] = counts.get(shape, 0) + 1
    print(mode, "fresh publisher processes", counts)
    return counts


def matrix(args, mode):
    if args.cold_starts:
        return {"coldStarts": cold_starts(args, mode)}

    def probe(**options):
        return run_probe(args.serial, mode, **options)

    probe(servicesOnly=True)
    services = probe(servicesOnly=True)
    if services.get("stableRestart") != "true":
        raise RuntimeError("App Set ID changed across publisher restart")
    results = {"services": services, "withoutSdk": probe(withoutSdk=True, samples=args.samples)}
    if args.packaged:
        results["packagedSdk"] = probe(packagedSdk=True, lifecycle=True, samples=args.samples)
    for cache, gass in itertools.product((False, True), repeat=2):
        name = f"noCache={cache} noGass={gass}"
        row = probe(noCache=cache, noGass=gass, lifecycle=True, samples=args.samples)
        if int(row["validated"]) != args.samples:
            raise RuntimeError("Incomplete nonce series")
        results[name] = row
    return results


def differences(reference, candidate):
    # Exclude provider identity, variable bind counts, sizes of encrypted nonces and timings.
    ignore = {"creator", "services", "installedVersion", "gassVersion", "gassBinds",
              "rejectedGassBinds", "nonceLength", "firstMs", "warmP50Ms", "warmP95Ms"}
    for case, expected in reference.items():
        actual = candidate[case]
        for field in sorted((expected.keys() | actual.keys()) - ignore):
            if expected.get(field) != actual.get(field):
                yield f"{case} {field}: installed={expected.get(field)} fixture={actual.get(field)}"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default=os.environ.get("ANDROID_SERIAL"))
    parser.add_argument("--samples", type=int, default=100)
    parser.add_argument("--packaged", action="store_true", help="Also test the optional publisher APK")
    parser.add_argument("--cold-starts", type=int, default=0,
                        help="Only start fresh packaged SDK processes, one context call per process")
    parser.add_argument("--mode", choices=("installed", "localServices", "both"), default="both")
    args = parser.parse_args()
    if not args.serial or not 1 <= args.samples <= 100:
        parser.error("Select a test device and a sample count between 1 and 100")
    if not 0 <= args.cold_starts <= 100:
        parser.error("Expected 0 to 100 fresh processes")
    if args.mode != "both":
        matrix(args, args.mode)
        return 0
    mismatches = list(differences(matrix(args, "installed"), matrix(args, "localServices")))
    for difference in mismatches:
        print("DIFF", difference)
    print(f"{len(mismatches)} differences in observed fields")
    return int(bool(mismatches))


if __name__ == "__main__":
    sys.exit(main())
