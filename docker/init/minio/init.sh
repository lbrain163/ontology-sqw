#!/bin/sh
set -e

mc alias set local http://minio:9000 "${MINIO_ROOT_USER}" "${MINIO_ROOT_PASSWORD}"

mc mb --ignore-existing local/"${MINIO_BUCKET_DOCS}"
mc mb --ignore-existing local/"${MINIO_BUCKET_EXTRACT}"

# 演示环境允许匿名读取知识文件预览
mc anonymous set download local/"${MINIO_BUCKET_DOCS}" || true

echo "[minio-init] buckets ready: ${MINIO_BUCKET_DOCS}, ${MINIO_BUCKET_EXTRACT}"
