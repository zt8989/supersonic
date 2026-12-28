#!/usr/bin/env python3
"""podman 1:1 环境启动器：拉起 compose 栈并等待实例就绪。

用法：python up.py [--timeout 600]
  - SUPERSONIC_JWT_SECRET 自动从同目录 compose.env 读取
  - 端口：本脚本等待的是网关（webapp-proxy.py）地址：PODMAN_GATEWAY_URL/PODMAN_GATEWAY_PORT（缺省 19080）；
    注意这与 podman-compose.yml 的 E2E_APP_HOST_PORT（直连后端容器端口，缺省 19081）是两个不同变量，勿混淆
"""
import argparse, json, os, subprocess, sys, time, urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
# 环境无关（item 9）：网关地址不再写死 19080——优先 PODMAN_GATEWAY_URL，
# 其次按 PODMAN_GATEWAY_PORT 拼装，与 webapp-proxy.py 的注入口径一致
BASE = os.environ.get("PODMAN_GATEWAY_URL") or (
    f"http://localhost:{os.environ.get('PODMAN_GATEWAY_PORT', '19080')}")


def load_jwt():
    path = os.path.join(HERE, "compose.env")
    with open(path, encoding="utf-8") as f:
        for line in f:
            if line.startswith("SUPERSONIC_JWT_SECRET="):
                return line.strip().split("=", 1)[1]
    raise SystemExit(f"JWT secret not found in {path}")


def up():
    env = dict(os.environ)
    env["SUPERSONIC_JWT_SECRET"] = load_jwt()
    subprocess.run(
        ["podman-compose", "-f", os.path.join(HERE, "podman-compose.yml"), "up", "-d"],
        check=True, env=env,
    )


def wait_ready(timeout_s):
    print(f"waiting for {BASE} (max {timeout_s}s)...")
    deadline = time.time() + timeout_s
    last = None
    while time.time() < deadline:
        try:
            with urllib.request.urlopen(BASE + "/", timeout=5) as r:
                print("instance ready, http", r.status)
                return True
        except urllib.error.HTTPError as e:
            print("instance ready, http", e.code)
            return True
        except Exception as e:
            last = e
        time.sleep(5)
    print("not ready:", last)
    return False


def containers():
    out = subprocess.run(["podman", "ps", "--format", "{{.Names}} {{.Status}}"],
                         capture_output=True, text=True).stdout
    print(out.strip())


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--timeout", type=int, default=600)
    a = ap.parse_args()
    up()
    ok = wait_ready(a.timeout)
    containers()
    sys.exit(0 if ok else 1)
