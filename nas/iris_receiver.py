#!/usr/bin/env python3
"""Receives photos and videos from the Iris app and puts them in a folder.

    iris_receiver.py /srv/photos/Iris

It can add files, and that is all: there is no way to read, change or delete anything through
it. It listens on this machine's Tailscale address only, so nobody on the internet or on the
local network can reach it, and Tailscale encrypts the traffic. On top of that every request
needs the token.

The conversation, for one file:

    GET /files/GX800/P1000454.RW2?size=19570688&sha256=...   what do you have of this?
        "done"  or  "have 0"  or  "have 5242880"
    PUT /files/GX800/P1000454.RW2?size=...&sha256=...&from=5242880     here is the rest
        "done"  once the checksum matches
"""
import argparse
import hashlib
import hmac
import os
import re
import shutil
import subprocess
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

CAMERA = re.compile(r"[A-Za-z0-9_-]{1,32}")
NAME = re.compile(r"[A-Za-z0-9_-]{1,64}\.(JPG|RW2|MP4|MTS)")
SHA256 = re.compile(r"[0-9a-f]{64}")
KEEP_FREE = 1_000_000_000  # never fill the disk completely
CHUNK = 256 * 1024


class Problem(Exception):
    def __init__(self, code, text):
        super().__init__(text)
        self.code = code


def checksum(path):
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        while chunk := f.read(CHUNK):
            digest.update(chunk)
    return digest.hexdigest()


class Inbox:
    def __init__(self, folder):
        self.folder = Path(folder)
        self.partial = self.folder / ".partial"
        self.partial.mkdir(parents=True, exist_ok=True)
        self.lock = threading.Lock()
        self.writer = {}  # checksum -> the connection that may write it

    def versions(self, camera, name):
        """P1.JPG, P1-2.JPG, P1-3.JPG ... Cameras start counting again, so names can repeat."""
        path = self.folder / camera / name
        yield path
        for n in range(2, 1000):
            yield path.with_name(f"{path.stem}-{n}{path.suffix}")

    def stored(self, camera, name, size, sha):
        for path in self.versions(camera, name):
            if not path.exists():
                return False
            if path.stat().st_size == size and checksum(path) == sha:
                return True
        return False

    def have(self, sha):
        try:
            return (self.partial / sha).stat().st_size
        except FileNotFoundError:
            return 0

    def receive(self, stream, length, camera, name, size, sha, start):
        path = self.partial / sha
        me = object()
        with self.lock:
            # A phone that lost its connection comes back on a new one, while the old one may
            # still look alive here. The newest wins, and the old one stops at its next write.
            self.writer[sha] = me
            if start != self.have(sha) or start + length != size:
                raise Problem(409, f"have {self.have(sha)}")
        if shutil.disk_usage(self.folder).free - length < KEEP_FREE:
            raise Problem(507, "the NAS is almost full")
        with open(path, "ab") as f:
            while length > 0:
                chunk = stream.read1(min(CHUNK, length))
                if not chunk:
                    raise Problem(400, "connection lost")
                with self.lock:
                    if self.writer.get(sha) is not me:
                        raise Problem(409, "a newer connection took over")
                    f.write(chunk)
                    f.flush()
                length -= len(chunk)
            os.fsync(f.fileno())  # really on the disk, not just in memory
        if checksum(path) != sha:
            path.unlink()
            raise Problem(422, "checksum does not match, start again")
        self.publish(path, camera, name, size, sha)

    def publish(self, path, camera, name, size, sha):
        (self.folder / camera).mkdir(exist_ok=True)
        with self.lock:
            if not self.stored(camera, name, size, sha):
                for target in self.versions(camera, name):
                    try:
                        os.link(path, target)  # fails if the name is taken: never overwrites
                        break
                    except FileExistsError:
                        continue
            path.unlink(missing_ok=True)
            self.writer.pop(sha, None)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    timeout = 60
    inbox = None
    token = ""

    def answer(self, code, text):
        data = text.encode()
        self.send_response(code)
        self.send_header("Content-Type", "text/plain")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(data)
        self.close_connection = True

    def handle_request(self, action):
        try:
            given = self.headers.get("Authorization", "").encode()
            if not hmac.compare_digest(given, f"Bearer {self.token}".encode()):
                raise Problem(401, "wrong token")
            self.answer(200, action())
        except Problem as p:
            self.answer(p.code, str(p))
        except OSError as e:
            self.log_message("%s", f"failed: {e!r}")
            try:
                self.answer(500, "the NAS could not do that, see its log")
            except OSError:
                pass

    def file(self):
        url = urlparse(self.path)
        q = {k: v[0] for k, v in parse_qs(url.query).items()}
        parts = url.path.split("/")
        if len(parts) != 4 or parts[1] != "files" or not CAMERA.fullmatch(parts[2]) or not NAME.fullmatch(parts[3]):
            raise Problem(404, "no such place")
        if not SHA256.fullmatch(q.get("sha256", "")) or not q.get("size", "").isdigit() \
                or not q.get("from", "0").isdigit():
            raise Problem(400, "size and sha256 are needed")
        return parts[2], parts[3], int(q["size"]), q["sha256"], int(q.get("from", 0))

    def do_GET(self):
        def action():
            if self.path == "/status":
                return f"iris {shutil.disk_usage(self.inbox.folder).free}"
            camera, name, size, sha, _ = self.file()
            return "done" if self.inbox.stored(camera, name, size, sha) else f"have {self.inbox.have(sha)}"
        self.handle_request(action)

    def do_PUT(self):
        def action():
            camera, name, size, sha, start = self.file()
            length = int(self.headers.get("Content-Length") or 0)
            self.inbox.receive(self.rfile, length, camera, name, size, sha, start)
            return "done"
        self.handle_request(action)


def tailscale_address():
    try:
        out = subprocess.run(["tailscale", "ip", "-4"], capture_output=True, text=True, timeout=10, check=True)
        return out.stdout.split()[0]
    except (OSError, subprocess.SubprocessError, IndexError) as e:
        sys.exit(f"Tailscale is not up yet: {e}")  # systemd tries again in a moment


def main():
    p = argparse.ArgumentParser(description="Receives files from the Iris app.")
    p.add_argument("folder")
    p.add_argument("--port", type=int, default=8437)
    p.add_argument("--listen", help="address to listen on, instead of the Tailscale one")
    a = p.parse_args()

    credentials = os.environ.get("CREDENTIALS_DIRECTORY")
    token = Path(credentials, "token").read_text().strip() if credentials else os.environ.get("IRIS_TOKEN", "")
    if len(token) < 16:
        sys.exit("No token. Set IRIS_TOKEN or run it through the service.")
    Handler.token = token
    Handler.inbox = Inbox(a.folder)
    address = a.listen or tailscale_address()
    print(f"Iris receiver on {address}:{a.port}, saving to {a.folder}", flush=True)
    ThreadingHTTPServer((address, a.port), Handler).serve_forever()


if __name__ == "__main__":
    main()
