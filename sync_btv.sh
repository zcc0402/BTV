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

# 版本号以 zip 包名为准：BTV-v5.19.0-AndroidTV.zip -> v5.19.0
ZIP_BASENAME="$(basename "$LATEST_ZIP" .zip)"
TAG="${ZIP_BASENAME#BTV-}"
TAG="${TAG%%-*}"
if [[ ! "$TAG" =~ ^v[0-9]+(\.[0-9]+)*$ ]]; then
    echo "无法从 zip 文件名解析版本号: $ZIP_BASENAME（期望格式 BTV-v<版本号>-AndroidTV.zip）。"
    exit 1
fi

echo "正在同步: $LATEST_ZIP -> $REPO_DIR (Tag: $TAG)"

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT
unzip -q "$LATEST_ZIP" -d "$TMP_DIR"

# 兼容两种 zip 结构：文件直接在根目录，或包在一层同名目录中
TOP_COUNT="$(find "$TMP_DIR" -mindepth 1 -maxdepth 1 | wc -l | tr -d ' ')"
TOP_ENTRY="$(find "$TMP_DIR" -mindepth 1 -maxdepth 1 | head -n 1)"
SRC_DIR="$TMP_DIR"
if [ "$TOP_COUNT" -eq 1 ] && [ -d "$TOP_ENTRY" ]; then
    SRC_DIR="$TOP_ENTRY"
fi
if [ ! -f "$SRC_DIR/settings.gradle.kts" ] || [ ! -d "$SRC_DIR/app" ]; then
    echo "zip 结构异常，未找到 settings.gradle.kts / app 目录: $SRC_DIR"
    exit 1
fi

# 不覆盖本脚本自身（zip 里可能带旧版 sync_btv.sh，避免运行时被替换）
rsync -a --exclude='sync_btv.sh' --exclude='.git/' "$SRC_DIR"/ "$REPO_DIR"/
chmod +x "$REPO_DIR/sync_btv.sh"

SRC_APP_VER="$(sed -n 's/.*versionName[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' "$SRC_DIR/app/build.gradle.kts" | head -n 1 || true)"
if [ -n "$SRC_APP_VER" ] && [ "$SRC_APP_VER" != "${TAG#v}" ]; then
    echo "警告：zip 内 versionName=$SRC_APP_VER 与包名版本不一致，Tag 仍以包名为准。"
fi

cd "$REPO_DIR"
git add -A
if git diff --cached --quiet; then
    echo "代码无新变动，跳过 commit。"
else
    git commit -m "chore: sync $ZIP_BASENAME"
    git push
    echo "代码已推送。"
fi

HEAD_SHA="$(git rev-parse HEAD)"
REMOTE_TAG_SHA="$(git ls-remote --tags origin "refs/tags/$TAG" | awk '{print $1; exit}')"
LOCAL_TAG_SHA="$(git rev-parse -q --verify "refs/tags/$TAG^{commit}" || true)"

if [ "$REMOTE_TAG_SHA" = "$HEAD_SHA" ] && [ "$LOCAL_TAG_SHA" = "$HEAD_SHA" ]; then
    echo "标签 $TAG 已指向当前提交，无需重复推送。"
    exit 0
fi

# 已存在旧标签时自动清理（本地可能不存在，忽略删除失败），再按当前提交重建
git tag -d "$TAG" >/dev/null 2>&1 || true
if [ -n "$REMOTE_TAG_SHA" ]; then
    git push origin --delete "$TAG"
    echo "已删除远程旧标签 $TAG。"
fi

git tag "$TAG"
git push origin "$TAG"
echo "已自动推送标签 $TAG，GitHub Actions 编译完成后将自动发布到 Releases。"
