#!/usr/bin/env bash
set -euo pipefail

# Script: Download latest cloudflared binaries from GitHub Releases for Android
# Files are named libcloudflared.so so Android can package them into the APK
#
# Usage: Run from tunnel-sdk directory or anywhere - paths are relative to this script

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JNILIBS_DIR="$SCRIPT_DIR/src/main/jniLibs"

# 获取最新 release tag
echo "Fetching latest cloudflared release..."
LATEST_TAG=$(curl -sL https://api.github.com/repos/cloudflare/cloudflared/releases/latest | grep '"tag_name"' | sed -E 's/.*"([^"]+)".*/\1/')
echo "Latest version: $LATEST_TAG"

BASE_URL="https://github.com/cloudflare/cloudflared/releases/download/$LATEST_TAG"

# 定义下载映射 (兼容 bash 3.x): github_asset_name:jniLibs_abi_dir
ARCH_PAIRS=(
    "cloudflared-linux-arm64:arm64-v8a"
    "cloudflared-linux-arm:armeabi-v7a"
    "cloudflared-linux-386:x86"
)

# 确保目录存在
for pair in "${ARCH_PAIRS[@]}"; do
    abi_dir="${pair#*:}"
    mkdir -p "$JNILIBS_DIR/$abi_dir"
done

# 下载每个架构
for pair in "${ARCH_PAIRS[@]}"; do
    asset_name="${pair%%:*}"
    abi_dir="${pair#*:}"
    target="$JNILIBS_DIR/$abi_dir/libcloudflared.so"
    echo "Downloading $asset_name -> $abi_dir/libcloudflared.so ..."
    curl -L -o "$target" "$BASE_URL/$asset_name"
    chmod 755 "$target"
    echo "  Done: $(ls -lh "$target" | awk '{print $5}')"
done

echo ""
echo "All binaries downloaded successfully (version: $LATEST_TAG)"
echo "Location: $JNILIBS_DIR"
