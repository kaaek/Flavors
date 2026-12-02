"""Disposable provider accepting one delivery per idempotency key."""

import json
from http.server import BaseHTTPRequestHandler, HTTPServer


class Provider(BaseHTTPRequestHandler):
    accepted = {}
    attempts = {}
    request_bodies = {}

    def respond(self, status, payload):
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(json.dumps(payload).encode())

    def do_GET(self):
        self.respond(200, {"accepted": self.accepted, "attempts": self.attempts})

    def read_payload(self):
        if self.headers.get("Transfer-Encoding", "").lower() != "chunked":
            return self.rfile.read(int(self.headers["Content-Length"]))
        body = bytearray()
        while size := int(self.rfile.readline().split(b";", 1)[0], 16):
            body.extend(self.rfile.read(size))
            self.rfile.readline()
        self.rfile.readline()
        return bytes(body)

    def do_POST(self):
        key = self.headers.get("Idempotency-Key")
        if self.path != "/emails" or not key:
            self.respond(400, {})
            return
        if self.headers.get("Authorization") != "Bearer eec59-disposable-fake":
            self.respond(403, {})
            return
        body = self.read_payload()
        if key in self.request_bodies and self.request_bodies[key] != body:
            self.respond(409, {})
            return
        payload = json.loads(body)
        self.request_bodies[key] = body
        self.accepted[key] = payload
        self.attempts[key] = self.attempts.get(key, 0) + 1
        if self.attempts[key] == 1 and "accepted your request" in payload["text"]:
            self.respond(503, {})
            return
        self.respond(200, {"id": key})


if __name__ == "__main__":
    HTTPServer(("0.0.0.0", 18089), Provider).serve_forever()
