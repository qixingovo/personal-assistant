"""R1 response-format HTTP fixture. Start: python trials/r1-format-fixture.py

Android emulator endpoint: http://10.0.2.2:9918/v1
GET /report returns only aggregate model/format/count metadata. No auth,
messages, provider bodies, or request bodies are logged or persisted.
"""
import argparse
import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

TOKEN = "synthetic-r1-key"
FIXTURE_SECRET = "fixture-secret-must-not-leak"
MODELS = frozenset({"json-contract", "plain", "missing", "truncated",
                    "reasoning-only", "blank-json", "empty-reasoning",
                    "unsupported", "content-filter", "diag-contract", "aborted",
                    "insufficient-system-resource", "main-contract",
                    "attachment-text", "attachment-vision"})
REPLY = "我是你的手机个人助理"
DIAGNOSTIC_TEXT_SYSTEM = "This is a connectivity test. Reply only with OK."
DIAGNOSTIC_JSON_SYSTEM = (
    'Return a JSON object only. Example: {"reply":"OK","tasks":[],"memory":[],"todos":[]}. '
    "Use exactly these four fields. No actions are requested."
)
DIAGNOSTIC_TEXT_USER = "Reply with OK."
DIAGNOSTIC_JSON_USER = "Return the example JSON object only."
USAGE = {"prompt_tokens": 11, "completion_tokens": 7, "total_tokens": 18}
COUNTS = {}
LOCK = threading.Lock()
REPORT_PATH = None


def report(model=None):
    with LOCK:
        return {"requests": [
            {"model": name, "format": fmt, "count": count}
            for (name, fmt), count in sorted(COUNTS.items())
            if model is None or name == model
        ]}


def record(model, fmt):
    with LOCK:
        key = (model, fmt)
        COUNTS[key] = COUNTS.get(key, 0) + 1
        if REPORT_PATH is not None:
            data = {"requests": [
                {"model": name, "format": kind, "count": count}
                for (name, kind), count in sorted(COUNTS.items())
            ]}
            REPORT_PATH.write_text(json.dumps(data, ensure_ascii=False), encoding="utf-8")


def diagnostic_contract(body):
    """Reject any history, extra personal fields or non-fixed diagnostic input."""
    allowed = {"model", "messages", "temperature", "max_tokens", "response_format"}
    if set(body) - allowed:
        return False
    messages = body.get("messages")
    if not isinstance(messages, list) or len(messages) != 2:
        return False
    if any(not isinstance(message, dict) or set(message) != {"role", "content"}
           for message in messages):
        return False
    if [message["role"] for message in messages] != ["system", "user"]:
        return False
    pair = (messages[0]["content"], messages[1]["content"])
    if pair == (DIAGNOSTIC_JSON_SYSTEM, DIAGNOSTIC_JSON_USER):
        return body.get("response_format") == {"type": "json_object"}
    if pair == (DIAGNOSTIC_TEXT_SYSTEM, DIAGNOSTIC_TEXT_USER):
        return "response_format" not in body or body["response_format"] == {"type": "text"}
    return False


