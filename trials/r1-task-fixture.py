#!/usr/bin/env python3
"""Synthetic task-continuation wire contract; Python standard library only.

Run: python trials/r1-task-fixture.py
Emulator base URL: http://10.0.2.2:9919/v1 (host binds 127.0.0.1 only).
Authorization: Bearer synthetic-task-key. Never use a real provider key.

POST /v1/chat/completions: exactly system + user messages, ALPHA_ONLY with
LEARNING_ONLY or BETA_ONLY with LIFE_ONLY, and CASE_KEY=<synthetic case id>.
FOLLOW_ALPHA/FOLLOW_BETA requires the complete last successful result in user.
Models: task-contract (repeatable), task-fail-once (first ALPHA follow -> 500),
task-slow (each request gated); all other valid model names behave like contract.
Each successful response is >800 chars, <12000 chars and has a full-result tail.

GET /health: aggregate service metadata.
GET /report[?model=...&key=...]: aggregate counts by model/key/task/phase only.
Here key is a synthetic CASE_KEY correlation id, NEVER the Authorization key.
GET /release?key=... [&task=ALPHA|BETA] [&request=N]: release matching slow
requests already received; request is the per-model/key/task POST ordinal.
Release without task/request releases all current gates for the case (cleanup).
A gate times out with 504 after 15 seconds; release is not sticky for future POSTs.
No request/response bodies, headers, exception text or secrets are logged/saved.

Run local standard-library contract checks: python trials/r1-task-fixture.py --self-test
"""
from __future__ import annotations

import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import re
import threading
from urllib.parse import parse_qs, urlsplit

TOKEN = "synthetic-task-key"
KEY_RE = re.compile(r"\bCASE_KEY=([a-z0-9-]{8,80})\b")
MODEL_RE = re.compile(r"[A-Za-z0-9._-]{1,80}\Z")
GLOBAL_MARKERS = (
    "MAIN_ONLY", "MAIN_USER_ONLY", "MAIN_REPLY_ONLY", "MAIN_STATE_ONLY",
    "GLOBAL_ONLY", "GLOBAL_PROFILE_ONLY", "DIARY_ONLY", "TASK_EVENT_ONLY",
)
METRICS = (
    "received", "finished", "success", "failures", "violations", "pending",
    "gate_waiting", "released", "timeouts", "disconnects",
)


def result_text(task: str, ordinal: int) -> str:
    return (f"TASK_{task}_RESULT_V{ordinal}\n" +
            (f"Synthetic {task.lower()} result paragraph; independent task data.\n" * 65) +
            f"FULL_RESULT_TAIL_{task}")


class FixtureServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, address: tuple[str, int], gate_timeout: float = 15.0):
        super().__init__(address, Handler)
        self.condition = threading.Condition(threading.RLock())
        self.rows: dict[tuple[str, str, str, str], Counter] = {}
        self.ordinals: Counter = Counter()
        self.last_success: dict[tuple[str, str, str], tuple[int, str]] = {}
        self.follow_failures: set[tuple[str, str, str]] = set()
        self.gates: dict[tuple[str, str, str, int], threading.Event] = {}
        self.gate_timeout = gate_timeout

    def handle_error(self, request, client_address):
        # BaseServer's default prints a traceback. Keep even unexpected failures aggregate-only.
        with self.condition:
            row = self.rows.setdefault(("other", "invalid", "unknown", "invalid"), Counter())
            row["failures"] += 1
            self.condition.notify_all()

    def report(self, model: str = "", key: str = "") -> dict:
        with self.condition:
            rows = []
            for (m, k, task, phase), counts in sorted(self.rows.items()):
                if (model and m != model) or (key and k != key):
                    continue
                rows.append(dict(model=m, key=k, task=task, phase=phase,
                                 **{name: counts[name] for name in METRICS}))
            return {"requests": rows}

    def release(self, key: str, task: str = "", ordinal: int | None = None) -> int:
        released = 0
        with self.condition:
            for (_, k, t, n), event in self.gates.items():
                if k == key and (not task or task == t) and (ordinal is None or ordinal == n):
                    if not event.is_set():
                        event.set()
                        released += 1
            self.condition.notify_all()
        return released

    def begin(self, payload: dict, authorized: bool):
        """Return only synthetic labels and fixed error codes; never retain request bodies."""
        model_value = payload.get("model", "")
        model = model_value if isinstance(model_value, str) and MODEL_RE.fullmatch(model_value) else "other"
        messages = payload.get("messages")
        messages_valid = (isinstance(messages, list) and len(messages) == 2 and
                          all(isinstance(m, dict) and isinstance(m.get("content"), str) for m in messages) and
                          [m.get("role") for m in messages] == ["system", "user"])
        system = messages[0]["content"] if messages_valid else ""
        user = messages[1]["content"] if messages_valid else ""
        wire = system + "\n" + user
        keys = set(KEY_RE.findall(user))
        key = next(iter(keys)) if len(keys) == 1 else "invalid"
        present = [task for task in ("ALPHA", "BETA") if f"{task}_ONLY" in user]
        task = present[0] if len(present) == 1 else "unknown"
        phase = "follow" if task != "unknown" and f"FOLLOW_{task}" in user else "initial"
        error = ""
        if not authorized:
            error = "auth"
        elif not messages_valid or "response_format" in payload or model == "other":
            error = "shape"
        elif key == "invalid" or task == "unknown":
            error = "identity"
        elif any(marker in wire for marker in GLOBAL_MARKERS):
            error = "main_context"
        else:
            other = "BETA" if task == "ALPHA" else "ALPHA"
            domain = "LEARNING_ONLY" if task == "ALPHA" else "LIFE_ONLY"
            other_domain = "LIFE_ONLY" if task == "ALPHA" else "LEARNING_ONLY"
            foreign = (f"{other}_ONLY", f"FOLLOW_{other}", f"TASK_{other}_RESULT_",
                       f"FULL_RESULT_TAIL_{other}", other_domain)
            if domain not in system or any(marker in wire for marker in foreign):
                error = "task_context"
        identity = (model, key, task)
        row_key = (*identity, phase)
        with self.condition:
            row = self.rows.setdefault(row_key, Counter())
            row["received"] += 1
            row["pending"] += 1
            self.ordinals[identity] += 1
            ordinal = self.ordinals[identity]
            previous = self.last_success.get(identity)
            if not error and phase == "follow" and (not previous or previous[1] not in user):
                error = "previous_result"
            if not error and phase == "initial" and f"TASK_{task}_RESULT_" in user:
                error = "unexpected_result"
            status = 200
            if error:
                row["violations"] += 1
                status = 401 if error == "auth" else 422
            elif model == "task-fail-once" and task == "ALPHA" and phase == "follow" and identity not in self.follow_failures:
                self.follow_failures.add(identity)
                status, error = 500, "synthetic_once"
            gate = None
            if status == 200 and model == "task-slow":
                gate = threading.Event()
                self.gates[(*identity, ordinal)] = gate
                row["gate_waiting"] += 1
            self.condition.notify_all()
        return identity, row_key, ordinal, status, error, gate

    def finish(self, identity, row_key, ordinal, status, text, disconnected=False):
        with self.condition:
            row = self.rows[row_key]
            row["finished"] += 1
            row["pending"] -= 1
            row["success" if status == 200 else "failures"] += 1
            if disconnected:
                row["disconnects"] += 1
            if status == 200:
                previous = self.last_success.get(identity)
                if not previous or previous[0] < ordinal:
                    self.last_success[identity] = (ordinal, text)
            self.gates.pop((*identity, ordinal), None)
            self.condition.notify_all()


