#!/usr/bin/env python3
"""Tests for mac_gateway.py against a recording stand-in for Ollama.

Run from the repository root: python3 -I tools/field/test_mac_gateway.py
"""
import contextlib
import http.client
import inspect
import io
import json
import os
import socket
import struct
import subprocess
import sys
import threading
import time
import unittest
import urllib.request
from http.server import BaseHTTPRequestHandler
from unittest import mock

sys.dont_write_bytecode = True
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import mac_gateway  # noqa: E402

MODEL = "gemma4:26b"
MARKER = "SECRET-NOTE-TEXT"
ANSWER = b'{"message":{"content":"{}"}}'
PHONE_HOST = "my-mac.example.ts.net"
JSON_HEADERS = {"Content-Type": "application/json"}


class FakeOllama(BaseHTTPRequestHandler):
    """Records every request, then answers with the server's current reply."""

    def log_message(self, *args):
        pass

    def do_POST(self):
        body = self.rfile.read(int(self.headers["Content-Length"]))
        self.server.seen.append((self.path, dict(self.headers.items()), body))
        self.server.entered.release()
        self.server.gate.wait(10)
        status, headers, payload = self.server.reply
        self.send_response(status)
        for name, value in headers.items():
            self.send_header(name, value)
        self.end_headers()
        if self.server.drip:
            for byte in payload:
                self.wfile.write(bytes([byte]))
                time.sleep(0.05)
        else:
            self.wfile.write(payload)

    do_GET = do_POST


def start(server):
    threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.02}, daemon=True).start()
    return server


def fake_ollama():
    server = mac_gateway.LoopbackServer(("127.0.0.1", 0), FakeOllama)
    server.seen = []
    server.entered = threading.Semaphore(0)
    server.gate = threading.Event()
    server.gate.set()
    server.drip = False
    server.reply = (200, {"Content-Length": str(len(ANSWER))}, ANSWER)
    return start(server)


def chat(**overrides):
    body = {"model": MODEL, "stream": False, "messages": [{"role": "user", "content": MARKER}]}
    body.update(overrides)
    return body


