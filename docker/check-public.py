#!/usr/bin/env python3
"""从服务器外直连 README 中的演示入口，核对页面、脚本和匿名访问限制。"""

import argparse
from html.parser import HTMLParser
from http.client import HTTPSConnection, HTTPException
import ssl
from pathlib import Path
import re
import socket
from urllib.parse import urlsplit


class LoginPage(HTMLParser):
    def __init__(self):
        super().__init__()
        self.mounted = False
        self.revision = ""
        self.entry = ""

    def handle_starttag(self, tag, attrs):
        attrs = dict(attrs)
        if tag == "div" and attrs.get("id") == "app":
            self.mounted = True
        if tag == "meta" and attrs.get("name") == "git-revision":
            self.revision = attrs.get("content") or ""
        if tag == "script" and attrs.get("type") == "module":
            self.entry = attrs.get("src") or ""


def demo_address(markdown):
    section = markdown.partition("## 在线演示\n")[2].partition("\n## ")[0]
    links = set(re.findall(r"https://[0-9.]+:\d+/login(?=[`\])>\s|]|$)", section))
    if len(links) != 1:
        raise ValueError("README 在线演示章节缺少唯一的 HTTPS 登录地址")
    address = urlsplit(links.pop())
    # 只验收本项目的云主机，避免误发请求到其他地址。
    if address.hostname != "82.157.60.170" or address.port != 18080:
        raise ValueError("README 登录地址与获准的演示主机或端口不符")
    return address


def get(address, path, expected=200):
    # 直接建立 TCP 连接，不读取系统代理、不携带 Cookie、不跟随重定向。
    certificate = Path(__file__).resolve().parents[1] / "docs" / "demo.crt"
    context = ssl.create_default_context(cafile=str(certificate))
    conn = HTTPSConnection(address.hostname, address.port, timeout=10, context=context)
    try:
        conn.request("GET", path, headers={"Cache-Control": "no-cache"})
        response = conn.getresponse()
        if response.status == 502:
            raise ValueError(f"{path} 返回 502，请检查网关到前端容器的连接")
        if response.status != expected:
            raise ValueError(f"{path} 预期 HTTP {expected}，实际 {response.status}")
        # Read the whole bundle. A successful response with a truncated body can still leave a blank page.
        limit = 10 * 1024 * 1024
        size = response.length
        payload = response.read(limit + 1)
        if len(payload) > limit or (size is not None and size != len(payload)):
            raise ValueError(f"{path} 响应过大或传输不完整")
        print(f"{path}  HTTP {expected}")
        return response.headers.get_content_type(), payload
    except socket.timeout:
        raise ValueError(f"{path} 公网直连超时，请检查云防火墙、端口监听和网络") from None
    except (OSError, HTTPException) as exc:
        raise ValueError(f"{path} 公网直连失败，{exc}") from None
    finally:
        conn.close()


def check(address, revision):
    mime, html = get(address, address.path)
    page = LoginPage()
    page.feed(html.decode("utf-8", errors="replace"))
    if b"/public.js" in html:
        raise ValueError("入口仍在注入旧的访客限制")
    if mime != "text/html" or not page.mounted or not re.fullmatch(
        r"/assets/[A-Za-z0-9_.-]+\.js", page.entry
    ):
        raise ValueError("登录页不是预期的应用 HTML，或缺少同源入口脚本")
    if not re.fullmatch("[a-f0-9]{40}", page.revision):
        raise ValueError("登录页缺少有效的 git-revision")
    if revision and page.revision != revision:
        raise ValueError(f"版本不符，预期 {revision}，实际 {page.revision}")
    mime, js = get(address, page.entry)
    if mime not in ("application/javascript", "text/javascript") or not js.strip() or js.lstrip().startswith(b"<"):
        raise ValueError("未取得有效的 JavaScript，检查静态资源和前端回退规则")
    get(address, "/api/overview", expected=401)
    get(address, "/api/system/users", expected=401)
    get(address, "/ai/health", expected=404)
    print(f"公网直连验收通过，运行版本 {page.revision}")


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--revision", help="预期发布的 40 位 Git 提交号")
    args = cli.parse_args()
    if args.revision and not re.fullmatch("[a-f0-9]{40}", args.revision):
        cli.error("--revision 需要 40 位小写十六进制提交号")
    try:
        readme = Path(__file__).resolve().parents[1] / "README.md"
        check(demo_address(readme.read_text(encoding="utf-8")), args.revision)
    except (ValueError, OSError) as exc:
        raise SystemExit(f"验收失败，{exc}")