class Handler(BaseHTTPRequestHandler):
    server: FixtureServer
    protocol_version = "HTTP/1.1"

    def log_message(self, format, *args):
        pass

    def reply(self, status: int, value: dict) -> bool:
        data = json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        try:
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(data)
            self.wfile.flush()
            return True
        except (OSError, ValueError):
            return False
        finally:
            self.close_connection = True

    def do_GET(self):
        parsed = urlsplit(self.path)
        query = parse_qs(parsed.query)
        arg = lambda name: query.get(name, [""])[0]
        if parsed.path == "/health":
            self.reply(200, {"ok": True, "synthetic_only": True, "gate_timeout_seconds": 15})
        elif parsed.path == "/report":
            self.reply(200, self.server.report(arg("model"), arg("key")))
        elif parsed.path == "/release":
            key, task, raw = arg("key"), arg("task"), arg("request")
            if not re.fullmatch(r"[a-z0-9-]{8,80}", key) or task not in ("", "ALPHA", "BETA") or (raw and not raw.isdigit()):
                self.reply(400, {"error": "invalid_release"})
                return
            count = self.server.release(key, task, int(raw) if raw else None)
            self.reply(200, {"released": count})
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
        identity, row_key, ordinal, status, error, gate = self.server.begin(
            payload, self.headers.get("Authorization") == f"Bearer {TOKEN}")
        # No payload, messages, headers or tokens retained beyond validation.
        del payload
        if gate is not None:
            released = gate.wait(self.server.gate_timeout)
            with self.server.condition:
                row = self.server.rows[row_key]
                row["gate_waiting"] -= 1
                row["released" if released else "timeouts"] += 1
            if not released:
                status, error = 504, "gate_timeout"
        text = result_text(identity[2], ordinal) if status == 200 else ""
        body = {"choices": [{"message": {"role": "assistant", "content": text}, "finish_reason": "stop"}]} if status == 200 else {"error": {"code": error}}
        # Register successful context before writing: a client seeing a completed response
        # can immediately continue without racing last_success registration. Aggregate
        # finished/pending are updated AFTER the write, so report is a response barrier.
        if status == 200:
            with self.server.condition:
                previous = self.server.last_success.get(identity)
                if not previous or previous[0] < ordinal:
                    self.server.last_success[identity] = (ordinal, text)
        disconnected = not self.reply(status, body)
        self.server.finish(identity, row_key, ordinal, status, text, disconnected)


