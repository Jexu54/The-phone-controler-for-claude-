"""Phone Control server: an MCP endpoint for Claude plus a long-poll endpoint for the phone.

Standard library only. Environment variables:
  CONNECTOR_TOKEN  secret part of the connector URL: https://HOST/mcp/<CONNECTOR_TOKEN>
  PHONE_TOKEN      secret typed into the Android app
  PORT             defaults to 8080
"""
import hmac
import json
import os
import queue
import sys
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

POLL_SECONDS = 20       # how long one phone poll waits for a command
COMMAND_SECONDS = 30    # how long a tool call waits for the phone
SEEN_SECONDS = 40       # phone counts as connected if it polled this recently
MAX_BODY = 8 * 1024 * 1024


class Phone:
    def __init__(self):
        self.commands = queue.Queue()
        self.pending = {}               # id -> (Event, result holder)
        self.lock = threading.Lock()    # guards pending
        self.one_at_a_time = threading.Lock()
        self.last_seen = 0.0

    def run(self, action, args):
        with self.one_at_a_time:
            if time.time() - self.last_seen > SEEN_SECONDS:
                return {"error": "Phone not connected. Open the Phone Control app and press START."}
            cid = uuid.uuid4().hex
            done, holder = threading.Event(), {}
            with self.lock:
                self.pending[cid] = (done, holder)
            self.commands.put({"id": cid, "action": action, "args": args})
            done.wait(COMMAND_SECONDS)
            with self.lock:
                self.pending.pop(cid, None)
            return holder.get("result") or {"error": "The phone did not answer in time."}

    def next_command(self):
        self.last_seen = time.time()
        end = time.time() + POLL_SECONDS
        while True:
            try:
                command = self.commands.get(timeout=max(0.01, end - time.time()))
            except queue.Empty:
                return None
            with self.lock:
                if command["id"] in self.pending:   # never run a command that already timed out
                    return command

    def finish(self, cid, result):
        self.last_seen = time.time()
        with self.lock:
            entry = self.pending.get(cid)
        if entry:
            entry[1]["result"] = result
            entry[0].set()


phone = Phone()


def tool(name, description, props=None, required=()):
    return {"name": name, "description": description,
            "inputSchema": {"type": "object", "properties": props or {}, "required": list(required)}}


INT = {"type": "integer"}
STR = {"type": "string"}
TOOLS = [
    tool("phone_info", "Android version, model, screen size in screenshot coordinates and current app."),
    tool("screenshot", "Picture of the phone screen (Android 11+). Its pixels are the coordinates for tap and swipe."),
    tool("read_screen", "Text and buttons on screen with their center coordinates."),
    tool("tap", "Tap a point.", {"x": INT, "y": INT, "long_press": {"type": "boolean"}}, ("x", "y")),
    tool("swipe", "Swipe from one point to another. fingers=2 uses two fingers (lock screen).",
         {"x1": INT, "y1": INT, "x2": INT, "y2": INT, "duration_ms": INT, "fingers": {"type": "integer", "enum": [1, 2]}},
         ("x1", "y1", "x2", "y2")),
    tool("tap_text", "Tap the visible button or text that matches the given text. Safer than guessing coordinates.",
         {"text": STR}, ("text",)),
    tool("scroll", "Scroll the screen content.", {"direction": {"type": "string", "enum": ["up", "down"]}}, ("direction",)),
    tool("press_enter", "Press Enter / search / send in the focused input box (Android 11+).", {}),
    tool("wake_screen", "Turn the screen on. Does not unlock."),
    tool("wait", "Pause up to 10 seconds, for example while a page loads.", {"ms": INT}),
    tool("type_text", "Replace the text of the focused input box.", {"text": STR}, ("text",)),
    tool("press", "Press a system button.",
         {"button": {"type": "string", "enum": ["back", "home", "recents", "notifications"]}}, ("button",)),
    tool("list_apps", "Names and package ids of installed apps."),
    tool("open_app", "Open an app by name or package id.", {"app": STR}, ("app",)),
]
TOOL_NAMES = {t["name"] for t in TOOLS}


