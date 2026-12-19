#!/usr/bin/env bash
# Builds app/libs/tsbridge.aar from tailscale/go with gomobile.
# Run inside the builder: tailscale/docker.sh tailscale/build-aar.sh
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
"$repo_root/tailscale/sdk-bootstrap.sh"

cd "$repo_root/tailscale/go"
go test ./...

mkdir -p "$repo_root/app/libs"
# ts_omit_logtail: no log upload to log.tailscale.com.
# arm64 covers current phones, x86_64 the emulator.
gomobile bind \
  -target=android/arm64,android/amd64 \
  -androidapi 24 \
  -javapkg org.connectbot \
  -tags ts_omit_logtail \
  -trimpath \
  -ldflags "-s -w" \
  -o "$repo_root/app/libs/tsbridge.aar" \
  .
ls -l "$repo_root/app/libs/tsbridge.aar"
