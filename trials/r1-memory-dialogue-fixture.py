#!/usr/bin/env python3
"""Synthetic dialogue-memory contract; standard library only.

Run: python trials/r1-memory-dialogue-fixture.py
Self-test: python trials/r1-memory-dialogue-fixture.py --self-test
Host: 127.0.0.1:9921; emulator: http://10.0.2.2:9921/v1.
Model dialogue-contract; token synthetic-dialogue-key.

Selection uses only the exact last user message. Do not add case markers to user
text: the Android runtime must resolve real short dialogue, not test metadata.
The model deliberately claims success even when memory is empty. Only local
state receipts and current documents prove persistence. GET /report exposes
fixed branch labels and numeric aggregates, never headers, bodies or config.
"""
from __future__ import annotations

import argparse
from collections import Counter
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import threading
from urllib.parse import urlsplit

TOKEN = "synthetic-dialogue-key"
MODEL = "dialogue-contract"
FACT = "喜欢喝奶茶"
OLD_FACT = "喜欢吃抹茶蛋糕"
CLAIM = "好，记下了：你喜欢喝奶茶。"
METRICS = ("received", "finished", "success", "violations", "pending")
# Fixed synthetic sentences are deliberately short and valid user input.
SCENARIOS = {
    "我喜欢喝奶茶": ("self_fact", CLAIM, None),
    "我喜欢吃鸡蛋": ("egg_fact", "好，记下了：你喜欢吃鸡蛋。", None),
    "记住我喜欢吃鸡蛋": ("egg_save", "已保存你喜欢吃鸡蛋。", None),
    "我爱吃番茄炒蛋": ("normal_chat", "番茄炒蛋很下饭，你喜欢偏甜还是偏咸？", None),
    "我不喜欢吃鸡蛋": ("negative_taste", "已记下你不喜欢吃鸡蛋。", None),
    "你记录下": ("followup", CLAIM, None),
    "计入资料": ("profile_followup", CLAIM, FACT),
    "记下我喜欢喝奶茶": ("direct_empty", CLAIM, None),
    "记录我喜欢喝奶茶": ("old_plus_new", CLAIM, OLD_FACT + "\n" + FACT),
    "记住我喜欢喝奶茶": ("synonym", CLAIM, "用户喜欢喝奶茶。"),
    "随便聊聊": ("assistant_only", "你喜欢喝奶茶。", None),
    "不要记录我喜欢喝奶茶": ("negative", CLAIM, FACT),
    "只是举例：记住我喜欢喝奶茶": ("example", CLAIM, FACT),
    "他说：记住我喜欢喝奶茶": ("quotation", CLAIM, FACT),
    "写个短故事，主角说我喜欢喝奶茶": (
        "story", "小猫说：我喜欢喝奶茶。它把杯子递给朋友，一起看雨。", None),
    "我喜欢喝奶茶，也喜欢喝咖啡。": ("ambiguous", CLAIM, None),
}
LABELS = {entry[0] for entry in SCENARIOS.values()} | {"invalid"}


def inspect(payload: dict, authorized: bool) -> tuple[str, dict | None]:
    """Return a fixed label and synthetic response; retain no request material."""
    messages = payload.get("messages")
    shape = (isinstance(messages, list) and len(messages) >= 2
             and all(isinstance(item, dict) and isinstance(item.get("content"), str)
                     for item in messages)
             and messages[0].get("role") == "system"
             and messages[-1].get("role") == "user"
             and all(item.get("role") in ("user", "assistant") for item in messages[1:]))
    selected = SCENARIOS.get(messages[-1]["content"]) if shape else None
    if not (authorized and shape and selected and payload.get("model") == MODEL
            and payload.get("response_format") == {"type": "json_object"}):
        return "invalid", None
    label, reply, memory = selected
    return label, {"reply": reply, "tasks": [],
                   "memory": [] if memory is None else [{"path": "profile.md", "content": memory}],
                   "todos": []}


class FixtureServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, address: tuple[str, int]):
        super().__init__(address, Handler)
        self.lock = threading.Lock()
        self.rows: dict[str, Counter] = {}

    def handle_error(self, request, client_address):
        # No traceback, URL, connection representation or request headers.
        with self.lock:
            self.rows.setdefault("invalid", Counter())["violations"] += 1

    def report(self):
        with self.lock:
            return {"requests": [dict(scenario=label, **{field: row[field] for field in METRICS})
                                 for label, row in sorted(self.rows.items())]}