def self_test():
    """No external network, files, dependencies or provider credentials."""
    from urllib.error import HTTPError
    from urllib.request import Request, urlopen

    server = FixtureServer(("127.0.0.1", 0))
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    base = f"http://127.0.0.1:{server.server_port}"
    checks = 0

    def request(path, payload=None):
        data = None if payload is None else json.dumps(payload).encode()
        req = Request(base + path, data=data, headers={"Authorization": f"Bearer {TOKEN}", "Content-Type": "application/json"})
        try:
            with urlopen(req, timeout=3) as response:
                return response.status, json.load(response)
        except HTTPError as response:
            return response.code, json.load(response)

    def payload(key, model="task-contract", task="ALPHA", follow=""):
        return {"model": model, "messages": [
            {"role": "system", "content": "LEARNING_ONLY" if task == "ALPHA" else "LIFE_ONLY"},
            {"role": "user", "content": f"{task}_ONLY CASE_KEY={key}\n{follow}"},
        ]}

    def content(response):
        return response[1]["choices"][0]["message"]["content"]

    try:
        assert request("/health")[0] == 200
        checks += 1
        first = request("/v1/chat/completions", payload("self-contract"))
        assert first[0] == 200 and len(content(first)) > 800 and content(first).endswith("FULL_RESULT_TAIL_ALPHA")
        checks += 1
        continued = request("/v1/chat/completions", payload("self-contract", follow="FOLLOW_ALPHA\n" + content(first)))
        assert continued[0] == 200 and "TASK_ALPHA_RESULT_V2" in content(continued)
        checks += 1
        bad = request("/v1/chat/completions", payload("self-contract", follow="FOLLOW_ALPHA\nMAIN_ONLY\n" + content(continued)))
        assert bad[0] == 422
        checks += 1
        bad = request("/v1/chat/completions", payload("self-contract", follow="FOLLOW_ALPHA"))
        assert bad[0] == 422
        checks += 1
        bad = request("/v1/chat/completions", payload("self-contract", follow="BETA_ONLY LIFE_ONLY"))
        assert bad[0] == 422
        checks += 1
        initial = request("/v1/chat/completions", payload("self-failonce", "task-fail-once"))
        follow = payload("self-failonce", "task-fail-once", follow="FOLLOW_ALPHA\n" + content(initial))
        assert request("/v1/chat/completions", follow)[0] == 500
        assert request("/v1/chat/completions", follow)[0] == 200
        checks += 2
        with ThreadPoolExecutor(max_workers=2) as pool:
            a = pool.submit(request, "/v1/chat/completions", payload("self-parallel", "task-slow"))
            b = pool.submit(request, "/v1/chat/completions", payload("self-parallel", "task-slow", "BETA"))
            with server.condition:
                assert server.condition.wait_for(lambda: sum(r["gate_waiting"] for r in server.rows.values()) == 2, timeout=3)
            released = request("/release?key=self-parallel")[1]["released"]
            assert released == 2 and a.result()[0] == b.result()[0] == 200
            checks += 1
        # Retry may complete before the old cancelled response is released. Fixture state
        # must also be monotonic, otherwise a correct Android retry gets a false violation.
        with ThreadPoolExecutor(max_workers=2) as pool:
            key = "self-lateold"
            def wait_gate(ordinal):
                with server.condition:
                    assert server.condition.wait_for(lambda: ("task-slow", key, "ALPHA", ordinal) in server.gates, timeout=3)
            first = pool.submit(request, "/v1/chat/completions", payload(key, "task-slow"))
            wait_gate(1)
            request(f"/release?key={key}&task=ALPHA&request=1")
            original = content(first.result())
            old = pool.submit(request, "/v1/chat/completions", payload(key, "task-slow", follow="FOLLOW_ALPHA\n" + original))
            wait_gate(2)
            retry = pool.submit(request, "/v1/chat/completions", payload(key, "task-slow", follow="FOLLOW_ALPHA\n" + original))
            wait_gate(3)
            request(f"/release?key={key}&task=ALPHA&request=3")
            newest = content(retry.result())
            request(f"/release?key={key}&task=ALPHA&request=2")
            assert old.result()[0] == 200
            next_follow = pool.submit(request, "/v1/chat/completions", payload(key, "task-slow", follow="FOLLOW_ALPHA\n" + newest))
            wait_gate(4)
            request(f"/release?key={key}&task=ALPHA&request=4")
            assert next_follow.result()[0] == 200
            checks += 1
        server.gate_timeout = 0.01  # Exercise the production timeout branch without a 15s test stall.
        assert request("/v1/chat/completions", payload("self-timeout", "task-slow"))[0] == 504
        checks += 1
        assert request("/v1/chat/completions", payload("self-generic", "task-generic"))[0] == 200
        checks += 1
        report = request("/report?key=self-parallel")[1]
        assert set(report) == {"requests"} and len(report["requests"]) == 2
        assert all(set(row) == {"model", "key", "task", "phase", *METRICS} and row["pending"] == row["violations"] == 0 for row in report["requests"])
        checks += 1
        print(json.dumps({"self_test": "passed", "checks": checks, "synthetic_only": True}))
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=3)


def main():
    parser = argparse.ArgumentParser(description="Aggregate-only synthetic task fixture")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        self_test()
        return
    server = FixtureServer(("127.0.0.1", 9919))
    print(json.dumps({"fixture": "task", "port": 9919, "synthetic_only": True}), flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        # No disk report or request dump at shutdown.
        with server.condition:
            for event in server.gates.values():
                event.set()
        server.server_close()


if __name__ == "__main__":
    main()