def main_contract(body):
    """Validate main-chat wire shape without storing any personal request text."""
    if body.get("response_format") != {"type": "json_object"}:
        return False
    messages = body.get("messages")
    if not isinstance(messages, list) or len(messages) < 2:
        return False
    if any(not isinstance(message, dict) or set(message) != {"role", "content"}
           or not isinstance(message["content"], str) for message in messages):
        return False
    if messages[0]["role"] != "system" or messages[-1]["role"] != "user":
        return False
    system = messages[0]["content"]
    example = {"reply": "你好，有什么可以帮你？", "tasks": [], "memory": [], "todos": []}
    decoder = json.JSONDecoder()
    example_end = None
    for offset, char in enumerate(system):
        if char != "{":
            continue
        try:
            value, end = decoder.raw_decode(system, offset)
        except ValueError:
            continue
        if value == example and "JSON" in system[:offset]:
            example_end = end
    if example_end is None:
        return False
    # Check semantic markers after a real JSON example, not the complete prompt string.
    protocol = system[example_end:].strip()
    if not all(word in protocol for word in (
            "reply", "tasks", "memory", "todos", "数组", "四字段", "新操作", "空数组")):
        return False
    ending = protocol.splitlines()[-1]
    if not all(word in ending for word in ("{", "}", "Markdown", "思考过程")):
        return False
    for message in messages[1:]:
        if message["role"] == "user":
            continue
        if message["role"] != "assistant":
            return False
        try:
            plan = json.loads(message["content"])
        except ValueError:
            return False
        if not isinstance(plan, dict) or set(plan) != {"reply", "tasks", "memory", "todos"}:
            return False
        if not isinstance(plan["reply"], str) or any(plan[key] != [] for key in ("tasks", "memory", "todos")):
            return False
    return True


def attachment_contract(body, vision):
    """Validate current-turn read-only attachment requests without retaining content."""
    if "response_format" in body:
        return False
    messages = body.get("messages")
    if not isinstance(messages, list) or len(messages) != 2:
        return False
    if messages[0].get("role") != "system" or "附件只读问答模块" not in messages[0].get("content", ""):
        return False
    last = messages[1]
    if last.get("role") != "user":
        return False
    content = last.get("content")
    if vision:
        if not isinstance(content, list) or len(content) < 2:
            return False
        text_part = content[0]
        image_parts = content[1:]
        if text_part.get("type") != "text":
            return False
        valid_images = all(part.get("type") == "image_url" and
                           part.get("image_url", {}).get("url", "").startswith("data:image/jpeg;base64,")
                           for part in image_parts)
        if "Synthetic document body" in text_part.get("text", ""):
            return len(image_parts) == 1 and valid_images
        if "分析这六张图片" in text_part.get("text", ""):
            return len(image_parts) == 6 and valid_images
        return False
    return (isinstance(content, str) and "Synthetic document body" in content and
            "行" in content and "总结" in content)


