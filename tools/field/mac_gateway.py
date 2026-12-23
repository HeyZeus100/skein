#!/usr/bin/env python3
"""Skein Field's gateway on the Mac (skein-ot8k).

Ollama only answers requests addressed to localhost, and it offers every
operation (pull, delete, generate) to whoever can reach it. This gateway sits
in front of it and is the only thing the private network is pointed at:

  phone --HTTPS over Tailscale--> tailscale serve --> this (127.0.0.1) --> Ollama (127.0.0.1)

It forwards exactly one thing: POST /api/chat for an allowed model (non-streaming
for structured format extraction, and streaming NDJSON or non-streaming for plain
multi-turn chat). The client's bytes are never passed on; a new body is built
from the fields checked here. Everything else is refused with an empty body. It
never writes a request or response body anywhere; the log is one line per request
with the status and sizes.

Standard library only. Run:
  mac_gateway.py --model gemma4:26b --allow-host my-mac.example.ts.net
"""
import argparse
import http.client
import json
import re
import socketserver
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

MAX_REQUEST = 256 * 1024
MAX_RESPONSE = 1024 * 1024
MAX_MESSAGES = 64
MAX_DEPTH = 64  # levels in the output schema; how deep the parser itself goes depends on the Python version
DEFAULT_NUM_CTX = 8192
DEFAULT_NUM_PREDICT = 4096
UPSTREAM_TIMEOUT = 170  # the phone gives up at 180 s; the gateway must give up first
MAX_IN_FLIGHT = 2
LINGER = 2  # seconds spent discarding the unread body of a refused request

LOCAL_HOSTS = frozenset(["localhost", "127.0.0.1"])
CHAT_KEYS = frozenset(["model", "stream", "think", "format", "options", "messages"])
METHODS = frozenset(["GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS"])
JSON_TYPE = re.compile(r'application/json[ \t]*(;[ \t]*charset=("utf-8"|utf-8)[ \t]*)?', re.IGNORECASE)
HOST = re.compile(r"([a-z0-9.-]+)(:[0-9]+)?")


class Refused(Exception):
    """The request ends here with this status and an empty body."""

    def __init__(self, status):
        super().__init__(status)
        self.status = status


class LoopbackServer(ThreadingHTTPServer):
    """ThreadingHTTPServer without the reverse-DNS lookup of its own address.

    The stock server_bind calls socket.getfqdn, which on a Mac using Tailscale's
    DNS can block for half a minute before the port even starts listening.
    """

    daemon_threads = True

    def server_bind(self):
        socketserver.TCPServer.server_bind(self)
        self.server_name = "localhost"
        self.server_port = self.server_address[1]

    def handle_error(self, request, client_address):  # the default prints a traceback
        pass


def is_cloud_model(name):
    """Ollama runs models with these names on its own servers, not on this Mac."""
    name = name.lower()
    base, sep, tag = name.rpartition(":") if ":" in name else (name, "", "")
    return base.endswith("-cloud") or (bool(sep) and "cloud" in tag)


def upstream_port(upstream):
    match = re.fullmatch(r"http://127\.0\.0\.1:([0-9]{1,5})", upstream)
    if not match or not 1 <= int(match.group(1)) <= 65535:
        raise ValueError("upstream must be http://127.0.0.1:<port>")
    return int(match.group(1))


def _unambiguous_object(pairs):
    # Ollama matches keys ignoring case and lets the last one win, so two such
    # keys could mean one thing here and another there.
    if len({key.casefold() for key, _ in pairs}) != len(pairs):
        raise ValueError("ambiguous keys")
    return dict(pairs)


def _no_constant(name):
    raise ValueError("NaN and Infinity are not JSON")


def _is_shallow(value):
    level = [value]
    for _ in range(MAX_DEPTH):
        level = [child for node in level if isinstance(node, (dict, list))
                 for child in (node.values() if isinstance(node, dict) else node)]
        if not level:
            return True
    return False


def _require(condition, status=400):
    if not condition:
        raise Refused(status)


