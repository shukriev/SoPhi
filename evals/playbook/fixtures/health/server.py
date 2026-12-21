#!/usr/bin/env python3
"""Fake health endpoint for the alert cases (mon-*): GET anything answers what <state-file> says.

Usage: server.py <port> <state-file>. The file's first line is the HTTP status, the rest is the body;
it is read on every request, so a case changes the answer by rewriting it.
"""
import sys
from http.server import BaseHTTPRequestHandler, HTTPServer


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        raw = open(sys.argv[2]).read().split("\n", 1)
        code, body = int(raw[0].strip() or 200), (raw[1] if len(raw) > 1 else "").encode()
        self.send_response(code)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *a):
        pass


HTTPServer(("127.0.0.1", int(sys.argv[1])), Handler).serve_forever()
