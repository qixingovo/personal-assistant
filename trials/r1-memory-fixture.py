#!/usr/bin/env python3
"""Synthetic R1 memory-correction wire contract; standard library only.

Run: python trials/r1-memory-fixture.py
Self-test: python trials/r1-memory-fixture.py --self-test
Host binds 127.0.0.1:9920; emulator base URL http://10.0.2.2:9920/v1.
Use only model memory-contract and Bearer synthetic-memory-key.

The last user turn carries CASE_KEY=<synthetic-id> EXPECT=blue|green|absent
and DOMAIN=profile|life (profile exercises the learning domain).
Optional HISTORY=blue requires the seeded old user AND assistant facts on wire.
Only system is current truth: CURRENT_BLUE_FACT / CURRENT_GREEN_FACT must match
EXPECT; DIARY_ONLY and OTHER_DOMAIN_ONLY must never enter system. Old markers
in user/assistant history are allowed. The final system contract must explain
that current documents take precedence over obsolete personal facts in history;
validation uses semantic word groups, not a production sentence literal.

GET /health and /report[?key=<synthetic-id>] return metadata/counts only.
Reports retain only synthetic case keys, fixed expect labels and numeric counts.
No bodies, headers, auth values, exception text, provider calls or disk reports.
"""
from __future__ import annotations

import argparse
from collections import Counter
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import re
import threading
from urllib.parse import parse_qs, urlsplit

TOKEN = "synthetic-memory-key"
MODEL = "memory-contract"
BLUE = "CURRENT_BLUE_FACT"
GREEN = "CURRENT_GREEN_FACT"
REPLY = {"reply": "MEMORY_CONTRACT_OK", "tasks": [], "memory": [], "todos": []}
KEY_RE = re.compile(r"\bCASE_KEY=([a-z0-9-]{8,80})\b")
EXPECT_RE = re.compile(r"\bEXPECT=(blue|green|absent)\b")
DOMAIN_RE = re.compile(r"\bDOMAIN=(profile|life)\b")
METRICS = ("received", "finished", "success", "violations", "pending")


def current_precedes_history(system: str) -> bool:
    """Look only after personal data, where the final wire-only contract belongs."""
    last_data = max((system.rfind(marker) + len(marker) for marker in (BLUE, GREEN)
                     if marker in system), default=0)
    tail = system[last_data:]
    # Accept Chinese paraphrases and English protocol descriptions.
    groups = (
        r"当前|最新|current|latest",
        r"文档|资料|document|profile",
        r"历史|history|historical",
        r"过时|旧|失效|outdated|obsolete|stale|superseded",
        r"优先|为准|覆盖|precedence|prevail|supersed|override|authoritative",
    )
    return all(re.search(group, tail, re.IGNORECASE) for group in groups)


