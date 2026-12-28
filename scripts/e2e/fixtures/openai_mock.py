#!/usr/bin/env python3
"""OpenAI 兼容 mock（思考强度 E2E 用，环境无关）。

服务 thinking-levels.spec 与 http-main-chain.mjs 里 baseUrl 指向本 mock 的大模型：
- POST /v1/chat/completions（兼容不带 /v1 前缀的 /chat/completions）：返回固定普通对话内容，
  不做真实推理。请求体逐条紧凑化成单行 JSON 后追加到请求日志，供「对话透传」用例断言
  reasoning_effort 是否按档位透传（thinking.ts readEffortsAfter 按「模型名 → 行内
  reasoning_effort 值/缺失→"<absent>"」解析；日志保留请求里的原始 model 名，不改写）。
- GET /v1/models：返回固定模型列表（客户端探测兜底）。
- 请求体带 "stream": true 时返回 SSE 分块（流式路径兜底，事件内容同非流式应答）。

环境无关性（Windows 原生与 podman/docker 容器场景一致）：
- 请求日志默认写系统临时目录（Windows: %TEMP%，Linux 容器: /tmp）下的
  openai_mock_requests.log，可用环境变量 E2E_THINK_MOCK_LOG 覆盖；测试侧
  （e2e/support/thinking.ts）默认读同一约定路径，两侧无需配置即对齐；
- 监听绑定所有网卡：宿主机经 127.0.0.1、容器经 host.docker.internal（podman gvproxy /
  docker extra_hosts host-gateway）都可达；
- 端口 = 第 1 个命令行参数（默认 18081）或环境变量 E2E_THINK_MOCK_PORT；
- 仅依赖 Python 标准库（http.server/json），任何带 python3 的环境可直接运行。

用法：python3 fixtures/openai_mock.py [port]     # 或 bash scripts/e2e/setup-env.sh mocks
实例侧模型 baseUrl 按环境配置：本机原生 http://127.0.0.1:18081/v1，
容器化实例 http://host.docker.internal:18081/v1（见 .env.e2e / fixtures/.env.podman）。
"""
import json
import os
import sys
import tempfile
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

LISTEN = int(
    sys.argv[1] if len(sys.argv) > 1 else os.environ.get("E2E_THINK_MOCK_PORT", "18081")
)
# 默认落系统临时目录（跨平台一致），env 覆盖与测试侧（thinking.ts E2E_THINK_MOCK_LOG）同名
LOG = os.environ.get(
    "E2E_THINK_MOCK_LOG",
    os.path.join(tempfile.gettempdir(), "openai_mock_requests.log"),
)
# 固定普通对话内容（原脚本口径：mock 不产出 S2SQL，解析链路走后续处理器即可）
MOCK_TEXT = "你好，我是 openai_mock（e2e 固定应答）。"

_lock = threading.Lock()


def append_log(text: str) -> None:
    os.makedirs(os.path.dirname(LOG) or ".", exist_ok=True)
    with _lock, open(LOG, "a", encoding="utf-8", errors="replace") as f:
        f.write(text.rstrip("\n") + "\n")


def compact_line(body: bytes) -> str:
    """请求体紧凑化为单行（langchain4j 发的是多行宽间距 JSON，断言按行过滤）。"""
    try:
        return json.dumps(json.loads(body.decode("utf-8")), ensure_ascii=False)
    except Exception:  # noqa: BLE001
        return body.decode("utf-8", errors="replace").replace("\r", " ").replace("\n", " ")


def completion_payload(model: str) -> dict:
    return {
        "id": f"chatcmpl-e2e-mock-{int(time.time() * 1000)}",
        "object": "chat.completion",
        "created": int(time.time()),
        "model": model or "e2e-mock",
        "choices": [
            {
                "index": 0,
                "message": {"role": "assistant", "content": MOCK_TEXT},
                "finish_reason": "stop",
            }
        ],
        "usage": {"prompt_tokens": 8, "completion_tokens": 8, "total_tokens": 16},
    }


class MockHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    # 死连接兜底：读挂起的 keep-alive 最多保 300s（正常应答后即关连接，不会走到）
    timeout = 300

    def _read_body(self) -> bytes:
        length = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(length) if length else b""

    def _log_request(self, body: bytes) -> None:
        if not body:
            return
        append_log(f"== REQ {time.strftime('%H:%M:%S')} {self.path}\n{compact_line(body)}")

    def _reply_json(self, payload: dict, status: int = 200) -> None:
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        # 显式短连接：应答后即关闭，客户端连接池不缓存本连接（防陈旧复用静默丢 POST）
        self.send_header("Connection", "close")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)
        self.wfile.flush()

    def _reply_sse(self, payload: dict, include_usage: bool = False) -> None:
        """OpenAI 流式应答：逐块写+逐块 flush（首块紧跟响应头），finish 终块必发，
        include_usage 时按 OpenAI 规范追加 choices=[] + usage 终块，[DONE] 收口。"""
        base = {
            "id": payload["id"],
            "object": "chat.completion.chunk",
            "created": payload["created"],
            "model": payload["model"],
        }
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-cache")
        # 显式短连接：SSE 结束即关闭，连接池不回收本连接（防陈旧复用）
        self.send_header("Connection", "close")
        self.end_headers()
        # 首块紧跟响应头立即出网
        chunk = dict(base)
        chunk["choices"] = [
            {"index": 0,
             "delta": {"role": "assistant", "content": MOCK_TEXT},
             "finish_reason": None}
        ]
        self.wfile.write(f"data: {json.dumps(chunk, ensure_ascii=False)}\n\n".encode("utf-8"))
        self.wfile.flush()
        done = dict(base)
        done["choices"] = [{"index": 0, "delta": {}, "finish_reason": "stop"}]
        self.wfile.write(f"data: {json.dumps(done, ensure_ascii=False)}\n\n".encode("utf-8"))
        self.wfile.flush()
        if include_usage:
            usage_chunk = dict(base)
            usage_chunk["choices"] = []
            usage_chunk["usage"] = payload.get("usage") or {
                "prompt_tokens": 8, "completion_tokens": 8, "total_tokens": 16}
            self.wfile.write(f"data: {json.dumps(usage_chunk, ensure_ascii=False)}\n\n".encode("utf-8"))
            self.wfile.flush()
        self.wfile.write(b"data: [DONE]\n\n")
        self.wfile.flush()

    def do_POST(self):  # noqa: N802 - http.server 命名约定
        body = self._read_body()
        self._log_request(body)
        try:
            payload = json.loads(body.decode("utf-8")) if body else {}
        except Exception:  # noqa: BLE001
            payload = {}
        model = payload.get("model") if isinstance(payload, dict) else None
        completion = completion_payload(model if isinstance(model, str) else "")
        include_usage = bool(isinstance(payload, dict)
                             and (payload.get("stream_options") or {}).get("include_usage"))
        if isinstance(payload, dict) and payload.get("stream"):
            self._reply_sse(completion, include_usage)
        else:
            self._reply_json(completion)

    def do_GET(self):  # noqa: N802 - http.server 命名约定
        if self.path.rstrip("/").endswith("/models"):
            self._reply_json({"object": "list", "data": [{"id": "e2e-mock", "object": "model"}]})
        elif self.path.rstrip("/").endswith("/healthz"):
            self._reply_json({"status": "ok"})
        else:
            self._reply_json({"status": "ok", "path": self.path})

    def log_message(self, fmt, *args):  # noqa: A002 - 安静模式
        pass


class MockHTTPServer(ThreadingHTTPServer):
    """线程版 HTTP 服务器：守护线程 + 大 backlog + 禁 Nagle（流式小块即时出网）。"""
    daemon_threads = True
    request_queue_size = 128
    disable_nagle_algorithm = True


if __name__ == "__main__":
    server = MockHTTPServer(("", LISTEN), MockHandler)
    print(f"openai_mock listening on 0.0.0.0:{LISTEN}, log={LOG}", flush=True)
    server.serve_forever()