def attachment_rejection_metadata(body):
    """Structure-only diagnostics; never emits text, image data, URLs or credentials."""
    messages = body.get("messages") if isinstance(body.get("messages"), list) else []
    roles = [message.get("role") if isinstance(message, dict) else "invalid" for message in messages]
    kinds = [type(message.get("content")).__name__ if isinstance(message, dict) else "invalid" for message in messages]
    system = messages[0].get("content", "") if messages and isinstance(messages[0], dict) else ""
    last = messages[-1].get("content") if messages and isinstance(messages[-1], dict) else None
    text = last if isinstance(last, str) else ""
    if isinstance(last, list) and last and isinstance(last[0], dict):
        text = last[0].get("text", "")
    return {
        "keys": sorted(body.keys()), "message_count": len(messages), "roles": roles,
        "content_kinds": kinds, "text_length": len(text),
        "system_marker": isinstance(system, str) and "附件只读问答模块" in system,
        "prompt_header": "附件问答" in text, "asset_name": "document.txt" in text,
        "document_marker": "Synthetic document body" in text,
        "line_marker": "行" in text, "query_marker": "总结" in text,
    }


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def send_json(self, status, value):
        payload = json.dumps(value, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(payload)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(payload)

    def do_GET(self):
        target = urlsplit(self.path)
        if target.path != "/report":
            self.send_json(404, {"error": "fixture route not found"})
            return
        selected = parse_qs(target.query).get("model", [None])[0]
        self.send_json(200, report(selected))

    def do_POST(self):
        if urlsplit(self.path).path != "/v1/chat/completions":
            self.close_connection = True
            self.send_json(404, {"error": "fixture route not found"})
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if not 0 < length <= 1024 * 1024:
                raise ValueError("invalid size")
            body = json.loads(self.rfile.read(length))
            if not isinstance(body, dict):
                raise ValueError("invalid object")
        except (ValueError, UnicodeError):
            self.close_connection = True
            self.send_json(400, {"error": "invalid fixture request"})
            return
        if self.headers.get("Authorization") != "Bearer " + TOKEN:
            self.send_json(401, {"error": "fixture authentication failed"})
            return
        model = body.get("model")
        model = model if isinstance(model, str) and model in MODELS else "unknown"
        response_format = body.get("response_format")
        fmt = response_format.get("type") if isinstance(response_format, dict) else None
        fmt = fmt if isinstance(fmt, str) and fmt in {"json_object", "text"} else (
            "missing" if response_format is None else "other")
        record(model, fmt)
        if model == "unknown":
            self.send_json(400, {"error": "unknown fixture model"})
            return
        if model == "main-contract" and not main_contract(body):
            self.send_json(400, {"error": "invalid main-chat contract: " + FIXTURE_SECRET})
            return
        if model == "diag-contract" and not diagnostic_contract(body):
            self.send_json(400, {"error": "invalid diagnostic contract: " + FIXTURE_SECRET})
            return
        if model == "attachment-text" and not attachment_contract(body, False):
            print("attachment text rejected: " + json.dumps(attachment_rejection_metadata(body)), flush=True)
            self.send_json(400, {"error": "invalid document attachment contract: " + FIXTURE_SECRET})
            return
        if model == "attachment-vision" and not attachment_contract(body, True):
            print("attachment vision rejected: " + json.dumps(attachment_rejection_metadata(body)), flush=True)
            self.send_json(400, {"error": "invalid vision attachment contract: " + FIXTURE_SECRET})
            return
        if model == "unsupported":
            self.send_json(400, {"error": {
                "message": "response_format json_object unsupported: " + FIXTURE_SECRET,
                "type": "invalid_request_error"}})
            return
        complete = json.dumps({"reply": REPLY, "tasks": [], "memory": [], "todos": []},
                              ensure_ascii=False)
        content, finish = complete, "stop"
        message = {"role": "assistant"}
        if model == "diag-contract":
            content = (json.dumps({"reply": "OK", "tasks": [], "memory": [], "todos": []})
                       if fmt == "json_object" else "OK")
        elif model in {"attachment-text", "attachment-vision"}:
            content = "附件合成回复【document.txt，第 1–2 行】"
        elif model == "plain" or (model == "json-contract" and fmt != "json_object"):
            content = REPLY
        elif model == "missing":
            content = '{"reply":"hi"}'
        elif model == "truncated":
            content, finish = '{"reply":"我是你的手机个人', "length"
        elif model == "reasoning-only":
            content = ""
            message["reasoning_content"] = "fixture reasoning text is not a user reply"
        elif model == "blank-json":
            content = "   "
            message["reasoning_content"] = None
        elif model == "empty-reasoning":
            content = ""
            message["reasoning_content"] = ""
        elif model == "content-filter":
            # Valid JSON deliberately proves transport rejection precedes plan execution.
            finish = "content_filter"
        elif model == "aborted":
            finish = "aborted"
        elif model == "insufficient-system-resource":
            finish = "insufficient_system_resource"
        message["content"] = content
        self.send_json(200, {"choices": [
            {"index": 0, "message": message, "finish_reason": finish}], "usage": USAGE})


class Server(ThreadingHTTPServer):
    daemon_threads = True

    def handle_error(self, request, client_address):
        # Never print exception/request text, even for a disconnected client.
        pass


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=9918)
    parser.add_argument("--report", type=Path, help="optional aggregate JSON report path")
    args = parser.parse_args()
    global REPORT_PATH
    REPORT_PATH = args.report
    if REPORT_PATH is not None:
        REPORT_PATH.write_text(json.dumps(report()), encoding="utf-8")
    print(f"R1 format fixture listening on {args.host}:{args.port}", flush=True)
    with Server((args.host, args.port), Handler) as server:
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    main()
