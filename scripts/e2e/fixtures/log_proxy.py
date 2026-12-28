#!/usr/bin/env python3
"""OpenAI 请求日志透传代理（本机 e2e 用）。

不做任何 mock：所有请求原样转发到上游网关（E2E_LOG_PROXY_UPSTREAM，缺省 127.0.0.1:3425），
仅把请求体逐行抄录到日志文件，供 thinking-levels「对话透传」用例断言
reasoning_effort 是否按档位透传（thinking.ts 按行正则解析）。

用法：python3 log_proxy.py [listen_port]  （缺省 E2E_LOG_PROXY_PORT 或 18081）
日志：系统临时目录下 openai_mock_requests.log（可用 E2E_THINK_MOCK_LOG 覆盖）
环境变量：E2E_LOG_PROXY_PORT / E2E_LOG_PROXY_UPSTREAM / E2E_LOG_PROXY_FALLBACK_MODEL / E2E_THINK_MOCK_LOG
"""
import http.client
import http.server
import json
import os
import sys
import tempfile
import threading
import time
import urllib.parse

LISTEN = int(sys.argv[1]) if len(sys.argv) > 1 else int(os.environ.get("E2E_LOG_PROXY_PORT", "18081"))
# 上游网关可环境化（podman/本机 profile 均为宿主机侧视角）
_up = os.environ.get("E2E_LOG_PROXY_UPSTREAM", "http://127.0.0.1:3425")
_up = _up.replace("http://", "").rstrip("/")
UPSTREAM_HOST, UPSTREAM_PORT = (_up.split(":") + ["3425"])[:2]
UPSTREAM_PORT = int(UPSTREAM_PORT)
# 环境无关（item 9）：日志路径不再写死 C:/tmp——缺省落系统临时目录，可用 E2E_THINK_MOCK_LOG 覆盖
LOG = os.environ.get("E2E_THINK_MOCK_LOG", os.path.join(tempfile.gettempdir(), "openai_mock_requests.log"))
# magpie 校验 model 名；thinking 用例自造模型名（e2e-think-*），统一改写到网关真实模型
FALLBACK_MODEL = os.environ.get("E2E_LOG_PROXY_FALLBACK_MODEL", "auto/glm-5.3-flash")

_log_lock = threading.Lock()


def rewrite_model(body: bytes) -> bytes:
    """把 e2e-* 模型名改写为 magpie 可路由的真实模型；其余原样。"""
    try:
        payload = json.loads(body.decode("utf-8"))
        model = payload.get("model")
        if isinstance(model, str) and model.startswith("e2e-"):
            payload["model"] = FALLBACK_MODEL
            return json.dumps(payload, ensure_ascii=False).encode("utf-8")
    except Exception:  # noqa: BLE001
        pass
    return body


def append_log(text: str) -> None:
    os.makedirs(os.path.dirname(LOG), exist_ok=True)
    with _log_lock, open(LOG, "a", encoding="utf-8", errors="replace") as f:
        f.write(text.rstrip("\n") + "\n")


class ProxyHandler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def _forward(self):
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length) if length else None
        if body:
            try:
                compact = json.dumps(json.loads(body.decode("utf-8")), ensure_ascii=False,
                                     separators=(",", ":"))
            except Exception:
                compact = body.decode("utf-8", errors="replace")
            single = compact.replace(chr(10), " ").replace(chr(13), " ")
            append_log(f"== REQ {time.strftime('%H:%M:%S')} {self.path}\n{single}")
            body = rewrite_model(body)

        conn = http.client.HTTPConnection(UPSTREAM_HOST, UPSTREAM_PORT, timeout=300)
        headers = {k: v for k, v in self.headers.items()
                   if k.lower() not in ("host", "connection", "transfer-encoding")}
        if body is not None:
            headers["Content-Length"] = str(len(body))
        try:
            conn.request(self.command, self.path, body=body, headers=headers)
            resp = conn.getresponse()
            data = resp.read()
            self.send_response(resp.status)
            for k, v in resp.getheaders():
                if k.lower() in ("transfer-encoding", "connection", "content-length"):
                    continue
                self.send_header(k, v)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
        except Exception as e:  # noqa: BLE001
            append_log(f"!! PROXY ERROR {self.path}: {e}")
            try:
                self.send_error(502, str(e))
            except Exception:  # noqa: BLE001
                pass
        finally:
            conn.close()

    do_GET = do_POST = do_PUT = do_DELETE = do_PATCH = do_OPTIONS = do_HEAD = _forward

    def log_message(self, fmt, *args):  # noqa: A002 - 安静模式
        pass


if __name__ == "__main__":
    server = http.server.ThreadingHTTPServer(("127.0.0.1", LISTEN), ProxyHandler)
    print(f"log proxy listening on 127.0.0.1:{LISTEN} -> {UPSTREAM_HOST}:{UPSTREAM_PORT}, log={LOG}")
    server.serve_forever()
