"""Checks for the laptop receiver. Run: python3 -m unittest discover tests"""
import json
import os
import re
import sys
import threading
import unittest
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "laptop"))
import server  # noqa: E402

DECK = os.path.join(ROOT, "laptop", "presentation")


class StepsMatchSlides(unittest.TestCase):
    def test_every_step_in_steps_json_exists_in_the_page(self):
        steps = json.load(open(os.path.join(DECK, "steps.json"), encoding="utf-8"))["steps"]
        html = open(os.path.join(DECK, "index.html"), encoding="utf-8").read()
        page_ids = set(re.findall(r'data-step="([0-9]+\.[0-9]+)"', html))
        json_ids = [s["id"] for s in steps]
        self.assertEqual(sorted(page_ids), sorted(json_ids))
        self.assertEqual(len(json_ids), len(set(json_ids)))
        for s in steps:
            self.assertEqual(int(s["id"].split(".")[0]), s["scene"])


class DeckState(unittest.TestCase):
    def setUp(self):
        self.deck = server.Deck(os.path.join(DECK, "steps.json"))

    def test_bounds(self):
        self.deck.prev()
        self.assertEqual(self.deck.index, 0)
        for _ in range(100):
            self.deck.next()
        self.assertEqual(self.deck.index, self.deck.total)
        self.assertTrue(self.deck.state()["done"])

    def test_scene_steps(self):
        self.deck.go(4)  # first step of scene 2
        st = self.deck.state()
        self.assertEqual((st["scene"], st["sceneStep"]), (2, 1))


class Http(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.deck = server.Deck(os.path.join(DECK, "steps.json"))
        cls.httpd = server.ThreadingHTTPServer(("127.0.0.1", 0), server.make_handler(cls.deck, DECK))
        cls.port = cls.httpd.server_address[1]
        threading.Thread(target=cls.httpd.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.httpd.shutdown()

    def get(self, path, phone=False):
        req = urllib.request.Request("http://127.0.0.1:%d%s" % (self.port, path),
                                     headers={"X-Remote": "phone"} if phone else {})
        return urllib.request.urlopen(req, timeout=5)

    def test_api_flow(self):
        self.get("/api/reset")
        st = json.load(self.get("/api/next", phone=True))
        self.assertEqual(st["index"], 1)
        self.assertTrue(st["phoneConnected"])
        st = json.load(self.get("/api/prev"))
        self.assertEqual(st["index"], 0)
        st = json.load(self.get("/api/go?i=7"))
        self.assertEqual(st["index"], 7)

    def test_serves_page(self):
        self.assertIn(b"Negotiation", self.get("/").read())

    def test_unknown_action(self):
        with self.assertRaises(urllib.error.HTTPError):
            self.get("/api/explode")


if __name__ == "__main__":
    unittest.main()
