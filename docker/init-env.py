#!/usr/bin/env python3
"""从同目录模板生成首次启动所需的独立凭据，保留已有配置。"""

import os
from pathlib import Path
import secrets


def main():
    base = Path(__file__).resolve().parent
    template = (base / ".env.example").read_text(encoding="utf-8")
    sizes = {
        "MYSQL_ROOT_PASSWORD": 16,
        "MYSQL_PASSWORD": 16,
        "PGVECTOR_PASSWORD": 16,
        "FUSEKI_ADMIN_PASSWORD": 16,
        "MINIO_ROOT_USER": 10,
        "MINIO_ROOT_PASSWORD": 16,
        "JWT_SECRET": 32,
        "EMQX_DASHBOARD__DEFAULT_PASSWORD": 16,
        "KEYCLOAK_ADMIN_PASSWORD": 16,
    }
    lines = template.splitlines()
    for key, size in sizes.items():
        index = lines.index(key + "=")
        lines[index] += secrets.token_hex(size)

    try:
        fd = os.open(base / ".env", os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    except FileExistsError:
        print("已存在 docker/.env，未更改。")
        return
    with os.fdopen(fd, "w", encoding="utf-8") as output:
        output.write("\n".join(lines) + "\n")
    print("已生成 docker/.env。请妥善保管，勿提交到版本库。")


if __name__ == "__main__":
    main()
