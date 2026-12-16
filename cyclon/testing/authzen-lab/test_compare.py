#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 Cyclon
# SPDX-License-Identifier: Apache-2.0
"""Host unit tests for cyclon/testing/authzen-lab/compare.py."""
import base64
import unittest

import compare


class CompareParityTests(unittest.TestCase):
    def test_instance_id_supports_both_standard_and_urlsafe_base64(self):
        # Known vector from ConstellationIidTokensTest.instanceIdOfAKnownKey
        raw = b"constellation-test-key"
        std_b64 = base64.b64encode(raw).decode("ascii")
        url_b64 = base64.urlsafe_b64encode(raw).decode("ascii").rstrip("=")
        self.assertEqual("dlZvvNqrbrk", compare.instance_id_from_spki_b64(std_b64))
        self.assertEqual("dlZvvNqrbrk", compare.instance_id_from_spki_b64(url_b64))

    def test_diff_maps_reports_zero_when_all_invariants_match(self):
        cand = dict(compare.EXPECTED_BASELINE)
        cand["provider"] = "microg"
        self.assertEqual([], compare.diff_maps(compare.EXPECTED_BASELINE, cand))

    def test_diff_maps_flags_split_instance_id_and_missing_authzen(self):
        broken = dict(compare.EXPECTED_BASELINE)
        broken["instance_id_prefix_count"] = 2
        broken["cryptauth_authzen_key_enrolled"] = False
        diffs = compare.diff_maps(compare.EXPECTED_BASELINE, broken)
        self.assertEqual(2, len(diffs))
        self.assertTrue(any("instance_id_prefix_count" in d for d in diffs))
        self.assertTrue(any("cryptauth_authzen_key_enrolled" in d for d in diffs))


if __name__ == "__main__":
    unittest.main()
