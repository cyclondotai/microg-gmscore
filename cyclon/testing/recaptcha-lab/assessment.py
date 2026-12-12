"""Loopback assessment endpoint for the Android lab APK. No Google credentials on the phone."""

import json
import os
import subprocess
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.error import HTTPError
from urllib.request import Request, urlopen

PACKAGE = "ai.cyclon.recaptchalab"
ACTION = "login"


def summarize(response):
    properties = response["tokenProperties"]
    risk = response.get("riskAnalysis", {})
    return {
        "valid": properties.get("valid"),
        "invalidReason": properties.get("invalidReason"),
        "packageMatches": properties.get("androidPackageName") == PACKAGE,
        "actionMatches": properties.get("action") == ACTION,
        "clientSignalsFailed": properties.get("clientSignalsFailed"),
        "score": risk.get("score"),
        "reasons": risk.get("reasons", []),
    }


def assess(project, site_key, token):
    access = subprocess.check_output(
        ["gcloud", "auth", "print-access-token", "--project", project],
        text=True, timeout=10,
    ).strip()
    event = {"token": token, "siteKey": site_key, "expectedAction": ACTION}
    request = Request(
        f"https://recaptchaenterprise.googleapis.com/v1/projects/{project}/assessments",
        data=json.dumps({"event": event}).encode(),
        headers={"Authorization": f"Bearer {access}", "Content-Type": "application/json",
                 "X-Goog-User-Project": project},
    )
    with urlopen(request, timeout=15) as result:
        return summarize(json.load(result))


class LabHandler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def setup(self):
        super().setup()
        self.connection.settimeout(5)

    def reply(self, data, status=200):
        body = json.dumps(data).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path == "/config":
            self.reply({"siteKey": self.server.site_key})
        else:
            self.reply({}, 404)

    def do_POST(self):
        if self.path != "/assess":
            return self.reply({}, 404)
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if not 0 < length <= 65536 or self.headers.get_content_type() != "application/json":
                raise ValueError
            token = json.loads(self.rfile.read(length))["token"]
            if not isinstance(token, str) or not token.strip():
                raise ValueError
        except (KeyError, ValueError, TypeError):
            return self.reply({}, 400)
        try:
            summary = assess(self.server.project, self.server.site_key, token)
        except HTTPError as exc:
            print(f"Assessment HTTP {exc.code}", flush=True)
            return self.reply({}, 502)
        except (OSError, ValueError, KeyError, subprocess.SubprocessError):
            print("Assessment unavailable. Check gcloud, the project and network.", flush=True)
            return self.reply({}, 502)
        print(json.dumps(summary), flush=True)
        self.reply(summary)


if __name__ == "__main__":
    with HTTPServer(("127.0.0.1", 8765), LabHandler) as server:
        server.project = os.environ["LAB_PROJECT"]
        server.site_key = os.environ["LAB_SITE_KEY"]
        print("Lab listening on 127.0.0.1 port 8765", flush=True)
        server.serve_forever()