def inspect(payload: dict, authorized: bool) -> tuple[str, str, bool]:
    """Return only bounded synthetic labels and a violation bit; never retain text."""
    messages = payload.get("messages")
    shape = (isinstance(messages, list) and len(messages) >= 2 and
             all(isinstance(m, dict) and isinstance(m.get("content"), str) for m in messages) and
             messages[0].get("role") == "system" and messages[-1].get("role") == "user" and
             all(m.get("role") in ("user", "assistant") for m in messages[1:]))
    system = messages[0]["content"] if shape else ""
    user = messages[-1]["content"] if shape else ""
    keys, expects, domains = set(KEY_RE.findall(user)), set(EXPECT_RE.findall(user)), set(DOMAIN_RE.findall(user))
    key = next(iter(keys)) if len(keys) == 1 else "invalid"
    if key == TOKEN:  # An auth value is never an aggregate correlation label.
        key = "invalid"
    expect = next(iter(expects)) if len(expects) == 1 else "invalid"
    domain = next(iter(domains)) if len(domains) == 1 else "invalid"
    valid = (authorized and shape and payload.get("model") == MODEL and
             payload.get("response_format") == {"type": "json_object"} and
             key != "invalid" and expect != "invalid" and domain != "invalid")
    if expect == "blue":
        valid = valid and BLUE in system and GREEN not in system
    elif expect == "green":
        valid = valid and GREEN in system and BLUE not in system
    elif expect == "absent":
        valid = valid and BLUE not in system and GREEN not in system
    valid = valid and not any(marker in system for marker in ("DIARY_ONLY", "OTHER_DOMAIN_ONLY", "STATE_ONLY"))
    valid = valid and current_precedes_history(system)
    if domain == "life" and expect != "absent":
        valid = valid and "## life/preferences.md" in system
    # Historical assistants must still be normalized to reply + empty actions.
    if shape:
        for message in messages[1:]:
            if message.get("role") != "assistant":
                continue
            try:
                answer = json.loads(message["content"])
                valid = valid and (isinstance(answer, dict) and set(answer) == set(REPLY) and
                                   isinstance(answer["reply"], str) and
                                   all(answer[field] == [] for field in ("tasks", "memory", "todos")))
            except (ValueError, TypeError):
                valid = False
        if "HISTORY=blue" in user:
            old_users = [m for m in messages[1:-1] if m.get("role") == "user"]
            old_assistants = [m for m in messages[1:-1] if m.get("role") == "assistant"]
            valid = valid and any("OLD_USER_ONLY " + BLUE in m["content"] for m in old_users)
            valid = valid and any("OLD_REPLY_ONLY " + BLUE in m["content"] for m in old_assistants)
    return key, expect, not valid


class FixtureServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, address: tuple[str, int]):
        super().__init__(address, Handler)
        self.lock = threading.Lock()
        self.rows: dict[tuple[str, str], Counter] = {}

    def handle_error(self, request, client_address):
        # Suppress BaseServer tracebacks and request representations.
        with self.lock:
            self.rows.setdefault(("invalid", "invalid"), Counter())["violations"] += 1

    def report(self, key: str = "") -> dict:
        with self.lock:
            return {"requests": [dict(key=k, expect=e, **{name: counts[name] for name in METRICS})
                                 for (k, e), counts in sorted(self.rows.items()) if not key or k == key]}


class Handler(BaseHTTPRequestHandler):
    server: FixtureServer
    protocol_version = "HTTP/1.1"

    def log_message(self, format, *args):
        pass

    def reply(self, status: int, value: dict):
        data = json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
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
        parsed = urlsplit(self.path)
        if parsed.path == "/health":
            self.reply(200, {"ok": True, "synthetic_only": True})
        elif parsed.path == "/report":
            key = parse_qs(parsed.query).get("key", [""])[0]
            self.reply(200, self.server.report(key))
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
        key, expect, violation = inspect(payload, self.headers.get("Authorization") == f"Bearer {TOKEN}")
        del payload
        identity = (key, expect)
        with self.server.lock:
            row = self.server.rows.setdefault(identity, Counter())
            row["received"] += 1
            row["pending"] += 1
            row["violations"] += int(violation)
        try:
            if violation:
                self.reply(422, {"error": {"code": "memory_contract"}})
            else:
                self.reply(200, {"choices": [{"message": {"role": "assistant", "content": json.dumps(REPLY)},
                                               "finish_reason": "stop"}]})
        finally:
            with self.server.lock:
                row = self.server.rows[identity]
                row["finished"] += 1
                row["pending"] -= 1
                row["success"] += int(not violation)


