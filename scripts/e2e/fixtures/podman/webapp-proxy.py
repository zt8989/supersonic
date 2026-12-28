#!/usr/bin/env python3
"""podman 1:1 环境的同源网关（19080）：
- /webapp/* 与 /  → 本地 release 前端构建产物（静态）
- 其余（/api、/swagger…）→ 代理到 podman 里的 supersonic_standalone（19081）
替代官方 supersonic-webapp 镜像（docker.io 被墙、镜像源缺货时的兜底）。
SSE 流式（AG-UI）按 chunk 透传。
"""
import os
import socketserver
import sys
import threading
import urllib.error
import urllib.request

import http.server

STATIC_ROOT = os.environ.get("PODMAN_WEBAPP_ROOT") or os.path.join(
    os.environ.get("SUPERSONIC_DEPLOY_DIR", os.path.expanduser(os.path.join("~", "Documents", "workspace", "supersonic_deploy"))),
    "release", "supersonic-standalone-1.0.0-SNAPSHOT", "webapp",
)
# 环境无关（item 9）：静态根不再写死 %USERPROFILE% Windows 展开式——
# 优先 PODMAN_WEBAPP_ROOT，其次 SUPERSONIC_DEPLOY_DIR（与 setup-env.sh 同一约定），
# 缺省展开 ~/Documents/workspace/supersonic_deploy（跨平台 home 约定）
BACKEND = os.environ.get("PODMAN_BACKEND", "http://127.0.0.1:19081")
PORT = int(os.environ.get("PODMAN_GATEWAY_PORT", "19080"))

MIME = {
    ".html": "text/html; charset=utf-8", ".js": "application/javascript",
    ".css": "text/css", ".png": "image/png", ".jpg": "image/jpeg", ".svg": "image/svg+xml",
    ".ico": "image/x-icon", ".json": "application/json", ".woff": "font/woff",
    ".woff2": "font/woff2", ".ttf": "font/ttf", ".map": "application/json",
    ".mp3": "audio/mpeg", ".gif": "image/gif", ".txt": "text/plain",
}


class Gateway(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass

    def _is_api(self):
        p = self.path
        return not (p == "/" or p.startswith("/webapp/") or p.startswith("/webapp?"))

    def _static(self):
        path = self.path.split("?", 1)[0].split("#", 1)[0]
        if path == "/":
            self.send_response(302)
            self.send_header("Location", "/webapp/")
            self.end_headers()
            return
        rel = path[len("/webapp/"):] if path.startswith("/webapp/") else path
        rel = rel.replace("/", os.sep).lstrip(os.sep)
        full = os.path.normpath(os.path.join(STATIC_ROOT, rel))
        if not full.startswith(os.path.normpath(STATIC_ROOT)) or not os.path.isfile(full):
            # SPA 回退
            index = os.path.join(STATIC_ROOT, "index.html")
            if os.path.isfile(index):
                with open(index, "rb") as f:
                    data = f.read()
                self.send_response(200)
                self.send_header("Content-Type", MIME[".html"])
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
            else:
                self.send_error(404)
            return
        ext = os.path.splitext(full)[1].lower()
        with open(full, "rb") as f:
            data = f.read()
        self.send_response(200)
        self.send_header("Content-Type", MIME.get(ext, "application/octet-stream"))
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-cache")
        self.end_headers()
        self.wfile.write(data)

    def _proxy(self):
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length) if length else None
        req = urllib.request.Request(BACKEND + self.path, method=self.command,
                                     data=body,
                                     headers={k: v for k, v in self.headers.items()
                                              if k.lower() not in ("host", "connection")})
        try:
            resp = urllib.request.urlopen(req, timeout=600)
        except urllib.error.HTTPError as e:
            resp = e
        except Exception as e:  # noqa: BLE001
            self.send_error(502, str(e))
            return
        self.send_response(resp.status)
        is_stream = "text/event-stream" in (resp.headers.get("Content-Type") or "")
        for k, v in resp.headers.items():
            if k.lower() in ("transfer-encoding", "connection", "content-length"):
                continue
            self.send_header(k, v)
        if not is_stream:
            data = resp.read()
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            return
        # SSE / 流式：按 chunk 透传
        # 关键：HTTP/1.1 下无分帧（无 Content-Length/chunked）的响应体会让
        # undici(fetch)/chromium 等严格客户端等到天荒地老——必须声明
        # Connection: close 并在结束时真正断开，客户端读到 EOF 即完成。
        self.send_header("Connection", "close")
        self.close_connection = True
        self.end_headers()
        try:
            while True:
                chunk = resp.read(1024)
                if not chunk:
                    break
                self.wfile.write(chunk)
                self.wfile.flush()
        except Exception:  # noqa: BLE001
            pass

    def do_GET(self):
        self._static() if not self._is_api() else self._proxy()

    def do_POST(self):
        self._proxy()

    def do_PUT(self):
        self._proxy()

    def do_DELETE(self):
        self._proxy()

    def do_PATCH(self):
        self._proxy()

    def do_OPTIONS(self):
        self._proxy()

    def do_HEAD(self):
        self._static() if not self._is_api() else self._proxy()


class Server(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


if __name__ == "__main__":
    print(f"podman gateway on :{PORT} (static={STATIC_ROOT} -> backend={BACKEND})")
    Server(("127.0.0.1", PORT), Gateway).serve_forever()