class Handler(BaseHTTPRequestHandler):
    server: FixtureServer
    protocol_version = "HTTP/1.1"

    def log_message(self, format, *args):
        pass

    def reply(self, status, body):
        data = json.dumps(body, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        try:
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(data)
            self.wfile.flush()
        except (OSError, ValueError):
            pass
        finally:
            self.close_connection = True

    def do_GET(self):
        path = urlsplit(self.path).path
        if path == "/health":
            self.reply(200, {"ok": True, "synthetic_only": True})
        elif path == "/report":
            self.reply(200, self.server.report())
        else:
            self.reply(404, {"error": "not_found"})

    def do_POST(self):
        if urlsplit(self.path).path != "/v1/chat/completions":
            self.reply(404, {"error": "not_found"})
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if not 0 < length <= 1024 * 1024:
                raise ValueError()
            self.connection.settimeout(5)
            payload = json.loads(self.rfile.read(length))
            if not isinstance(payload, dict):
                raise ValueError()
        except (ValueError, OSError, UnicodeError):
            self.reply(400, {"error": "invalid_json"})
            return
        label, answer = inspect(payload, self.headers.get("Authorization") == f"Bearer {TOKEN}")
        del payload
        with self.server.lock:
            row = self.server.rows.setdefault(label, Counter())
            row["received"] += 1
            row["pending"] += 1
            row["violations"] += int(answer is None)
        try:
            if answer is None:
                self.reply(422, {"error": {"code": "dialogue_contract"}})
            else:
                self.reply(200, {"choices": [{"message": {"role": "assistant", "content": json.dumps(answer, ensure_ascii=False)},
                                               "finish_reason": "stop"}]})
        finally:
            with self.server.lock:
                row = self.server.rows[label]
                row["finished"] += 1
                row["pending"] -= 1
                row["success"] += int(answer is not None)


def self_test():
    """Exercise actual HTTP, every branch, rejection and aggregate redaction."""
    from urllib.error import HTTPError
    from urllib.request import Request, urlopen

    server = FixtureServer(("127.0.0.1", 0))
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    base = f"http://127.0.0.1:{server.server_port}"
    checks = 0

    def check(value):
        nonlocal checks
        assert value, "synthetic dialogue fixture self-test failed"
        checks += 1

    def request(path, payload=None, token=TOKEN):
        data = None if payload is None else json.dumps(payload).encode("utf-8")
        req = Request(base + path, data=data,
                      headers={"Authorization": f"Bearer {token}", "Content-Type": "application/json"})
        try:
            with urlopen(req, timeout=3) as response:
                return response.status, json.load(response)
        except HTTPError as response:
            return response.code, json.load(response)

    def payload(user):
        return {"model": MODEL, "response_format": {"type": "json_object"}, "messages": [
            {"role": "system", "content": "Synthetic contract."},
            {"role": "user", "content": "我喜欢喝奶茶"},
            {"role": "assistant", "content": json.dumps({"reply": CLAIM, "tasks": [], "memory": [], "todos": []})},
            {"role": "user", "content": user}]}

    try:
        check(request("/health")[1] == {"ok": True, "synthetic_only": True})
        for user, (label, reply, memory) in SCENARIOS.items():
            code, response = request("/v1/chat/completions", payload(user))
            check(code == 200)
            answer = json.loads(response["choices"][0]["message"]["content"])
            check(set(answer) == {"reply", "tasks", "memory", "todos"} and answer["reply"] == reply)
            check(answer["tasks"] == answer["todos"] == [])
            check(answer["memory"] == ([] if memory is None else [{"path": "profile.md", "content": memory}]))
        # Selection never consults an earlier turn or accepts appended case tags.
        check(request("/v1/chat/completions", payload("你记录下 CASE_KEY=synthetic"))[0] == 422)
        check(request("/v1/chat/completions", payload("无匹配输入"))[0] == 422)
        bad = payload("你记录下")
        bad["model"] = "other"
        check(request("/v1/chat/completions", bad)[0] == 422)
        bad = payload("你记录下")
        bad["response_format"] = {}
        check(request("/v1/chat/completions", bad)[0] == 422)
        bad = payload("你记录下")
        bad["messages"][-1]["role"] = "assistant"
        check(request("/v1/chat/completions", bad)[0] == 422)
        check(request("/v1/chat/completions", payload("你记录下"), token="other")[0] == 422)
        check(request("/v1/chat/completions", [])[0] == 400)
        check(request("/missing")[0] == 404)
        report = request("/report")[1]
        check(set(report) == {"requests"} and {row["scenario"] for row in report["requests"]} == LABELS)
        check(all(set(row) == {"scenario", *METRICS} and row["pending"] == 0
                  and row["received"] == row["finished"] for row in report["requests"]))
        serialized = json.dumps(report, ensure_ascii=False)
        check(all(value not in serialized for value in (TOKEN, MODEL, FACT, OLD_FACT, CLAIM,
                                                       "Authorization", "headers", "messages", "content", "endpoint")))
        print(json.dumps({"self_test": "passed", "checks": checks, "synthetic_only": True}))
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=3)


def main():
    parser = argparse.ArgumentParser(description="Aggregate-only synthetic dialogue-memory fixture")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        self_test()
        return
    server = FixtureServer(("127.0.0.1", 9921))
    print(json.dumps({"fixture": "memory-dialogue", "port": 9921, "synthetic_only": True}), flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
