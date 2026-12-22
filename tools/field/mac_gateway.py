#!/usr/bin/env python3
"""Skein Field's gateway on the Mac (skein-ot8k).

Ollama only answers requests addressed to localhost, and it offers every
operation (pull, delete, generate) to whoever can reach it. This gateway sits
in front of it and is the only thing the private network is pointed at:

  phone --HTTPS over Tailscale--> tailscale serve --> this (127.0.0.1) --> Ollama (127.0.0.1)

It forwards exactly one thing: a non-streaming POST /api/chat for an allowed
model. Everything else is refused. It never writes a request or response body
anywhere; the log is one line per request with the status and sizes.

Standard library only. Run:  mac_gateway.py --model gemma4:26b
"""
import argparse
import json
import socketserver
import sys
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

MAX_REQUEST = 256 * 1024
MAX_RESPONSE = 1024 * 1024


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


def make_handler(upstream, models, timeout, log):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"
        server_version = "SkeinFieldGateway"
        sys_version = ""

        def log_message(self, *args):  # the default logger prints the request line; ours prints less
            pass

        def _send(self, status, body=b"", content_type="text/plain; charset=utf-8", received=0):
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(body)
            self.close_connection = True
            log("%s %s %s status=%d in=%d out=%d" % (
                time.strftime("%Y-%m-%dT%H:%M:%S"), self.command, self.path.split("?")[0][:40], status, received, len(body)))

        def do_GET(self):
            if self.path == "/":
                self._send(200, b"skein field gateway\n")
            else:
                self._send(404)

        def do_POST(self):
            if self.path != "/api/chat":
                return self._send(404)
            try:
                length = int(self.headers.get("Content-Length", ""))
            except ValueError:
                return self._send(411)
            if length < 0 or length > MAX_REQUEST:
                return self._send(413)
            raw = self.rfile.read(length)
            try:
                request = json.loads(raw)
            except ValueError:
                return self._send(400, received=length)
            if not isinstance(request, dict) or request.get("model") not in models or request.get("stream") is not False:
                return self._send(403, received=length)
            forward = urllib.request.Request(
                upstream + "/api/chat", data=raw, method="POST", headers={"Content-Type": "application/json"})
            try:
                with urllib.request.urlopen(forward, timeout=timeout) as response:
                    body = response.read(MAX_RESPONSE + 1)
                    status = response.status
            except urllib.error.HTTPError as error:
                return self._send(502 if error.code >= 500 else error.code, received=length)
            except (urllib.error.URLError, OSError):
                return self._send(502, received=length)
            if len(body) > MAX_RESPONSE:
                return self._send(502, received=length)
            self._send(status, body, "application/json", received=length)

        def _refuse(self):
            self._send(405)

        do_PUT = do_DELETE = do_PATCH = do_HEAD = do_OPTIONS = _refuse

    return Handler


def serve(port, upstream, models, timeout=300, log=lambda line: print(line, flush=True)):
    return LoopbackServer(("127.0.0.1", port), make_handler(upstream, frozenset(models), timeout, log))


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("--port", type=int, default=11435)
    parser.add_argument("--upstream", default="http://127.0.0.1:11434")
    parser.add_argument("--model", action="append", required=True, help="allowed model name; repeat for more")
    args = parser.parse_args()
    if not args.upstream.startswith("http://127.0.0.1:"):
        sys.exit("upstream must be on 127.0.0.1")
    server = serve(args.port, args.upstream, args.model)
    print("skein field gateway on 127.0.0.1:%d -> %s, models: %s" % (args.port, args.upstream, ", ".join(args.model)), flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
