#!/usr/bin/env python3
"""Set the administrator password once on a freshly migrated demo database."""
import getpass
import hashlib
from pathlib import Path
import subprocess
import sys


def main():
    if not sys.stdin.isatty():
        sys.exit("请在交互终端中执行。")
    password = getpass.getpass("输入 admin 初始密码（至少 12 个字符） ")
    if len(password) < 12 or password != password.strip():
        sys.exit("需要至少 12 个字符，且开头、末尾不能有空白。")
    if password != getpass.getpass("再次输入密码 "):
        sys.exit("两次输入不一致。")
    # 与 Demo 的 JwtUtil.sha256 存储格式保持一致，仅传入十六进制摘要。
    digest = hashlib.sha256(password.encode()).hexdigest()
    sql = (f"UPDATE sys_user SET password_hash='{digest}' WHERE username='admin' "
           "AND password_hash='!uninitialized'; SELECT ROW_COUNT();")
    result = subprocess.run(
        ["docker", "compose", "exec", "-T", "mysql", "sh", "-c",
         'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -N -B -u"$MYSQL_USER" "$MYSQL_DATABASE"'],
        input=sql, text=True, cwd=Path(__file__).resolve().parent, stdout=subprocess.PIPE, check=True
    )
    if result.stdout.strip() != "1":
        sys.exit("未修改任何密码，请检查管理员是否已初始化。")
    print("已初始化 admin 账号。")


if __name__ == "__main__":
    main()
