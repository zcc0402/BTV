#!/usr/bin/env bash
set -euo pipefail

# 在 BTV 项目根目录直接运行: ./sync_btv.sh
# 会自动从 ~/Downloads 找到最新的 BTV-v*.zip，覆盖当前仓库并 git push 触发 GitHub Actions 编译

REPO_DIR="$(cd "$(dirname "$0")" && pwd)"
DOWNLOAD_DIR="${1:-$HOME/Downloads}"

LATEST_ZIP="$(ls -t "$DOWNLOAD_DIR"/BTV-v*.zip 2>/dev/null | head -n 1 || true)"
if [ -z "$LATEST_ZIP" ]; then
    echo "未在 $DOWNLOAD_DIR 找到 BTV-v*.zip，请先下载源码包或传入目录参数。"
    exit 1
fi

echo "正在同步: $LATEST_ZIP -> $REPO_DIR"
unzip -o "$LATEST_ZIP" -d "$REPO_DIR" >/dev/null
chmod +x "$REPO_DIR/sync_btv.sh" 2>/dev/null || true

cd "$REPO_DIR"
git add -A
if git diff --cached --quiet; then
    echo "仓库无文件变动，无需提交。"
else
    VERSION_NAME="$(basename "$LATEST_ZIP" .zip)"
    git commit -m "chore: sync $VERSION_NAME"
    git push
    echo "推送完成，GitHub Actions 已触发编译。"
fi
