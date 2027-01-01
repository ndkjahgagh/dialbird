"""Dialbird policy and feedback WSGI endpoint. Mount behind an HTTPS reverse proxy."""
from contextlib import closing
from functools import lru_cache
import html
import json
import os
from pathlib import Path
import sqlite3
from urllib.parse import parse_qs, urlsplit
from uuid import uuid4
import xml.etree.ElementTree as ET

RES = Path(__file__).resolve().parents[1] / "android/shared-ui/src/commonMain/composeResources/values/strings.xml"
MAX_BODY = 65536


@lru_cache(maxsize=1)
def policy():
    fields = {e.get("name"): e.text for e in ET.parse(RES).getroot().findall("string")}

    def text(key):
        return html.escape(fields["settings_privacy_" + key])

    page = [
        '<!doctype html><html lang="en"><meta charset="utf-8">',
        '<meta name="viewport" content="width=device-width, initial-scale=1">',
        '<title>Dialbird privacy policy</title>',
        '<style>body{font:1.1rem/1.6 system-ui;max-width:44rem;margin:auto;padding:1rem}'
        'label,input,textarea,button{font:inherit;display:block;margin-bottom:.7rem}'
        'input,textarea{width:96%;padding:.25rem}</style>',
        '<h1>Dialbird privacy policy</h1><p>Updated December 26, 2026</p>',
        '<section><h2>Family library on Android</h2>'
        '<p>In the Google Play build of Dialbird 3.9.1 starting with version code 392, you can open the Family '
        'library, try the sample or read this policy without giving an age or signing in. A child or anyone who '
        'skips the age check can use the offline library. Provider sign-in, network playback, Cast, voice search '
        'and support forms are outside that library.</p>'
        '<p>' + html.escape(fields["family_support_offline"]) + '</p>'
        '<p>Adults choose suitable videos and keep the family PIN private. The PIN protects access to the standard '
        'player and library management once configured. The library makes no requests to our support service. An '
        'adult\u2019s previously scheduled recordings, downloads or connected services may continue independently. '
        'Older installations may have different controls.</p>'
        '<p>Parents and guardians can use the form below to ask about a child\u2019s data or request its deletion. '
        'Do not include a child\u2019s name, date of birth, or credentials.</p></section>',
    ]
    for index in range(1, 6):
        page.append('<h2' + (' id="contact"' if index == 5 else '') + '>' + text(f"h{index}") + '</h2>')
        for n in ({4: (4, 5), 5: (6,)}.get(index, (index,))):
            page.append("<p>" + text(f"b{n}") + "</p>")
    page.append(
        '<p>Cloudflare hosts this site and processes submissions. We use Cloudflare D1 to store inquiries and '
        'feedback privately. To limit spam, we use a temporary identifier derived from your IP address that changes '
        'each hour. We do not save your IP address in the support database.</p>'
        '<p>FormSubmit sends the publisher an email alert with the type of request and a random case reference. '
        'The alert excludes your message, reply address and diagnostics.</p>'
        '<h3>Request deletion</h3>'
        '<p>An adult can enter a reply address below, choose a message such as \u201cPlease delete my case\u201d '
        'and include the case reference. We use these details to locate and verify the request. Support cases stay '
        'in the private inbox until removed. Deleting a case removes its message, any attached diagnostics and any '
        'reply address from that inbox. Copies on your device and records held separately by your own providers '
        'must be removed separately.</p>'
        '<form method="post" action="/privacy">'
        '<div hidden><label>Company <input name="company" autocomplete="off" tabindex="-1"></label></div>'
        '<label>Reply email'
        '<input name="email" type="email" required maxlength="254"></label>'
        '<label>Inquiry or deletion request, including any case reference'
        '<textarea name="message" required maxlength="2000" rows="6"></textarea></label>'
        '<button>Send inquiry</button></form></html>'
    )
    return "".join(page).encode("utf-8")


def _expected_origin(env):
    scheme = (env.get("HTTP_X_FORWARDED_PROTO") or env.get("wsgi.url_scheme") or "https").split(",")[0].strip().lower()
    host = (env.get("HTTP_HOST") or env.get("SERVER_NAME") or "").strip().lower()
    if not host or scheme not in ("http", "https"):
        return None
    port = str(env.get("SERVER_PORT") or "").strip()
    if ":" not in host and port and not ((scheme == "http" and port == "80") or (scheme == "https" and port == "443")):
        host = f"{host}:{port}"
    return f"{scheme}://{host}"


