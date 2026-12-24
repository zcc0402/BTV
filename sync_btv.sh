#!/usr/bin/env bash
set -euo pipefail

# 在 BTV 项目根目录直接运行: ./sync_btv.sh
# 1. 自动从 ~/Downloads 找到最新的 BTV-v*.zip 并覆盖解压到当前仓库
# 2. 自动 git commit & push 代码
# 3. 自动读取 app/build.gradle.kts 里的 versionName，打 vX.Y.Z 标签并推送，触发 GitHub Release 自动发布 APK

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
    echo "已自动推送标签 $TAG，GitHub Actions 编译完成后将自动发布到 Releases，届时可在电视 App 内一键更新。"
fi