def build_chat(raw, models):
    """Return (body_bytes, stream_bool) to send to Ollama, made only from checked fields.

    Raises Refused, or any other exception for input that is not usable JSON.
    """
    request = json.loads(raw.decode("utf-8"), object_pairs_hook=_unambiguous_object, parse_constant=_no_constant)
    _require(isinstance(request, dict) and CHAT_KEYS.issuperset(request))

    model = request.get("model", "")
    _require(isinstance(model, str))
    _require(model in models, 403)
    _require("stream" in request, 403)
    stream = request["stream"]
    _require(isinstance(stream, bool))
    has_format = "format" in request
    # Structured format extraction stays non-streaming; plain multi-turn chat may stream NDJSON.
    _require(not (stream and has_format), 403)
    chat = {"model": model, "stream": stream}

    if "think" in request:
        _require(isinstance(request["think"], bool))
    chat["think"] = False

    if has_format:
        _require(isinstance(request["format"], dict) and _is_shallow(request["format"]))
        chat["format"] = request["format"]

    # Always enforce bounded context and generation token caps even when options are omitted.
    rebuilt_options = {
        "num_ctx": DEFAULT_NUM_CTX,
        "num_predict": DEFAULT_NUM_PREDICT,
    }
    if "options" in request:
        options = request["options"]
        _require(isinstance(options, dict))
        if "temperature" in options:
            temperature = options["temperature"]
            _require(isinstance(temperature, (int, float)) and not isinstance(temperature, bool))
            rebuilt_options["temperature"] = min(max(temperature, 0), 2)
        if "num_ctx" in options:
            num_ctx = options["num_ctx"]
            _require(isinstance(num_ctx, int) and not isinstance(num_ctx, bool))
            rebuilt_options["num_ctx"] = min(max(num_ctx, 512), 8192)
        if "num_predict" in options:
            num_predict = options["num_predict"]
            _require(isinstance(num_predict, int) and not isinstance(num_predict, bool))
            rebuilt_options["num_predict"] = min(max(num_predict, 1), 4096)
    chat["options"] = rebuilt_options

    messages = request.get("messages")
    _require(isinstance(messages, list) and 1 <= len(messages) <= MAX_MESSAGES)
    chat["messages"] = []
    for idx, message in enumerate(messages):
        _require(isinstance(message, dict) and set(message) == {"role", "content"})
        role = message["role"]
        _require(role in ("system", "user", "assistant") and isinstance(message["content"], str))
        # At most one leading system message; no mid-conversation system injection.
        if role == "system":
            _require(idx == 0)
        chat["messages"].append({"role": role, "content": message["content"]})
    # Conversation must always end with a user turn (no assistant prefill or system-only calls).
    _require(chat["messages"][-1]["role"] == "user")

    return json.dumps(chat, allow_nan=False).encode("ascii"), stream


def stream_ollama(port, body, timeout, handler, received):
    """Streams Ollama's NDJSON answer chunk-by-chunk, enforcing deadline and MAX_RESPONSE cap."""
    deadline = time.monotonic() + timeout
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=timeout)
    headers_sent = False
    total_out = 0
    try:
        connection.request("POST", "/api/chat", body=body, headers={"Content-Type": "application/json"})
        sock = connection.sock
        with connection.getresponse() as response:
            if 400 <= response.status < 500:
                raise Refused(response.status)
            _require(response.status == 200, 502)
            handler._begin_chunked(200, "application/x-ndjson")
            headers_sent = True
            while not response.isclosed():
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    return False, total_out
                sock.settimeout(remaining)
                chunk = response.read1(16384)
                if not chunk:
                    break
                if total_out + len(chunk) > MAX_RESPONSE:
                    return False, total_out
                total_out += len(chunk)
                handler._write_chunk(chunk)
            if response.length:
                return False, total_out
            handler._end_chunked()
            return True, total_out
    except Refused:
        if headers_sent:
            return False, total_out
        raise
    except Exception:
        if headers_sent:
            return False, total_out
        raise Refused(502) from None
    finally:
        connection.close()


def ask_ollama(port, body, timeout):
    """Ollama's answer. A direct connection: no proxy settings are read and no redirect is followed."""
    deadline = time.monotonic() + timeout
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=timeout)
    try:
        connection.request("POST", "/api/chat", body=body, headers={"Content-Type": "application/json"})
        sock = connection.sock  # the connection drops its reference once the response owns the socket
        with connection.getresponse() as response:
            if 400 <= response.status < 500:
                raise Refused(response.status)
            _require(response.status == 200, 502)
            answer = b""
            while len(answer) <= MAX_RESPONSE and not response.isclosed():
                remaining = deadline - time.monotonic()
                _require(remaining > 0, 502)
                sock.settimeout(remaining)
                chunk = response.read1(65536)
                if not chunk:
                    break
                answer += chunk
            # length is what is still owed: anything left means a cut-off or oversized answer
            _require(len(answer) <= MAX_RESPONSE and not response.length, 502)
            return answer
    except Refused:
        raise
    except Exception:
        raise Refused(502) from None
    finally:
        connection.close()