def _extract_origin(header_value):
    if not header_value or not isinstance(header_value, str):
        return None
    parsed = urlsplit(header_value.strip())
    if parsed.scheme.lower() not in ("http", "https") or not parsed.netloc:
        return None
    return f"{parsed.scheme.lower()}://{parsed.netloc.lower()}"


def _is_valid_csrf_origin(env, web):
    expected = _expected_origin(env)
    raw_origin = env.get("HTTP_ORIGIN")
    raw_referer = env.get("HTTP_REFERER")
    if raw_origin is not None:
        return expected is not None and _extract_origin(raw_origin) == expected
    if raw_referer is not None:
        return expected is not None and _extract_origin(raw_referer) == expected
    return not web


def store(filename, message, email, diagnostics):
    reference = uuid4().hex
    with closing(sqlite3.connect(filename, timeout=4)) as db, db:
        db.execute("""CREATE TABLE IF NOT EXISTS cases (
            reference TEXT PRIMARY KEY, submitted TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
            message TEXT NOT NULL, email TEXT, diagnostics TEXT)""")
        db.execute("INSERT INTO cases(reference, message, email, diagnostics) VALUES(?,?,?,?)",
                   (reference, message, email, diagnostics))
    return reference


def application(env, start_response):
    method = env["REQUEST_METHOD"]
    path = env["PATH_INFO"]
    def send(status, body=b"", mime="text/plain"):
        start_response(status, [("Content-Type", mime + "; charset=utf-8"),
                                ("Content-Length", str(len(body))), ("Cache-Control", "no-store"),
                                ("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'"),
                                ("X-Content-Type-Options", "nosniff")])
        return [] if method == "HEAD" else [body]
    if path == "/privacy" and method in ("GET", "HEAD"):
        return send("200 OK", policy(), "text/html")
    if path not in ("/privacy", "/api/feedback"):
        return send("404 Not Found")
    if method != "POST":
        return send("405 Method Not Allowed")
    web = path == "/privacy"
    if not _is_valid_csrf_origin(env, web):
        return send("403 Forbidden", b"Use the Dialbird contact form.")
    expected = "application/x-www-form-urlencoded" if web else "application/json"
    if env.get("CONTENT_TYPE", "").partition(";")[0].lower().strip() != expected:
        return send("415 Unsupported Media Type")
    try:
        length = int(env.get("CONTENT_LENGTH") or 0)
        if not 0 < length <= MAX_BODY:
            return send("413 Content Too Large")
        raw = env["wsgi.input"].read(length)
        if len(raw) != length:
            raise ValueError()
        data = raw.decode("utf-8")
        if web:
            body = parse_qs(data, keep_blank_values=True, strict_parsing=True, max_num_fields=3, errors="strict")
            if set(body) - {"email", "message", "company"}:
                raise ValueError()
            if len(body.get("email", [])) != 1 or len(body.get("message", [])) != 1 or len(body.get("company", [])) > 1:
                raise ValueError()
            if any(v for v in body.get("company", [])):
                raise ValueError()
            email, message = body["email"][0].strip(), body["message"][0].strip()
            diagnostics = None
            if len(email) > 254 or not all(email.partition("@")[::2]) or email.count("@") != 1 or any(c.isspace() for c in email):
                raise ValueError()
        else:
            body = json.loads(data)
            if not isinstance(body, dict) or set(body) - {"message", "diagnostics"}:
                raise ValueError()
            email, message, diagnostics = None, body["message"], body.get("diagnostics")
        if not isinstance(message, str) or not message.strip() or len(message) > 2000:
            raise ValueError()
        if diagnostics is not None and not isinstance(diagnostics, str):
            raise ValueError()
        for field in (message, email, diagnostics):
            if field:
                field.encode("utf8")
                if "\x00" in field:
                    raise ValueError()
    except (ValueError, KeyError, RecursionError):
        return send("400 Bad Request", b"Check your message and reply address.")
    try:
        filename = os.environ.get("DIALBIRD_SUPPORT_DB", "")
        if not Path(filename).is_absolute():
            return send("503 Service Unavailable")
        reference = store(filename, message, email, diagnostics)
    except sqlite3.Error:
        return send("503 Service Unavailable")
    if web:
        return send("201 Created", ("Inquiry received. Keep this case reference for deletion requests. " + reference).encode())
    return send("201 Created", json.dumps({"reference": reference}).encode(), "application/json")
