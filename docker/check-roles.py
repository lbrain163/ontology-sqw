#!/usr/bin/env python3
"""Check a two-role deployment from its trusted host or an SSH tunnel."""
import argparse
from getpass import getpass
from http.client import HTTPConnection
import json
import sys


def request(port, path, token=None, body=None, expected=200):
    # No proxy, redirects or arbitrary remote hosts for the two account passwords.
    conn = HTTPConnection("127.0.0.1", port, timeout=20)
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    try:
        conn.request("GET" if body is None else "POST", "/api/" + path,
                     None if body is None else json.dumps(body), headers)
        reply = conn.getresponse()
        if reply.status != expected:
            raise ValueError(f"{path} 预期 HTTP {expected}，实际 {reply.status}")
        if expected != 200:
            return
        result = json.load(reply)
        if result.get("code") != 0:
            raise ValueError(f"{path} 业务校验失败")
        return result["data"]
    finally:
        conn.close()


def check(port, username, password):
    business = username == "demo"
    role = "demo_operator" if business else "system"
    data = request(port, "auth/login", body={"username": username, "password": password})
    token = data["token"]
    me = request(port, "auth/me", token)
    if me["username"] != username or me["roleCode"] != role or data["user"]["roleCode"] != role:
        raise ValueError(f"{username} 身份或角色不符")
    for endpoint in ("overview", "ontology/objects", "graph/stats", "kb/spaces", "workflow/defs", "apps"):
        request(port, endpoint, token)
    graph = {"nodes": [{"id": "a", "type": "start"}, {"id": "b", "type": "end"}],
             "edges": [{"source": "a", "target": "b"}]}
    result = request(port, "workflow/validate", token, {"definition": graph})
    if not result.get("valid"):
        raise ValueError("工作流结构校验失败")
    # This checks a business POST without saving a workflow or invoking a model.
    for endpoint in ("system/users", "system/roles"):
        request(port, endpoint, token, expected=403 if business else 200)
    print(f"{username} 登录、业务查询、工作流校验和系统权限检查通过")


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--port", default=18080, type=int, help="本机受信任的前端端口")
    args = cli.parse_args()
    if not sys.stdin.isatty():
        cli.error("请在交互终端中执行")
    try:
        request(args.port, "overview", expected=401)
        for account in ("demo", "admin"):
            check(args.port, account, getpass(f"{account} 登录密码 "))
    except (ValueError, KeyError, OSError) as exc:
        raise SystemExit(f"验收失败，{exc}")
