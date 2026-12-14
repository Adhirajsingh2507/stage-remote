#!/usr/bin/env python3
"""Stage Remote: the laptop side.

Shows a step-by-step presentation in the browser and lets the Stage Remote
phone app move it forward, one animation per tap.

    python3 server.py                 # serves ./presentation on port 8787
    python3 server.py --port 9000
    python3 server.py --deck path/to/another/presentation

Only the Python standard library is used. The phone finds the laptop by
itself (a small UDP broadcast on port 8788); if that is blocked, type the
address this script prints into the app.
"""

import argparse
import json
import os
import socket
import sys
import threading
import time
import webbrowser
from http import HTTPStatus
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

BEACON_PORT = 8788
BEACON_PREFIX = "STAGE-REMOTE "
PHONE_TIMEOUT = 8.0  # seconds since the last phone request that still count as "connected"


class Deck:
    """The single source of truth: which step is showing."""

    def __init__(self, steps_path):
        with open(steps_path, encoding="utf-8") as f:
            data = json.load(f)
        self.title = data.get("title", "Presentation")
        self.steps = data["steps"]
        if not self.steps:
            raise ValueError("steps.json has no steps")
        self.index = 0  # number of steps revealed; 0 = nothing yet
        self.version = 0
        self.last_phone = 0.0
        self.addresses = []
        self.cond = threading.Condition()

    @property
    def total(self):
        return len(self.steps)

    def _set(self, i):
        i = max(0, min(self.total, i))
        with self.cond:
            if i != self.index:
                self.index = i
                self.version += 1
                self.cond.notify_all()

    def next(self):
        self._set(self.index + 1)

    def prev(self):
        self._set(self.index - 1)

    def go(self, i):
        self._set(i)

    def touch_phone(self):
        was = self.phone_connected()
        self.last_phone = time.time()
        if not was:
            with self.cond:
                self.version += 1
                self.cond.notify_all()

    def phone_connected(self):
        return (time.time() - self.last_phone) < PHONE_TIMEOUT

    def state(self):
        i = self.index
        cur = self.steps[i - 1] if i > 0 else None
        nxt = self.steps[i] if i < self.total else None
        scene = cur["scene"] if cur else 1
        in_scene = [s for s in self.steps if s["scene"] == scene]
        local = in_scene.index(cur) + 1 if cur else 0
        scenes = max(s["scene"] for s in self.steps)
        return {
            "title": self.title,
            "index": i,
            "total": self.total,
            "scene": scene,
            "scenes": scenes,
            "sceneStep": local,
            "sceneSteps": len(in_scene),
            "label": cur["label"] if cur else "Ready",
            "note": cur["note"] if cur else "Tap anywhere to start.",
            "nextLabel": nxt["label"] if nxt else "End of presentation",
            "done": i >= self.total,
            "phoneConnected": self.phone_connected(),
            "addresses": self.addresses,
            "version": self.version,
        }


