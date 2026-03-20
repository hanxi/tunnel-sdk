#!/usr/bin/env bash
set -euo pipefail

# Script: Download cloudflared binaries from Termux packages for Android
# Termux provides Android-compatible builds (official Linux builds don't work on Android)
# Files are named libcloudflared.so so Android can package them into the APK
#
# Usage: Run from tunnel-sdk directory or anywhere - paths are relative to this script

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JNILIBS_DIR="$SCRIPT_DIR/src/main/jniLibs"
TMP_DIR="$SCRIPT_DIR/.tmp_cloudflared"

# Termux mirror base URL
TERMUX_MIRROR="https://fast-mirror.isrc.ac.cn/termux/termux-packages-24/pool/main/c/cloudflared"

# Get latest version from Termux package listing
echo "Fetching latest cloudflared version from Termux..."
LATEST_VERSION=$(curl -sL "$TERMUX_MIRROR/" | grep -oE 'cloudflared_[0-9.]+_aarch64\.deb' | head -1 | sed -E 's/cloudflared_([0-9.]+)_aarch64\.deb/\1/')
if [ -z "$LATEST_VERSION" ]; then
    echo "Error: Failed to get latest version from Termux"
    exit 1
fi
echo "Latest version: $LATEST_VERSION"

# Architecture mapping: termux_arch:android_abi
ARCH_PAIRS=(
    "aarch64:arm64-v8a"
    "arm:armeabi-v7a"
    "i686:x86"
    "x86_64:x86_64"
)

# Create directories
mkdir -p "$TMP_DIR"
for pair in "${ARCH_PAIRS[@]}"; do
    abi_dir="${pair#*:}"
    mkdir -p "$JNILIBS_DIR/$abi_dir"
done

# Download and extract each architecture
for pair in "${ARCH_PAIRS[@]}"; do
    termux_arch="${pair%%:*}"
    abi_dir="${pair#*:}"
    deb_name="cloudflared_${LATEST_VERSION}_${termux_arch}.deb"
    deb_url="$TERMUX_MIRROR/$deb_name"
    target="$JNILIBS_DIR/$abi_dir/libcloudflared.so"
    
    echo "Downloading $deb_name for $abi_dir ..."
    curl -L -o "$TMP_DIR/$deb_name" "$deb_url"
    
    # Extract .deb (ar archive containing data.tar.xz)
    echo "  Extracting binary..."
    cd "$TMP_DIR"
    
    # bsdtar can extract .deb files directly (available on macOS, installable on Linux)
    # GNU ar also works on Linux
    if command -v bsdtar &> /dev/null; then
        bsdtar -xf "$deb_name"
    elif tar --version 2>&1 | grep -q bsdtar; then
        tar -xf "$deb_name"
    elif command -v ar &> /dev/null; then
        ar x "$deb_name"
    else
        echo "Error: Cannot extract .deb file. Install bsdtar or GNU ar."
        exit 1
    fi
    
    # Extract data.tar.xz and find the binary
    tar -xf data.tar.* 2>/dev/null || tar -xf data.tar 2>/dev/null
    
    # Termux binary location: ./data/data/com.termux/files/usr/bin/cloudflared
    binary_path=$(find . -name "cloudflared" -type f 2>/dev/null | head -1)
    if [ -z "$binary_path" ]; then
        echo "Error: cloudflared binary not found in $deb_name"
        exit 1
    fi
    
    # Copy to jniLibs
    cp "$binary_path" "$target"
    chmod 755 "$target"
    
    # Cleanup extracted files
    rm -rf data.tar* control.tar* debian-binary "$deb_name" data/ 2>/dev/null || true
    
    cd "$SCRIPT_DIR"
    echo "  Done: $(ls -lh "$target" | awk '{print $5}')"
done

# Cleanup temp directory
rm -rf "$TMP_DIR"

echo ""
echo "All binaries downloaded successfully (version: $LATEST_VERSION)"
echo "Source: Termux packages (Android-compatible)"
echo "Location: $JNILIBS_DIR"
