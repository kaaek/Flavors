"""A small browser-like HTTP client: cookies, the CSRF double-submit header, and the token refresh the SPA does.

The platform keeps the login in cookies (identity's 5-minute access token, a refresh token sent only to /api/auth) and
checks CSRF on every POST, PUT and DELETE: the XSRF-TOKEN cookie must come back in the X-XSRF-TOKEN header
(libs/platform PlatformSecurityConfiguration, `csrf.spa()`). Redirects are not followed, so a step can check them.
"""
import http.cookiejar
import json
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

from .results import Fail


class Response:
    def __init__(self, status, text, headers):
        self.status = status
        self.text = text
        self.headers = headers

    def json(self):
        try:
            return json.loads(self.text) if self.text.strip() else None
        except ValueError:
            return None

    def short(self):
        return " ".join(self.text.split())[:300]


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


class Session:
    def __init__(self, base_url, name="anonymous"):
        self.base_url = base_url.rstrip("/")
        self.name = name
        self.jar = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar), _NoRedirect())

    def prime(self):
        """Picks up the XSRF-TOKEN cookie (any answer sets it, a 401 too), before the first POST of this session."""
        self.request("GET", "/api/me")

    def has_cookie(self, name):
        return any(cookie.name == name for cookie in self.jar)

    def _csrf(self):
        for cookie in self.jar:
            if cookie.name == "XSRF-TOKEN":
                return urllib.parse.unquote(cookie.value)
        return None

    def _send(self, method, path, body=None, headers=None, raw=None, content_type=None):
        headers = dict(headers or {})
        data = raw
        if body is not None:
            data = json.dumps(body).encode()
            content_type = "application/json"
        if content_type:
            headers["Content-Type"] = content_type
        headers.setdefault("Accept", "application/json")
        token = self._csrf()
        if method not in ("GET", "HEAD") and token:
            headers["X-XSRF-TOKEN"] = token
        req = urllib.request.Request(self.base_url + path, data=data, method=method, headers=headers)
        try:
            with self.opener.open(req, timeout=30) as response:
                return Response(response.status, response.read().decode(errors="replace"), dict(response.headers))
        except urllib.error.HTTPError as e:
            return Response(e.code, e.read().decode(errors="replace"), dict(e.headers))
        except (urllib.error.URLError, OSError) as e:
            # Status 0: nothing answered (gateway down, port-forward not running, ...).
            return Response(0, f"no answer from {self.base_url}: {e}", {})

    def request(self, method, path, body=None, headers=None, raw=None, content_type=None):
        result = self._send(method, path, body, headers, raw, content_type)
        # The access token lives 5 minutes and the run is longer. Like the SPA: on a 401, refresh once and repeat.
        if result.status == 401 and not path.startswith("/api/auth/") and self.has_cookie("flavors_refresh"):
            if self._send("POST", "/api/auth/refresh").status == 200:
                result = self._send(method, path, body, headers, raw, content_type)
        return result

    def call(self, method, path, body=None, expect=(200,), **kw):
        """The request, which must answer one of `expect`; returns the parsed JSON body (None if empty)."""
        r = self.request(method, path, body, **kw)
        if r.status not in expect:
            raise Fail(f"{self.name}: {method} {path} -> {r.status}: {r.short()}")
        return r.json()


def multipart(parts):
    """Encodes multipart/form-data. parts: (field name, file name, content type, bytes). Returns (body, content type)."""
    boundary = "----flavors-e2e-" + uuid.uuid4().hex
    chunks = []
    for name, filename, ctype, data in parts:
        chunks.append(f"--{boundary}\r\nContent-Disposition: form-data; name=\"{name}\"; filename=\"{filename}\"\r\n"
                      f"Content-Type: {ctype}\r\n\r\n".encode() + data + b"\r\n")
    chunks.append(f"--{boundary}--\r\n".encode())
    return b"".join(chunks), f"multipart/form-data; boundary={boundary}"


def poll(description, check, timeout, interval=3.0):
    """Calls check() until it returns something true; returns it. Fails after `timeout` seconds with the last value."""
    deadline = time.time() + timeout
    last = None
    while True:
        last = check()
        if last:
            return last
        if time.time() >= deadline:
            raise Fail(f"timed out after {timeout} s waiting for {description} (last seen: {last!r})")
        time.sleep(interval)