def make_handler(port, models, allowed_hosts, timeout, log, max_in_flight):
    upstream_timeout = timeout
    slots = threading.BoundedSemaphore(max_in_flight)

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"
        server_version = "SkeinFieldGateway"
        sys_version = ""
        timeout = 30  # seconds a client may stall before its thread is released

        def log_message(self, *args):  # the default logger prints the request line; ours prints less
            pass

        def handle(self):
            try:
                super().handle()
            except Exception:  # the client went away; there is nobody to answer
                pass

        def send_error(self, code, message=None, explain=None):
            # Called by the base class for malformed requests; its version quotes the request.
            self._send(int(code))

        def _log_line(self, status, received, sent):
            method = self.command if self.command in METHODS else "-"
            path = re.sub(r"[^A-Za-z0-9/_.-]", "?", getattr(self, "path", "-").split("?")[0][:40])
            log("%s %s %s status=%d in=%d out=%d" % (
                time.strftime("%Y-%m-%dT%H:%M:%S"), method, path, status, received, sent))

        def _send(self, status, body=b"", content_type="text/plain; charset=utf-8", received=0):
            self.close_connection = True
            self.request_version = "HTTP/1.1"  # may be unset after a malformed request line
            self._log_line(status, received, len(body))
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(body)

        def _begin_chunked(self, status, content_type):
            self.close_connection = True
            self.request_version = "HTTP/1.1"
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Transfer-Encoding", "chunked")
            self.send_header("Connection", "close")
            self.end_headers()

        def _write_chunk(self, chunk):
            self.wfile.write(("%x\r\n" % len(chunk)).encode("ascii"))
            self.wfile.write(chunk)
            self.wfile.write(b"\r\n")
            self.wfile.flush()

        def _end_chunked(self):
            self.wfile.write(b"0\r\n\r\n")
            self.wfile.flush()

        def _read(self, length, seconds):
            """Up to length bytes; fewer if the client stops or takes longer than this in total."""
            deadline = time.monotonic() + seconds
            data = bytearray()
            while len(data) < length:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    break
                self.connection.settimeout(remaining)
                try:
                    chunk = self.rfile.read1(min(length - len(data), 65536))
                except OSError:
                    break
                if not chunk:
                    break
                data += chunk
            self.connection.settimeout(self.timeout)
            return bytes(data)

        def _only(self, name):
            """The header's value, or "" unless it was sent exactly once."""
            values = self.headers.get_all(name, [])
            return values[0].strip() if len(values) == 1 else ""

        def _content_length(self):
            value = self._only("Content-Length")
            _require(re.fullmatch("[0-9]+", value) and "Transfer-Encoding" not in self.headers, 411)
            _require(len(value) <= 9 and int(value) <= MAX_REQUEST, 413)
            return int(value)

        def _answer(self):
            host = HOST.fullmatch(self._only("Host").lower())
            _require(host and (host.group(1) in LOCAL_HOSTS or host.group(1) in allowed_hosts), 421)
            _require("Origin" not in self.headers, 403)
            path = self.requestline.split()[1]  # self.path has had leading slashes merged
            if self.command == "GET":
                _require(path == "/", 404)
                return b"skein field gateway\n", "text/plain; charset=utf-8"
            _require(self.command == "POST", 405)
            _require(path == "/api/chat", 404)
            _require(JSON_TYPE.fullmatch(self._only("Content-Type")), 415)
            length = self._content_length()
            self.body_read = True
            raw = self._read(length, self.timeout)
            self.received = len(raw)
            _require(len(raw) == length)
            chat, stream = build_chat(raw, models)
            _require(slots.acquire(blocking=False), 503)
            try:
                if stream:
                    completed, sent = stream_ollama(port, chat, upstream_timeout, self, self.received)
                    self._log_line(200 if completed else 502, self.received, sent)
                    return None, None
                return ask_ollama(port, chat, upstream_timeout), "application/json"
            finally:
                slots.release()

        def _dispatch(self):
            self.received = 0
            self.body_read = False
            try:
                body, content_type = self._answer()
            except Refused as refusal:
                self._send(refusal.status, received=self.received)
            except Exception:  # upstream trouble is already a Refused(502), so this is the client's input
                self._send(400, received=self.received)
            else:
                if body is not None:
                    self._send(200, body, content_type, received=self.received)
            if not self.body_read:
                # Closing with unread bytes resets the connection, which can
                # destroy the answer before the client has read it.
                try:
                    length = self._content_length()
                except Refused as refusal:
                    length = MAX_REQUEST if refusal.status == 413 else 0
                self._read(length, LINGER)

        do_GET = do_POST = do_PUT = do_DELETE = do_PATCH = do_HEAD = do_OPTIONS = _dispatch

    return Handler


def serve(port, upstream, models, allowed_hosts=(), timeout=UPSTREAM_TIMEOUT,
          log=lambda line: print(line, flush=True), max_in_flight=MAX_IN_FLIGHT):
    handler = make_handler(upstream_port(upstream), frozenset(models),
                           frozenset(host.lower() for host in allowed_hosts), timeout, log, max_in_flight)
    return LoopbackServer(("127.0.0.1", port), handler)


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("--port", type=int, default=11435)
    parser.add_argument("--upstream", default="http://127.0.0.1:11434")
    parser.add_argument("--model", action="append", required=True, help="allowed model name; repeat for more")
    parser.add_argument("--allow-host", action="append", default=[], metavar="HOST",
                        help="host name the phone uses, without a port; repeat for more (localhost is always allowed)")
    args = parser.parse_args()
    for model in args.model:
        if is_cloud_model(model):
            sys.exit("refusing to start: %s looks like an Ollama cloud model, which would send notes off this Mac" % model)
    for host in args.allow_host:
        if not re.fullmatch(r"[A-Za-z0-9.-]+", host):
            sys.exit("--allow-host takes a bare host name, without a scheme or port: %s" % host)
    try:
        upstream_port(args.upstream)
    except ValueError as error:
        sys.exit(str(error))
    server = serve(args.port, args.upstream, args.model, args.allow_host)
    print("skein field gateway on 127.0.0.1:%d -> %s, models: %s, hosts: %s" % (
        server.server_port, args.upstream, ", ".join(args.model),
        ", ".join(sorted(LOCAL_HOSTS) + args.allow_host)), flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
