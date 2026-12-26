#!/usr/bin/env python3
"""Speed test server for IVI Speedtest. Python 3.8+, no dependencies.

    python3 server.py [port]        (default 8080)

Then set the server in the app, on both devices, to http://<this machine's IP>:8080
Run it on a wired machine: the server must be faster than the link you measure.
"""
import os
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

BLOCK = os.urandom(1 << 20)
MAX_BYTES = 100_000_000


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    disable_nagle_algorithm = True

    def do_GET(self):
        url = urlparse(self.path)
        try:
            size = int(parse_qs(url.query).get("bytes", ["0"])[0])
        except ValueError:
            size = -1
        if url.path != "/__down" or not 0 <= size <= MAX_BYTES:
            return self.reply(404)
        self.reply(200, size)
        view = memoryview(BLOCK)
        while size > 0:
            n = min(size, len(BLOCK))
            self.wfile.write(view[:n])
            size -= n

    def do_POST(self):
        left = int(self.headers.get("Content-Length", 0))
        while left > 0:
            data = self.rfile.read(min(left, 1 << 16))
            if not data:
                self.close_connection = True
                return
            left -= len(data)
        self.reply(200 if self.path == "/__up" else 404)

    def reply(self, code, length=0):
        self.send_response(code)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Length", str(length))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()

    def handle_one_request(self):
        try:
            super().handle_one_request()
        except (ConnectionError, TimeoutError):  # The app hangs up when time is over.
            self.close_connection = True

    def log_message(self, *args):
        pass


if __name__ == "__main__":
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 8080
    print(f"Listening on port {port}")
    ThreadingHTTPServer(("", port), Handler).serve_forever()