def make_handler(deck, deck_dir):
    class Handler(SimpleHTTPRequestHandler):
        def __init__(self, *a, **kw):
            super().__init__(*a, directory=deck_dir, **kw)

        def log_message(self, fmt, *args):  # keep the terminal quiet
            pass

        def end_headers(self):
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Cache-Control", "no-store")
            super().end_headers()

        def do_OPTIONS(self):
            self.send_response(HTTPStatus.NO_CONTENT)
            self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
            self.send_header("Access-Control-Allow-Headers", "Content-Type, X-Remote")
            self.end_headers()

        def do_POST(self):
            self.do_GET()

        def _json(self, obj, code=200):
            body = json.dumps(obj).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            url = urlparse(self.path)
            path = url.path
            if path.startswith("/api/"):
                if self.headers.get("X-Remote", "").lower() == "phone":
                    deck.touch_phone()
                action = path[len("/api/"):]
                if action == "next":
                    deck.next()
                elif action == "prev":
                    deck.prev()
                elif action == "reset":
                    deck.go(0)
                elif action == "go":
                    try:
                        deck.go(int(parse_qs(url.query).get("i", ["0"])[0]))
                    except ValueError:
                        return self._json({"error": "i must be a number"}, 400)
                elif action not in ("state", "ping"):
                    return self._json({"error": "unknown action"}, 404)
                return self._json(deck.state())
            if path == "/events":
                return self._events()
            if path == "/steps.json":
                return self._json({"title": deck.title, "steps": deck.steps})
            return super().do_GET()

        def _events(self):
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Connection", "keep-alive")
            self.end_headers()
            seen = -1
            try:
                while True:
                    with deck.cond:
                        if deck.version == seen:
                            deck.cond.wait(timeout=5)
                        version = deck.version
                    if version != seen:
                        seen = version
                        msg = "data: " + json.dumps(deck.state()) + "\n\n"
                    else:
                        msg = ": ping\n\n"
                    self.wfile.write(msg.encode("utf-8"))
                    self.wfile.flush()
            except (BrokenPipeError, ConnectionResetError, OSError):
                return

    return Handler


def lan_addresses():
    """Best guess at the addresses the phone can reach."""
    found = []
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("10.255.255.255", 1))  # no packet is sent
        found.append(s.getsockname()[0])
        s.close()
    except OSError:
        pass
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip not in found and not ip.startswith("127."):
                found.append(ip)
    except OSError:
        pass
    return found or ["127.0.0.1"]


def beacon(port, title, stop):
    """Shout 'I am here' on the local network once a second."""
    payload = (BEACON_PREFIX + json.dumps({"port": port, "name": socket.gethostname(), "title": title})).encode()
    while not stop.is_set():
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            s.sendto(payload, ("255.255.255.255", BEACON_PORT))
            for ip in lan_addresses():
                parts = ip.split(".")
                if len(parts) == 4 and not ip.startswith("127."):
                    s.sendto(payload, (".".join(parts[:3] + ["255"]), BEACON_PORT))
            s.close()
        except OSError:
            pass
        stop.wait(1.0)


def main(argv=None):
    here = os.path.dirname(os.path.abspath(__file__))
    ap = argparse.ArgumentParser(description="Stage Remote laptop receiver")
    ap.add_argument("--port", type=int, default=8787)
    ap.add_argument("--deck", default=os.path.join(here, "presentation"),
                    help="folder with index.html and steps.json")
    ap.add_argument("--no-browser", action="store_true", help="don't open the browser")
    ap.add_argument("--no-beacon", action="store_true", help="don't broadcast for auto-discovery")
    args = ap.parse_args(argv)

    deck_dir = os.path.abspath(args.deck)
    deck = Deck(os.path.join(deck_dir, "steps.json"))
    server = ThreadingHTTPServer(("0.0.0.0", args.port), make_handler(deck, deck_dir))
    server.daemon_threads = True

    stop = threading.Event()
    if not args.no_beacon:
        threading.Thread(target=beacon, args=(args.port, deck.title, stop), daemon=True).start()

    addrs = lan_addresses()
    deck.addresses = ["%s:%d" % (ip, args.port) for ip in addrs]
    print()
    print("  Stage Remote is running: " + deck.title + " (" + str(deck.total) + " steps)")
    print()
    print("  Laptop:  http://localhost:%d   (press F for full screen)" % args.port)
    for ip in addrs:
        print("  Phone:   %s:%d" % (ip, args.port))
    print()
    print("  The app usually finds the laptop by itself. If it doesn't, type the")
    print("  Phone address above into the app. Both must be on the same Wi-Fi;")
    print("  if college Wi-Fi blocks it, connect the laptop to your phone's hotspot.")
    print("  Ctrl+C to stop.")
    print()

    if not args.no_browser:
        threading.Timer(0.8, lambda: webbrowser.open("http://localhost:%d" % args.port)).start()
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        stop.set()
        server.server_close()


if __name__ == "__main__":
    sys.exit(main())