def call_tool(name, args):
    result = phone.run(name, args)
    if "error" in result:
        return {"content": [{"type": "text", "text": str(result["error"])}], "isError": True}
    if "image" in result:
        return {"content": [
            {"type": "image", "data": result["image"], "mimeType": "image/jpeg"},
            {"type": "text", "text": f"{result.get('width')}x{result.get('height')}"},
        ]}
    return {"content": [{"type": "text", "text": str(result.get("text", "done"))}]}


def handle_rpc(message):
    """Return a JSON-RPC reply, or None for notifications."""
    if not isinstance(message, dict) or "id" not in message or "method" not in message:
        return None
    method, params = message["method"], message.get("params") or {}
    reply = {"jsonrpc": "2.0", "id": message["id"]}
    if method == "initialize":
        reply["result"] = {
            "protocolVersion": params.get("protocolVersion", "2025-06-18"),
            "capabilities": {"tools": {}},
            "serverInfo": {"name": "phone-control", "version": "1.0"},
        }
    elif method == "ping":
        reply["result"] = {}
    elif method == "tools/list":
        reply["result"] = {"tools": TOOLS}
    elif method == "tools/call" and params.get("name") in TOOL_NAMES:
        reply["result"] = call_tool(params["name"], params.get("arguments") or {})
    elif method == "tools/call":
        reply["error"] = {"code": -32602, "message": "Unknown tool"}
    else:
        reply["error"] = {"code": -32601, "message": "Method not found"}
    return reply


def same(a, b):
    return hmac.compare_digest(a.encode(), b.encode())


class Handler(BaseHTTPRequestHandler):
    timeout = 60

    def log_message(self, *args):
        pass    # request paths contain the connector secret

    def send(self, status, body=None):
        data = b"" if body is None else json.dumps(body).encode()
        self.send_response(status)
        if data:
            self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def is_connector(self):
        return same(self.path, "/mcp/" + os.environ["CONNECTOR_TOKEN"])

    def is_phone(self):
        return same(self.headers.get("Authorization", ""), "Bearer " + os.environ["PHONE_TOKEN"])

    def read_json(self):
        try:
            length = int(self.headers.get("Content-Length", 0))
            if not 0 < length <= MAX_BODY:
                return None
            return json.loads(self.rfile.read(length))
        except (ValueError, UnicodeDecodeError):
            return None

    def do_GET(self):
        if self.path == "/":
            self.send(200, {"ok": True})
        elif self.path == "/phone/poll":
            if not self.is_phone():
                return self.send(401)
            command = phone.next_command()
            self.send(200, command) if command else self.send(204)
        elif self.is_connector():
            self.send(405)      # no server-initiated stream
        else:
            self.send(404)

    def do_POST(self):
        if self.path == "/phone/result":
            if not self.is_phone():
                return self.send(401)
            body = self.read_json()
            if not isinstance(body, dict) or not isinstance(body.get("result"), dict):
                return self.send(400)
            phone.finish(str(body.get("id")), body["result"])
            self.send(204)
        elif self.is_connector():
            message = self.read_json()
            if message is None:
                return self.send(400)
            reply = handle_rpc(message)
            self.send(200, reply) if reply else self.send(202)
        else:
            self.send(404)


def main():
    for name in ("CONNECTOR_TOKEN", "PHONE_TOKEN"):
        if len(os.environ.get(name, "")) < 24:
            sys.exit(f"Set {name} to a random secret of at least 24 characters.")
    port = int(os.environ.get("PORT", 8080))
    print(f"Phone Control server on port {port}", flush=True)
    ThreadingHTTPServer(("0.0.0.0", port), Handler).serve_forever()


if __name__ == "__main__":
    main()