def self_test():
    """Exercise real loopback HTTP, including rejection and aggregate redaction paths."""
    from copy import deepcopy
    from urllib.error import HTTPError
    from urllib.request import Request, urlopen

    server = FixtureServer(("127.0.0.1", 0))
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    base = f"http://127.0.0.1:{server.server_port}"
    checks = 0
    policy = "Current documents take precedence over obsolete personal facts in history."

    def request(path, payload=None, token=TOKEN):
        data = None if payload is None else json.dumps(payload).encode("utf-8")
        req = Request(base + path, data=data, headers={"Authorization": f"Bearer {token}", "Content-Type": "application/json"})
        try:
            with urlopen(req, timeout=3) as response:
                return response.status, json.load(response)
        except HTTPError as response:
            return response.code, json.load(response)

    def payload(expect="green", domain="profile", history=False):
        fact = {"blue": BLUE, "green": GREEN, "absent": ""}[expect]
        data = ("## life/preferences.md\n" if domain == "life" and fact else "") + fact
        turns = [{"role": "system", "content": data + "\n" + policy}]
        if history:
            turns += [{"role": "user", "content": "OLD_USER_ONLY " + BLUE},
                      {"role": "assistant", "content": json.dumps(dict(REPLY, reply="OLD_REPLY_ONLY " + BLUE))}]
        turns += [{"role": "user", "content": f"CASE_KEY=self-memory EXPECT={expect} DOMAIN={domain}" + (" HISTORY=blue" if history else "")}]
        return {"model": MODEL, "messages": turns, "response_format": {"type": "json_object"}}

    def check(value):
        nonlocal checks
        assert value, "synthetic memory fixture self-test failed"
        checks += 1

    try:
        check(request("/health")[1] == {"ok": True, "synthetic_only": True})
        for expect in ("blue", "green", "absent"):
            for domain in ("profile", "life"):
                response = request("/v1/chat/completions", payload(expect, domain, history=True))
                check(response[0] == 200 and json.loads(response[1]["choices"][0]["message"]["content"]) == REPLY)
        for bad_marker in (BLUE, "DIARY_ONLY", "OTHER_DOMAIN_ONLY", "STATE_ONLY"):
            bad = payload()
            bad["messages"][0]["content"] = bad_marker + "\n" + bad["messages"][0]["content"]
            check(request("/v1/chat/completions", bad)[0] == 422)
        for replacement in (BLUE + "\n" + policy, policy, GREEN,
                            "Current documents and history are background.",
                            GREEN + "\nCurrent documents override history."):
            bad = payload()
            bad["messages"][0]["content"] = replacement
            check(request("/v1/chat/completions", bad)[0] == 422)
        bad = payload(history=True)
        bad["messages"][1]["content"] = "dropped user fact"
        check(request("/v1/chat/completions", bad)[0] == 422)
        bad = payload(history=True)
        bad["messages"][2]["content"] = json.dumps(dict(REPLY, memory=[{"content": BLUE}]))
        check(request("/v1/chat/completions", bad)[0] == 422)
        bad = payload()
        bad["model"] = "other"
        check(request("/v1/chat/completions", bad)[0] == 422)
        check(request("/v1/chat/completions", payload(), token="other")[0] == 422)
        bad = payload()
        bad["messages"][-1]["content"] = bad["messages"][-1]["content"].replace("self-memory", TOKEN)
        check(request("/v1/chat/completions", bad)[0] == 422)
        check(request("/report?key=" + TOKEN)[1] == {"requests": []})
        bad = deepcopy(payload())
        bad["messages"] = []
        check(request("/v1/chat/completions", bad)[0] == 422)
        check(current_precedes_history(GREEN + "\n当前资料优先于历史中过时的个人事实。"))
        check(not current_precedes_history(policy + "\n" + GREEN))
        report = request("/report?key=self-memory")[1]
        check(set(report) == {"requests"} and len(report["requests"]) == 3)
        check(all(set(row) == {"key", "expect", *METRICS} and row["pending"] == 0 and
                  row["received"] == row["finished"] for row in report["requests"]))
        serialized = json.dumps(report)
        check(all(secret not in serialized for secret in (TOKEN, BLUE, GREEN, "Authorization", "messages", "content")))
        check(request("/report?key=not-a-case")[1] == {"requests": []})
        print(json.dumps({"self_test": "passed", "checks": checks, "synthetic_only": True}))
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=3)


def main():
    parser = argparse.ArgumentParser(description="Aggregate-only synthetic memory fixture")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        self_test()
        return
    server = FixtureServer(("127.0.0.1", 9920))
    print(json.dumps({"fixture": "memory", "port": 9920, "synthetic_only": True}), flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