class GatewayTest(unittest.TestCase):
    def setUp(self):
        # Nothing may reach the terminal, whatever a test sends.
        self.printed = io.StringIO()
        for redirect in (contextlib.redirect_stderr(self.printed), contextlib.redirect_stdout(self.printed)):
            redirect.__enter__()
            self.addCleanup(redirect.__exit__, None, None, None)
        self.ollama = self.closing(fake_ollama())
        self.addCleanup(self.ollama.gate.set)
        self.lines = []
        self.gateway = self.start_gateway()

    def tearDown(self):
        self.assertEqual("", self.printed.getvalue())
        self.assertNotIn("SECRET", "\n".join(self.lines))
        for line in self.lines:
            self.assertRegex(line, r"\A\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d [A-Z-]+ [A-Za-z0-9/_.?-]+ status=\d{3} in=\d+ out=\d+\Z")

    def closing(self, server):
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        return server

    def start_gateway(self, **options):
        upstream = "http://127.0.0.1:%d" % self.ollama.server_port
        return self.closing(start(mac_gateway.serve(
            0, upstream, [MODEL], allowed_hosts=[PHONE_HOST], log=self.lines.append, **options)))

    def call(self, body=None, path="/api/chat", method="POST", headers=JSON_HEADERS, gateway=None):
        """Status and body. Checks that any refusal is empty and repeats nothing of the note."""
        if body is not None and not isinstance(body, bytes):
            body = json.dumps(body).encode()
        connection = http.client.HTTPConnection("127.0.0.1", (gateway or self.gateway).server_port, timeout=10)
        try:
            connection.request(method, path, body=body, headers=headers)
            with connection.getresponse() as response:
                reply = response.read()
                if response.status != 200:
                    self.assertEqual(b"", reply)
                    self.assertNotIn("SECRET", str(response.headers) + response.reason)
                return response.status, reply
        finally:
            connection.close()

    def raw(self, data, gateway=None):
        """Everything the gateway sends back to these exact bytes."""
        with socket.create_connection(("127.0.0.1", (gateway or self.gateway).server_port), timeout=10) as client:
            client.sendall(data)
            received = b""
            while True:
                chunk = client.recv(65536)
                if not chunk:
                    return received
                received += chunk

    def assert_refused(self, status, body, **options):
        self.assertEqual((status, b""), self.call(body, **options), str(body)[-120:])
        self.assertEqual([], self.ollama.seen)

    def forwarded(self, body):
        """The JSON Ollama receives for this body."""
        self.ollama.seen.clear()
        self.assertEqual((200, ANSWER), self.call(body))
        self.assertEqual(1, len(self.ollama.seen))
        return json.loads(self.ollama.seen[0][2])

    # What is forwarded

    def test_ollama_receives_exactly_the_validated_fields(self):
        schema = {"type": "object", "properties": {"hours": {"type": "number"}}, "required": ["hours"]}
        messages = [{"role": "system", "content": "Extract \u00e9 \U0001f600"}, {"role": "user", "content": MARKER}]
        body = {"model": MODEL, "stream": False, "think": True, "format": schema,
                "options": {"temperature": 0, "num_ctx": 4096, "num_gpu": 99, "stop": ["x"]}, "messages": messages}
        headers = {"Content-Type": "application/json", "Host": PHONE_HOST, "Authorization": "Bearer t", "Cookie": "c=1"}
        self.assertEqual((200, ANSWER), self.call(body, headers=headers))
        self.assertEqual(1, len(self.ollama.seen))
        path, sent_headers, sent = self.ollama.seen[0]
        self.assertEqual("/api/chat", path)
        self.assertEqual({"model": MODEL, "stream": False, "think": False, "format": schema,
                          "options": {"temperature": 0, "num_ctx": 4096, "num_predict": 4096}, "messages": messages}, json.loads(sent))
        self.assertEqual({"Host": "127.0.0.1:%d" % self.ollama.server_port, "Accept-Encoding": "identity",
                          "Content-Length": str(len(sent)), "Content-Type": "application/json"}, sent_headers)

    def test_optional_fields_default_safely_and_think_is_always_false(self):
        default_opts = {"num_ctx": 8192, "num_predict": 4096}
        self.assertEqual(chat(think=False, options=default_opts), self.forwarded(chat()))
        self.assertEqual(chat(think=False, options=default_opts), self.forwarded(chat(options={})))

    def test_options_are_clamped(self):
        for given, sent in (
            ({"temperature": 9, "num_ctx": 10 ** 30, "num_predict": 99999},
             {"temperature": 2, "num_ctx": 8192, "num_predict": 4096}),
            ({"temperature": -1.5, "num_ctx": -1, "num_predict": 0},
             {"temperature": 0, "num_ctx": 512, "num_predict": 1}),
            ({"temperature": 0.7, "num_ctx": 512, "num_predict": 1024},
             {"temperature": 0.7, "num_ctx": 512, "num_predict": 1024}),
        ):
            self.assertEqual(sent, self.forwarded(chat(options=given))["options"])
        self.assertEqual({"temperature": 2, "num_ctx": 8192, "num_predict": 4096}, self.forwarded(
            json.dumps(chat(options={"temperature": 7})).replace("7}", "1e999}").encode())["options"])

    def test_multi_turn_chat_with_assistant_role_passes_and_strips_extra_options(self):
        messages = [
            {"role": "system", "content": "Answer from the vault notes."},
            {"role": "user", "content": "First question"},
            {"role": "assistant", "content": "First answer"},
            {"role": "user", "content": MARKER},
        ]
        body = {
            "model": MODEL,
            "stream": False,
            "think": False,
            "options": {"temperature": 0.5, "num_ctx": 8192, "num_predict": 1024, "keep_alive": "1h"},
            "messages": messages,
        }
        sent = self.forwarded(body)
        self.assertEqual(messages, sent["messages"])
        self.assertEqual({"temperature": 0.5, "num_ctx": 8192, "num_predict": 1024}, sent["options"])

    def test_the_note_does_not_go_to_a_configured_proxy(self):
        proxy = self.closing(fake_ollama())
        url = "http://127.0.0.1:%d" % proxy.server_port
        names = ("http_proxy", "HTTP_PROXY", "https_proxy", "HTTPS_PROXY", "all_proxy", "ALL_PROXY")
        with mock.patch.dict(os.environ, {name: url for name in names}):
            os.environ.pop("no_proxy", None)
            os.environ.pop("NO_PROXY", None)
            # Control: urllib, which the gateway used to use, does go to this proxy.
            urllib.request.urlopen("http://127.0.0.1:%d/control" % self.ollama.server_port, data=b"x", timeout=10).close()
            self.assertEqual((1, 0), (len(proxy.seen), len(self.ollama.seen)))
            proxy.seen.clear()
            self.assertEqual((200, ANSWER), self.call(chat()))
        self.assertEqual([], proxy.seen)
        self.assertEqual(1, len(self.ollama.seen))

    # What is refused

    def test_refuses_keys_that_ollama_could_read_differently(self):
        good = json.dumps(chat())[1:]
        for extra in ('"Model":"other",', '"model":"other",', '"MODEL":"%s",' % MODEL, '"\\u006dodel":"other",',
                      '"\u017ftream":true,', '"format":{"a":{"b":1,"B":2}},', '"format":{"a":[{"b":1,"b":1}]},',
                      '"options":{"num_ctx":1,"Num_Ctx":2},'):
            self.assert_refused(400, ("{" + extra + good).encode())
        self.assert_refused(400, (json.dumps(chat())[:-1] + ',"Model":"other"}').encode())
        self.assert_refused(400, json.dumps(chat()).replace('"model"', '"Model"').encode())

    def test_refuses_every_other_top_level_key(self):
        for key in ("keep_alive", "tools", "images", "raw", "template", "system", "prompt", "logprobs", MARKER):
            self.assert_refused(400, chat(**{key: []}))

    def test_refuses_other_models_and_disallowed_streaming(self):
        for body in (
            chat(model="other"),
            chat(model=MODEL.upper()),
            chat(model=""),
            chat(stream=True, format={"type": "object"}),
        ):
            self.assert_refused(403, body)
        for key in ("model", "stream"):
            body = chat()
            del body[key]
            self.assert_refused(403, body)

    def test_streaming_chat_forwards_ndjson_and_enforces_size_and_timeout_caps(self):
        ndjson = (
            b'{"message":{"role":"assistant","content":"Hel"},"done":false}\n'
            b'{"message":{"role":"assistant","content":"lo"},"done":true,"prompt_eval_count":5,"eval_count":2}\n'
        )
        self.ollama.reply = (200, {"Content-Type": "application/x-ndjson", "Content-Length": str(len(ndjson))}, ndjson)
        status, reply = self.call(chat(stream=True))
        self.assertEqual(200, status)
        self.assertEqual(ndjson, reply)
        self.assertTrue(json.loads(self.ollama.seen[-1][2])["stream"])

        # Upstream 404 before headers returns empty 404.
        self.ollama.reply = (404, {}, b"SECRET")
        self.assertEqual((404, b""), self.call(chat(stream=True)))

        # Oversized stream aborts chunked framing (IncompleteRead on client).
        too_big = b"x" * (mac_gateway.MAX_RESPONSE + 100)
        self.ollama.reply = (200, {"Content-Length": str(len(too_big))}, too_big)
        with self.assertRaises(http.client.IncompleteRead):
            self.call(chat(stream=True))

    def test_refuses_invalid_message_role_sequences(self):
        user = {"role": "user", "content": MARKER}
        assistant = {"role": "assistant", "content": "ok"}
        system = {"role": "system", "content": "rules"}
        for bad_messages in (
            [system],
            [assistant],
            [user, assistant],
            [user, system, user],
            [system, system, user],
        ):
            self.assert_refused(400, chat(messages=bad_messages))

    def test_refuses_wrong_types(self):
        user = {"role": "user", "content": MARKER}
        for body in (
            [], "text", None, 1,
            chat(model=["m"]), chat(model={}), chat(model=None), chat(stream=0), chat(stream="false"), chat(stream=None),
            chat(think="no"), chat(think=0), chat(think=None), chat(format="json"), chat(format=[]), chat(format=None),
            chat(options=[]), chat(options=None), chat(options={"temperature": True}), chat(options={"temperature": "1"}),
            chat(options={"num_ctx": True}), chat(options={"num_ctx": 4096.0}), chat(options={"num_ctx": None}),
            chat(options={"num_predict": True}), chat(options={"num_predict": 512.5}), chat(options={"num_predict": "10"}),
            chat(messages=None), chat(messages={}), chat(messages=[]), chat(messages=[user] * 65), chat(messages=["x"]),
            chat(messages=[[]]), chat(messages=[{"role": "user"}]), chat(messages=[{"content": MARKER}]),
            chat(messages=[dict(user, images=[])]), chat(messages=[dict(user, role="tool")]),
            chat(messages=[dict(user, role=["user"])]), chat(messages=[dict(user, content=[MARKER])]),
            chat(messages=[user, dict(user, content=None)]),
        ):
            self.assert_refused(400, json.dumps(body).encode())
        body = chat()
        del body["messages"]
        self.assert_refused(400, body)
        self.assertEqual(64, len(self.forwarded(chat(messages=[user] * 64))["messages"]))

    def test_refuses_input_that_breaks_the_parser(self):
        note = json.dumps(chat()).encode()
        deep = b'{"a":' * 40000 + b"1" + b"}" * 40000
        for body in (b"", b"{not json", MARKER.encode(), b"[" * 200000, deep, note[:-1] + b',"format":' + deep + b"}",
                     note[:-1] + b',"format":{"a":NaN}}', note[:-1] + b',"format":{"a":1e999}}',
                     note[:-1] + b',"options":{"temperature":Infinity}}',
                     b"\xff\xfe" + note, b"\xef\xbb\xbf" + note, note.replace(b"SECRET", b"\xff"), json.dumps(chat()).encode("utf-16")):
            self.assert_refused(400, body)
        # Newer Pythons refuse to parse such a number; older ones parse it and it is clamped.
        huge = note[:-1] + b',"options":{"num_ctx":' + b"9" * 5000 + b"}}"
        self.assertIn(self.call(huge)[0], (200, 400))
        for levels, status in ((mac_gateway.MAX_DEPTH, 200), (mac_gateway.MAX_DEPTH + 1, 400)):
            schema = b'{"a":' * (levels - 1) + b"{}" + b"}" * (levels - 1)
            self.assertEqual(status, self.call(note[:-1] + b',"format":' + schema + b"}")[0], levels)

    def test_refuses_other_paths_and_methods(self):
        for path in ("/", "/api/pull", "/api/delete", "/api/generate", "/api/chat/", "//api/chat", "/api/chat?x=1",
                     "/API/chat", "/v1/chat/completions", "http://127.0.0.1/api/chat"):
            self.assert_refused(404, chat(), path=path)
        for path in ("/api/tags", "/api/chat", "/?x"):
            self.assert_refused(404, None, path=path, method="GET")
        for method in ("DELETE", "PUT", "PATCH", "HEAD", "OPTIONS"):
            self.assert_refused(405, chat(), method=method)
        self.assert_refused(501, chat(), method="SECRETMETHOD")

    def test_requires_a_json_content_type(self):
        for value in ("application/json", "Application/JSON; Charset=UTF-8", 'application/json;charset="utf-8"'):
            self.assertEqual(200, self.call(chat(), headers={"Content-Type": value})[0], value)
        self.ollama.seen.clear()
        self.assert_refused(415, chat(), headers={})
        for value in ("text/plain", "application/x-www-form-urlencoded", "application/jsonp", "application/json; charset=latin-1",
                      "application/json; x=y", "text/plain; application/json"):
            self.assert_refused(415, chat(), headers={"Content-Type": value})

    def test_refuses_any_origin(self):
        for origin in ("https://evil.example", "null", "http://localhost", ""):
            headers = dict(JSON_HEADERS, Origin=origin)
            self.assert_refused(403, chat(), headers=headers)
            self.assert_refused(403, None, path="/", method="GET", headers=headers)

    def test_checks_the_host_header(self):
        root = {"path": "/", "method": "GET"}
        for host in ("localhost", "LOCALHOST:11435", "127.0.0.1:1", PHONE_HOST, PHONE_HOST.upper() + ":443"):
            self.assertEqual((200, b"skein field gateway\n"), self.call(headers={"Host": host}, **root), host)
        for host in ("evil.example", "localhost.evil.example", PHONE_HOST + ".evil.example", "localhost:x", "a@localhost",
                     "localhost,evil.example", "[::1]:80", ""):
            self.assert_refused(421, None, headers={"Host": host}, **root)
            self.assert_refused(421, chat(), headers=dict(JSON_HEADERS, Host=host))
        for request in (b"GET / HTTP/1.1\r\n\r\n", b"GET / HTTP/1.1\r\nHost: localhost\r\nHost: evil.example\r\n\r\n"):
            self.assertTrue(self.raw(request).startswith(b"HTTP/1.1 421 "))

    def test_refuses_a_declared_oversized_body_without_waiting_for_it(self):
        for length in (mac_gateway.MAX_REQUEST + 1, 10 ** 12, "9" * 5000):
            self.assert_refused(413, None, headers=dict(JSON_HEADERS, **{"Content-Length": str(length)}))

    def test_requires_a_plain_content_length(self):
        for framing in (b"", b"Content-Length: -1\r\n", b"Content-Length: +5\r\n", b"Content-Length: 1_0\r\n",
                        b"Content-Length: 5\r\nContent-Length: 6\r\n",
                        b"Content-Length: 5\r\nTransfer-Encoding: chunked\r\n", b"Transfer-Encoding: chunked\r\n"):
            reply = self.raw(b"POST /api/chat HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n" + framing + b"\r\n")
            self.assertTrue(reply.startswith(b"HTTP/1.1 411 "), framing)

    # Trouble with the client or with Ollama

    def test_malformed_http_is_refused_without_quoting_it(self):
        for request in (b"SECRET\r\n\r\n", b"GET / SECRET\r\n\r\n", b"SECRET SECRET SECRET SECRET\r\n\r\n", b"GET / HTTP/9.9\r\n\r\n",
                        b"GET /\r\n\r\n", b"GET /" + b"a" * 70000 + b" HTTP/1.1\r\n\r\n",
                        b"GET / HTTP/1.1\r\nSECRET: " + b"a" * 70000 + b"\r\n\r\n",
                        b"GET / HTTP/1.1\r\n" + b"SECRET: 1\r\n" * 200 + b"\r\n"):
            try:
                reply = self.raw(request)
            except ConnectionError:  # bytes left unread by the parser reset the connection
                continue
            head, _, body = reply.partition(b"\r\n\r\n")
            self.assertRegex(head, rb"\AHTTP/1\.1 [45]\d\d ")
            self.assertEqual(b"", body)
            self.assertNotIn(b"SECRET", reply)
        self.assertEqual(200, self.call(chat())[0])

    def test_a_client_that_disappears_is_survived_silently(self):
        head = b"POST /api/chat HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: 500\r\n\r\n"
        for sent in (b"", b"POST /api", head, head + MARKER.encode()):
            client = socket.create_connection(("127.0.0.1", self.gateway.server_port), timeout=10)
            client.sendall(sent)
            client.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0))  # close with a reset
            client.close()
        self.assertEqual(200, self.call(chat())[0])
        self.assertEqual(1, len(self.ollama.seen))

    def test_a_stalled_client_is_dropped(self):
        self.assertEqual(30, self.gateway.RequestHandlerClass.timeout)
        gateway = self.start_gateway()
        gateway.RequestHandlerClass.timeout = 0.3
        self.assertEqual(b"", self.raw(b"POST /api/chat HTTP/1.1\r\nHost: local", gateway))
        reply = self.raw(b"POST /api/chat HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n"
                         b"Content-Length: 500\r\n\r\n" + MARKER.encode(), gateway)
        self.assertTrue(reply.startswith(b"HTTP/1.1 400 "))
        self.assertNotIn(b"SECRET", reply)
        self.assertEqual([], self.ollama.seen)

    def test_a_third_request_in_flight_gets_503_and_slots_are_returned(self):
        self.ollama.reply = (500, {}, b"")
        for _ in range(3):
            self.assertEqual(502, self.call(chat())[0])
            self.assertTrue(self.ollama.entered.acquire(timeout=10))
        self.ollama.reply = (200, {}, ANSWER)
        self.ollama.gate.clear()
        results = []
        threads = [threading.Thread(target=lambda: results.append(self.call(chat()))) for _ in range(2)]
        for thread in threads:
            thread.start()
        for _ in threads:
            self.assertTrue(self.ollama.entered.acquire(timeout=10))
        self.assertEqual((503, b""), self.call(chat()))
        self.ollama.gate.set()
        for thread in threads:
            thread.join(10)
        self.assertEqual([(200, ANSWER)] * 2, results)
        self.assertEqual(200, self.call(chat())[0])

    def test_upstream_failures_become_an_empty_502(self):
        detail = MARKER.encode()
        too_big = b"x" * (mac_gateway.MAX_RESPONSE + 1)
        for reply in ((500, {}, detail), (503, {}, detail), (204, {}, b""), (200, {}, too_big),
                      (200, {"Content-Length": str(len(too_big))}, too_big), (200, {"Content-Length": "500"}, detail),
                      (200, {"Transfer-Encoding": "chunked"}, b"zz\r\n" + detail)):
            self.ollama.reply = reply
            self.assertEqual((502, b""), self.call(chat()), reply[:2])
        largest = b"x" * mac_gateway.MAX_RESPONSE
        self.ollama.reply = (200, {}, largest)
        self.assertEqual((200, largest), self.call(chat()))

    def test_upstream_4xx_keeps_its_status_but_not_its_body(self):
        for status in (400, 404, 429):
            self.ollama.reply = (status, {"X-Detail": MARKER}, MARKER.encode())
            self.assertEqual((status, b""), self.call(chat()))

    def test_redirects_are_not_followed(self):
        other = self.closing(fake_ollama())
        for status in (301, 302, 303, 307, 308):
            self.ollama.reply = (status, {"Location": "http://127.0.0.1:%d/api/chat" % other.server_port, "Content-Length": "0"}, b"")
            self.assertEqual((502, b""), self.call(chat()))
        self.assertEqual([], other.seen)

    def test_an_unreachable_ollama_is_a_502(self):
        with socket.socket() as unused:
            unused.bind(("127.0.0.1", 0))
            port = unused.getsockname()[1]
        gateway = self.closing(start(mac_gateway.serve(0, "http://127.0.0.1:%d" % port, [MODEL], log=self.lines.append)))
        self.assertEqual((502, b""), self.call(chat(), gateway=gateway))

    def test_the_upstream_timeout_covers_silence_and_a_slow_drip(self):
        self.assertEqual(170, inspect.signature(mac_gateway.serve).parameters["timeout"].default)
        gateway = self.start_gateway(timeout=0.3)
        self.ollama.gate.clear()
        self.assertEqual((502, b""), self.call(chat(), gateway=gateway))
        self.ollama.gate.set()
        self.ollama.drip = True
        self.ollama.reply = (200, {"Content-Length": "100"}, b"x" * 100)  # 5 s in all, never 0.3 s apart
        began = time.monotonic()
        self.assertEqual((502, b""), self.call(chat(), gateway=gateway))
        self.assertLess(time.monotonic() - began, 3)

    # The log, the bind address and startup

    def test_the_log_is_one_line_of_sizes(self):
        self.ollama.reply = (200, {}, b"SECRET-ANSWER")
        body = json.dumps(chat()).encode()
        self.assertEqual(200, self.call(body)[0])
        self.assertEqual(415, self.call(body, headers={})[0])
        self.assertEqual(404, self.call(body, path="/api/x?" + MARKER)[0])
        self.assertEqual(["POST /api/chat status=200 in=%d out=13" % len(body), "POST /api/chat status=415 in=0 out=0",
                          "POST /api/x status=404 in=0 out=0"], [line.split(" ", 1)[1] for line in self.lines])

    def test_binds_to_loopback_without_a_dns_lookup(self):
        with mock.patch("socket.getfqdn", side_effect=AssertionError("reverse DNS lookup")):
            gateway = self.start_gateway()
        self.assertEqual("127.0.0.1", gateway.server_address[0])

    def test_startup_refuses_cloud_models_and_other_upstreams(self):
        for name in ("gpt-oss:120b-cloud", "qwen3:cloud", "Some-Model:Cloud", "thing-cloud", "foo-cloud:latest", "a:b:cloudy"):
            self.assertTrue(mac_gateway.is_cloud_model(name), name)
        for name in (MODEL, "cloud-notes", "cloud/model:26b"):
            self.assertFalse(mac_gateway.is_cloud_model(name), name)
        self.assertEqual(11434, mac_gateway.upstream_port("http://127.0.0.1:11434"))
        bad_upstreams = ("http://127.0.0.1", "http://127.0.0.1:", "http://127.0.0.1:0", "http://127.0.0.1:99999", "https://127.0.0.1:1",
                         "http://127.0.0.1:1/", "http://127.0.0.1:80@evil.example", "http://127.0.0.1:1\n", "http://localhost:1")
        for upstream in bad_upstreams:
            with self.assertRaises(ValueError, msg=upstream):
                mac_gateway.upstream_port(upstream)
        for arguments, message in (
            (["--model", MODEL, "--model", "qwen3:cloud"], "qwen3:cloud looks like an Ollama cloud model"),
            (["--model", MODEL, "--upstream", "http://127.0.0.1:80@evil.example"], "upstream must be http://127.0.0.1:<port>"),
            (["--model", MODEL, "--allow-host", "https://" + PHONE_HOST], "--allow-host takes a bare host name"),
        ):
            result = subprocess.run([sys.executable, "-I", mac_gateway.__file__, "--port", "0"] + arguments,
                                    capture_output=True, text=True, timeout=20)
            self.assertEqual(1, result.returncode)
            self.assertIn(message, result.stderr)
            self.assertNotIn("Traceback", result.stderr)


if __name__ == "__main__":
    unittest.main()
