"""Run: python3 server/test_server.py  (starts the server and a fake phone)."""
import json
import os
import threading
import unittest
import urllib.error
import urllib.request

os.environ["CONNECTOR_TOKEN"] = "c" * 32
os.environ["PHONE_TOKEN"] = "p" * 32
import server


class ServerTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.httpd = server.ThreadingHTTPServer(("127.0.0.1", 0), server.Handler)
        threading.Thread(target=cls.httpd.serve_forever, daemon=True).start()
        cls.base = f"http://127.0.0.1:{cls.httpd.server_address[1]}"

    @classmethod
    def tearDownClass(cls):
        cls.httpd.shutdown()

    def request(self, path, body=None, token=None):
        headers = {"Content-Type": "application/json"}
        if token:
            headers["Authorization"] = "Bearer " + token
        data = None if body is None else json.dumps(body).encode()
        try:
            with urllib.request.urlopen(urllib.request.Request(self.base + path, data, headers), timeout=40) as r:
                raw = r.read()
                return r.status, json.loads(raw) if raw else None
        except urllib.error.HTTPError as e:
            return e.code, None

    def rpc(self, method, params=None):
        return self.request("/mcp/" + "c" * 32, {"jsonrpc": "2.0", "id": 1, "method": method, "params": params or {}})

    def test_wrong_secrets_rejected(self):
        self.assertEqual(self.request("/mcp/wrong", {"id": 1})[0], 404)
        self.assertEqual(self.request("/phone/poll")[0], 401)
        self.assertEqual(self.request("/phone/poll", token="x" * 32)[0], 401)
        self.assertEqual(self.request("/phone/result", {"id": "1", "result": {}})[0], 401)

    def test_phone_offline(self):
        server.phone.last_seen = 0
        result = self.rpc("tools/call", {"name": "phone_info"})[1]["result"]
        self.assertTrue(result["isError"])

    def test_round_trip(self):
        def fake_phone():
            _, command = self.request("/phone/poll", token="p" * 32)
            self.request("/phone/result", {"id": command["id"], "result": {"text": "tapped " + str(command["args"]["x"])}},
                         token="p" * 32)

        server.phone.last_seen = server.time.time()
        thread = threading.Thread(target=fake_phone)
        thread.start()
        result = self.rpc("tools/call", {"name": "tap", "arguments": {"x": 5, "y": 6}})[1]["result"]
        thread.join()
        self.assertEqual(result["content"][0]["text"], "tapped 5")


if __name__ == "__main__":
    unittest.main()
