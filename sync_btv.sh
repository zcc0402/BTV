#!/usr/bin/env bash
set -euo pipefail

# 用法:
#   ./sync_btv.sh                                      # 自动从 ~/Downloads 选版本号最高的 BTV-v*.zip
#   ./sync_btv.sh ~/Downloads/BTV-v5.4.1-AndroidTV.zip # 直接指定某个 zip 包

REPO_DIR="$(cd "$(dirname "$0")" && pwd)"
ARG="${1:-$HOME/Downloads}"

if [ -f "$ARG" ]; then
    LATEST_ZIP="$ARG"
else
    LATEST_ZIP="$(ls -1 "$ARG"/BTV-v*.zip 2>/dev/null | sort -V | tail -n 1 || true)"
fi

if [ -z "$LATEST_ZIP" ] || [ ! -f "$LATEST_ZIP" ]; then
    echo "未找到 BTV-v*.zip（检查目录: $ARG）。"
    echo "提示：如果你用的是 Safari，浏览器可能自动解压了 zip，请去废纸篓或改用 Chrome 下载。"
    exit 1
fi

echo "正在同步: $LATEST_ZIP -> $REPO_DIR"
unzip -o "$LATEST_ZIP" -d "$REPO_DIR" >/dev/null
chmod +x "$REPO_DIR/sync_btv.sh" "$REPO_DIR/scripts/precheck.py" 2>/dev/null || true

if command -v python3 >/dev/null 2>&1 && [ -f "$REPO_DIR/scripts/precheck.py" ]; then
    echo "正在运行推送前静态体检 (precheck.py)..."
    python3 "$REPO_DIR/scripts/precheck.py"
fi

cd "$REPO_DIR"
git add -A
if git diff --cached --quiet; then
    echo "代码无新变动，跳过 commit。"
else
    VERSION_NAME="$(basename "$LATEST_ZIP" .zip)"
    git commit -m "chore: sync $VERSION_NAME"
    git push
    echo "代码已推送。"
fi

APP_VER="$(sed -n 's/.*versionName[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' "$REPO_DIR/app/build.gradle.kts" | head -n 1)"
if [ -z "$APP_VER" ]; then
    echo "未能从 app/build.gradle.kts 读取 versionName，跳过自动打 Tag。"
    exit 0
fi

TAG="v$APP_VER"
if git rev-parse "$TAG" >/dev/null 2>&1; then
    echo "标签 $TAG 已存在，如需重新发布请先执行: git tag -d $TAG && git push origin :refs/tags/$TAG"
else
    git tag "$TAG"
    git push origin "$TAG"
    echo "已自动推送标签 $TAG，GitHub Actions 编译完成后将自动发布到 Releases。"
fi
