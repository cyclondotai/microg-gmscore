import json
import threading
import unittest
from http.client import HTTPConnection
from unittest.mock import patch

import assessment


class AssessmentTest(unittest.TestCase):
    def setUp(self):
        server = assessment.HTTPServer(("127.0.0.1", 0), assessment.LabHandler)
        self.server = server
        server.package = assessment.APPS["coroutines"][0]
        server.project = "lab"
        server.site_key = "lab-key"
        thread = threading.Thread(target=server.serve_forever, args=(0.01,))
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(thread.join)
        self.addCleanup(server.shutdown)
        self.connection = HTTPConnection(*server.server_address, timeout=2)
        self.addCleanup(self.connection.close)

    def post(self, data, path="/assess"):
        self.connection.request("POST", path, json.dumps(data), {"Content-Type": "application/json"})
        reply = self.connection.getresponse()
        return reply.status, json.load(reply)

    @patch("assessment.urlopen")
    @patch("assessment.subprocess.check_output", return_value="example")
    def test_android_control_and_assessment(self, _, send):
        self.connection.request("GET", "/config")
        self.assertEqual(json.load(self.connection.getresponse()), {"siteKey": "lab-key"})
        send.return_value.__enter__.return_value.read.return_value = json.dumps({
            "event": {"token": "sample"},
            "tokenProperties": {"valid": True, "action": "login", "androidPackageName": self.server.package,
                                "clientSignalsFailed": True},
            "riskAnalysis": {"score": 0.7},
        })
        status, result = self.post({"token": "sample", "expectedAction": "ignored"})
        self.assertEqual(status, 200)
        self.assertTrue(result["packageMatches"] and result["actionMatches"] and result["valid"])
        self.assertTrue(result["clientSignalsFailed"])
        self.assertNotIn("event", result)
        self.assertEqual(json.loads(send.call_args.args[0].data)["event"],
                         {"token": "sample", "siteKey": "lab-key", "expectedAction": "login"})

    @patch("assessment.urlopen")
    @patch("assessment.subprocess.check_output", return_value="example")
    def test_tasks_app_uses_its_own_key_and_named_actions(self, _, send):
        self.server.package = assessment.APPS["tasks"][0]
        self.server.site_key = "tasks-key"
        self.connection.request("GET", "/config")
        self.assertEqual(json.load(self.connection.getresponse()), {"siteKey": "tasks-key"})
        for action in ("login", "signup", "checkout"):
            with self.subTest(action=action):
                send.return_value.__enter__.return_value.read.return_value = json.dumps({
                    "tokenProperties": {"valid": True, "action": action,
                                        "androidPackageName": "ai.cyclon.recaptchataskslab",
                                        "clientSignalsFailed": False},
                })
                status, result = self.post({"token": "sample", "expectedAction": "other",
                                            "siteKey": "ignored"}, f"/assess/{action}")
                self.assertEqual(status, 200)
                self.assertTrue(result["actionMatches"] and result["packageMatches"])
                self.assertIs(result["clientSignalsFailed"], False)
                self.assertEqual(json.loads(send.call_args.args[0].data)["event"],
                                 {"token": "sample", "siteKey": "tasks-key", "expectedAction": action})

    def test_other_apps_valid_token_does_not_match(self):
        result = assessment.summarize({"tokenProperties": {
            "valid": True, "action": "login", "androidPackageName": "ai.cyclon.recaptchataskslab",
        }}, self.server.package, "signup")
        self.assertTrue(result["valid"])
        self.assertFalse(result["actionMatches"])
        self.assertFalse(result["packageMatches"])

    def test_mismatch_and_missing_signals(self):
        result = assessment.summarize({"tokenProperties": {
            "valid": False, "invalidReason": "EXPIRED", "action": "other", "androidPackageName": "other",
        }}, self.server.package, "login")
        self.assertFalse(result["valid"] or result["actionMatches"] or result["packageMatches"])
        self.assertEqual(result["invalidReason"], "EXPIRED")
        self.assertIsNone(result["clientSignalsFailed"])

    @patch("assessment.assess", side_effect=TimeoutError)
    def test_malformed_request_and_backend_failure(self, submit):
        self.assertEqual(self.post({"token": "sample"}, "/assess/other"), (404, {}))
        self.assertEqual(self.post({"token": ""}), (400, {}))
        submit.assert_not_called()
        self.assertEqual(self.post({"token": "sample"}), (502, {}))


if __name__ == "__main__":
    unittest.main()
