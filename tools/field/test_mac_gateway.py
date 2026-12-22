#!/usr/bin/env python3
"""Tests for mac_gateway.py against a recording stand-in for Ollama. Run: python3 -I test_mac_gateway.py"""
import json
import os
import sys
import threading
import unittest
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import mac_gateway  # noqa: E402


class FakeOllama(BaseHTTPRequestHandler):
    seen = []
    reply = (200, b'{"message":{"content":"{}"}}')

    def log_message(self, *args):
        pass

    def do_POST(self):
        body = self.rfile.read(int(self.headers["Content-Length"]))
        FakeOllama.seen.append((self.path, self.headers.get("Host"), body))
        status, payload = FakeOllama.reply
        self.send_response(status)
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)


class GatewayTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.ollama = ThreadingHTTPServer(("127.0.0.1", 0), FakeOllama)
        threading.Thread(target=cls.ollama.serve_forever, daemon=True).start()
        cls.lines = []
        cls.gateway = mac_gateway.serve(0, "http://127.0.0.1:%d" % cls.ollama.server_port, ["gemma4:26b"], log=cls.lines.append)
        threading.Thread(target=cls.gateway.serve_forever, daemon=True).start()
        cls.base = "http://127.0.0.1:%d" % cls.gateway.server_port

    def setUp(self):
        FakeOllama.seen.clear()
        FakeOllama.reply = (200, b'{"message":{"content":"{}"}}')
        self.lines.clear()

    def call(self, path="/api/chat", body=None, method="POST", headers=None):
        data = None if body is None else (body if isinstance(body, bytes) else json.dumps(body).encode())
        request = urllib.request.Request(self.base + path, data=data, method=method, headers=headers or {})
        try:
            with urllib.request.urlopen(request, timeout=10) as response:
                return response.status, response.read()
        except urllib.error.HTTPError as error:
            return error.code, error.read()

    def chat(self, **overrides):
        body = {"model": "gemma4:26b", "stream": False, "messages": [{"role": "user", "content": "SECRET-NOTE-TEXT"}]}
        body.update(overrides)
        return body

    def test_forwards_an_allowed_chat_unchanged_and_addresses_ollama_as_localhost(self):
        body = json.dumps(self.chat()).encode()
        status, reply = self.call(body=body, headers={"Host": "andrews-mac.example.ts.net"})
        self.assertEqual(200, status)
        self.assertEqual(b'{"message":{"content":"{}"}}', reply)
        self.assertEqual(1, len(FakeOllama.seen))
        path, host, forwarded = FakeOllama.seen[0]
        self.assertEqual("/api/chat", path)
        self.assertTrue(host.startswith("127.0.0.1:"))
        self.assertEqual(body, forwarded)

    def test_refuses_other_models_streaming_other_paths_and_other_methods_without_calling_ollama(self):
        self.assertEqual(403, self.call(body=self.chat(model="llama-other"))[0])
        self.assertEqual(403, self.call(body=self.chat(stream=True))[0])
        self.assertEqual(403, self.call(body=["not", "an", "object"])[0])
        self.assertEqual(400, self.call(body=b"{not json")[0])
        for path in ("/api/pull", "/api/delete", "/api/generate", "/api/tags", "/api/chat/", "/v1/chat/completions"):
            self.assertEqual(404, self.call(path=path, body=self.chat())[0], path)
        self.assertEqual(404, self.call(path="/api/tags", method="GET")[0])
        self.assertEqual(405, self.call(path="/api/chat", method="DELETE")[0])
        self.assertEqual(413, self.call(body=b" " * (mac_gateway.MAX_REQUEST + 1))[0])
        self.assertEqual([], FakeOllama.seen)

    def test_an_ollama_failure_or_oversized_answer_becomes_a_502_without_its_body(self):
        FakeOllama.reply = (500, b"internal detail")
        status, reply = self.call(body=self.chat())
        self.assertEqual((502, b""), (status, reply))
        FakeOllama.reply = (200, b"x" * (mac_gateway.MAX_RESPONSE + 1))
        self.assertEqual(502, self.call(body=self.chat())[0])

    def test_the_log_never_contains_the_note_or_the_answer(self):
        FakeOllama.reply = (200, b'{"message":{"content":"SECRET-ANSWER"}}')
        self.call(body=self.chat())
        self.assertEqual(1, len(self.lines))
        self.assertIn("status=200", self.lines[0])
        self.assertNotIn("SECRET", " ".join(self.lines))

    def test_binds_to_loopback_only(self):
        self.assertEqual("127.0.0.1", self.gateway.server_address[0])


if __name__ == "__main__":
    unittest.main()
