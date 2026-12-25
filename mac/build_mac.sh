#!/bin/zsh
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
APP_DIR="$SCRIPT_DIR/../Builds/LANBeam.app"
rm -rf "$APP_DIR"
mkdir -p "$APP_DIR/Contents/MacOS" "$APP_DIR/Contents/Resources"
cp "$SCRIPT_DIR/Info.plist" "$APP_DIR/Contents/Info.plist"
swiftc -O -module-cache-path /tmp/swift-module-cache -framework AppKit -framework Foundation "$SCRIPT_DIR/LANBeamMac.swift" -o "$APP_DIR/Contents/MacOS/LANBeam"
codesign --force --sign - "$APP_DIR"
echo "Built $APP_DIR"
