import io
import json
import os
import sqlite3
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
import service
from service import application


class SupportTests(unittest.TestCase):
    def request(self, path, raw=b"", mime="application/json", origin=None, referer=None, host="dialbird.example"):
        status = []
        env = {
            "REQUEST_METHOD": "POST" if raw else "GET",
            "PATH_INFO": path,
            "CONTENT_TYPE": mime,
            "CONTENT_LENGTH": str(len(raw)),
            "HTTP_HOST": host,
            "wsgi.url_scheme": "https",
            "wsgi.input": io.BytesIO(raw),
        }
        if origin is not None:
            env["HTTP_ORIGIN"] = origin
        if referer is not None:
            env["HTTP_REFERER"] = referer
        body = application(env, lambda s, h: status.append(s))
        return int(status[0][:3]), b"".join(body)

    def test_policy_and_contact(self):
        service.policy.cache_clear()
        with patch("service.ET.parse", wraps=service.ET.parse) as parse_spy:
            code, body = self.request("/privacy")
            self.assertEqual(200, code)
            self.assertIn(b'id="contact"', body)
            self.assertIn(b"Updated December 26, 2026", body)
            self.assertIn(b"Family library on Android", body)
            self.assertIn(b"Cloudflare", body)
            self.assertIn(b"FormSubmit", body)
            self.assertIn(b'name="company"', body)
            self.assertIn(b"Retention and deletion", body)
            # Second GET /privacy must use cached policy without re-parsing XML.
            code2, body2 = self.request("/privacy")
            self.assertEqual(200, code2)
            self.assertEqual(body, body2)
            self.assertEqual(parse_spy.call_count, 1)
        self.assertEqual(404, self.request("/cases")[0])

    def test_delivery(self):
        with tempfile.TemporaryDirectory() as tmp:
            db = str(Path(tmp) / "private.sqlite")
            with patch.dict(os.environ, DIALBIRD_SUPPORT_DB=db):
                code, data = self.request("/api/feedback", b'{"message":"demo","diagnostics":"optional"}')
                self.assertEqual(code, 201)
                ref = json.loads(data)["reference"]
                code, response = self.request(
                    "/privacy",
                    b"email=test%40example.org&message=Delete+" + ref.encode() + b"&company=",
                    "application/x-www-form-urlencoded",
                    origin="https://dialbird.example",
                )
                self.assertEqual(code, 201)
                self.assertNotIn(ref.encode(), response)
                # Same-origin Referer is also accepted when Origin is omitted.
                code_ref, _ = self.request(
                    "/privacy",
                    b"email=test%40example.org&message=Referer+ok",
                    "application/x-www-form-urlencoded",
                    referer="https://dialbird.example/privacy",
                )
                self.assertEqual(code_ref, 201)
                con = sqlite3.connect(db)
                try:
                    self.assertEqual(con.execute("SELECT message,diagnostics,email FROM cases WHERE reference=?", (ref,)).fetchone(),
                                     ("demo", "optional", None))
                    self.assertEqual(con.execute("SELECT count(*) FROM cases").fetchone()[0], 3)
                finally:
                    con.close()

    def test_csrf_and_honeypot_enforcement(self):
        with tempfile.TemporaryDirectory() as tmp:
            db = str(Path(tmp) / "private.sqlite")
            with patch.dict(os.environ, DIALBIRD_SUPPORT_DB=db):
                form = b"email=test%40example.org&message=hello"
                # Missing or cross-origin Origin/Referer rejected on /privacy.
                self.assertEqual(403, self.request("/privacy", form, "application/x-www-form-urlencoded")[0])
                self.assertEqual(403, self.request("/privacy", form, "application/x-www-form-urlencoded", origin="https://evil.example")[0])
                self.assertEqual(403, self.request("/privacy", form, "application/x-www-form-urlencoded", referer="https://evil.example/form")[0])
                # Cross-origin Origin rejected on /api/feedback.
                self.assertEqual(403, self.request("/api/feedback", b'{"message":"hello"}', origin="https://evil.example")[0])
                # Filled company honeypot rejected with 400 and writes nothing.
                self.assertEqual(
                    400,
                    self.request(
                        "/privacy",
                        form + b"&company=botcorp",
                        "application/x-www-form-urlencoded",
                        origin="https://dialbird.example",
                    )[0],
                )
                self.assertFalse(Path(db).exists())

    def test_refuses_invalid_or_unstored_feedback(self):
        with patch.dict(os.environ, DIALBIRD_SUPPORT_DB=""):
            for raw in (b"[]", b"{}", b'{"message":" "}', b'{"message":1}', b"bad"):
                self.assertEqual(400, self.request("/api/feedback", raw)[0])
            self.assertEqual(413, self.request("/api/feedback", b"x" * 65537)[0])
            self.assertEqual(503, self.request("/api/feedback", b'{"message":"demo"}')[0])
