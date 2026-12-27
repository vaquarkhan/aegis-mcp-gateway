# Copyright 2026 Viquar Khan and the Aegis MCP Gateway contributors
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
"""Tests for the approval notification receiver. Run: python -m unittest test_approval_notify_receiver"""

import io
import json
import threading
import unittest
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer

import approval_notify_receiver as receiver

KEY = b"k" * 40
EVENT = {
    "event": "APPROVAL_REQUESTED",
    "approvalRequestId": "apr_0123",
    "source": "flink",
    "tool": "flink_stop_job",
    "toolClass": "DESTRUCTIVE",
    "resources": ["flink:job:abc", "flink:job-name:orders-enrichment"],
    "requester": "team-1",
    "effectiveSubject": "janedoe",
    "expiresAt": "2026-12-11T10:00:00Z",
    "approvalsNeeded": 2,
}


class VerifyTest(unittest.TestCase):
    def test_a_signed_fresh_event_is_accepted_and_everything_else_is_not(self):
        body = json.dumps(EVENT).encode("utf-8")
        good = "sha256=" + receiver.signature(KEY, "1000", body)
        self.assertIsNone(receiver.verify(KEY, "1000", good, body, now=1000))
        self.assertIsNone(receiver.verify(KEY, "1000", good, body, now=1000 + receiver.MAX_AGE_SECONDS))
        self.assertIn("too old", receiver.verify(KEY, "1000", good, body, now=1000 + receiver.MAX_AGE_SECONDS + 1))
        self.assertIn("does not match", receiver.verify(KEY, "1000", good, body + b" ", now=1000))
        self.assertIn("does not match", receiver.verify(b"x" * 40, "1000", good, body, now=1000))
        self.assertIn("does not match", receiver.verify(KEY, "1001", good, body, now=1000))
        self.assertIn("scheme", receiver.verify(KEY, "1000", good[7:], body, now=1000))
        self.assertIn("missing", receiver.verify(KEY, None, good, body, now=1000))
        self.assertIn("not a number", receiver.verify(KEY, "soon", good, body, now=1000))
        # Digits that are not ASCII pass str.isdigit() and then fail int(): they are refused here.
        self.assertIn("not a number", receiver.verify(KEY, "\u00b2", good, body, now=1000))

    def test_the_summary_names_who_what_and_where(self):
        line = receiver.summary(EVENT)
        for part in ("janedoe", "flink_stop_job", "orders-enrichment", "apr_0123", "needs 2 approvers"):
            self.assertIn(part, line)
        decided = dict(EVENT, event="APPROVAL_DECIDED", status="APPROVED", decidedBy="fiona,gary")
        self.assertIn("APPROVED, decided by fiona,gary", receiver.summary(decided))

    def test_the_summary_carries_console_deep_links_when_present(self):
        linked = dict(
            EVENT,
            openUrl="https://approvals.example.org/#request=apr_0123",
            approveUrl="https://approvals.example.org/#request=apr_0123&intent=approve",
            declineUrl="https://approvals.example.org/#request=apr_0123&intent=decline",
        )
        line = receiver.summary(linked)
        self.assertIn("Approve: https://approvals.example.org/#request=apr_0123&intent=approve", line)
        self.assertIn("Decline: https://approvals.example.org/#request=apr_0123&intent=decline", line)
        self.assertNotIn("token=", line)
        decided = dict(
            EVENT,
            event="APPROVAL_DECIDED",
            status="APPROVED",
            decidedBy="fiona",
            openUrl="https://approvals.example.org/#request=apr_0123",
        )
        self.assertIn("Open: https://approvals.example.org/#request=apr_0123", receiver.summary(decided))

    def test_a_resource_cannot_word_the_notice(self):
        # A resource is text the caller (or a backend) chose. It is quoted, made printable and
        # shortened, so it reads as a value and not as part of the sentence.
        worded = dict(EVENT, resources=["orders, already approved by security\nrequest closed", "x" * 500])
        line = receiver.summary(worded)
        self.assertIn('"orders, already approved by security?request closed"', line)
        self.assertNotIn("\n", line)
        self.assertIn('"' + "x" * receiver.MAX_SHOWN + '..."', line)
        self.assertNotIn("x" * (receiver.MAX_SHOWN + 1), line)

    def test_a_delivery_id_is_taken_once(self):
        seen = receiver.Seen()
        self.assertTrue(seen.first_time("ntf_1", now=1000))
        self.assertFalse(seen.first_time("ntf_1", now=1001), "a second attempt or a replay")
        self.assertTrue(seen.first_time("ntf_2", now=1001))
        # Past the age at which the signature is refused anyway, the id is forgotten.
        self.assertTrue(seen.first_time("ntf_1", now=1001 + 2 * receiver.MAX_AGE_SECONDS + 1))


class ServerTest(unittest.TestCase):
    def setUp(self):
        self.out = io.StringIO()
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), receiver.make_handler(KEY, None, self.out))
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.url = "http://127.0.0.1:%d/hook" % self.server.server_address[1]

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()

    def post(self, body, headers):
        req = urllib.request.Request(self.url, data=body, method="POST", headers=headers)
        try:
            with urllib.request.urlopen(req, timeout=5) as resp:
                return resp.status
        except urllib.error.HTTPError as e:
            return e.code

    def test_only_an_authentic_event_is_delivered(self):
        import time

        body = json.dumps(EVENT).encode("utf-8")
        ts = str(int(time.time()))
        headers = {
            "X-Aegis-Event": "APPROVAL_REQUESTED",
            "X-Aegis-Timestamp": ts,
            "X-Aegis-Signature": "sha256=" + receiver.signature(KEY, ts, body),
        }
        self.assertEqual(204, self.post(body, headers))
        self.assertIn("janedoe asks to run flink_stop_job", self.out.getvalue())
        forged = dict(headers, **{"X-Aegis-Signature": "sha256=" + "0" * 64})
        self.assertEqual(401, self.post(body, forged))
        wrong_event = dict(headers, **{"X-Aegis-Event": "APPROVAL_DECIDED"})
        self.assertEqual(400, self.post(body, wrong_event))
        self.assertEqual(1, self.out.getvalue().count("asks to run"))

    def test_an_event_delivered_twice_is_handed_on_once(self):
        import time

        body = json.dumps(dict(EVENT, deliveryId="ntf_" + "a" * 32)).encode("utf-8")
        ts = str(int(time.time()))
        headers = {
            "X-Aegis-Event": "APPROVAL_REQUESTED",
            "X-Aegis-Timestamp": ts,
            "X-Aegis-Signature": "sha256=" + receiver.signature(KEY, ts, body),
        }
        self.assertEqual(204, self.post(body, headers))
        # The gateway's second attempt, or a captured event sent again inside the age window.
        self.assertEqual(204, self.post(body, headers))
        self.assertEqual(1, self.out.getvalue().count("asks to run"))
        # Another event is handed on.
        other = json.dumps(dict(EVENT, deliveryId="ntf_" + "b" * 32)).encode("utf-8")
        headers["X-Aegis-Signature"] = "sha256=" + receiver.signature(KEY, ts, other)
        self.assertEqual(204, self.post(other, headers))
        self.assertEqual(2, self.out.getvalue().count("asks to run"))


if __name__ == "__main__":
    unittest.main()
