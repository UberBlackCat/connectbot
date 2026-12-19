#!/usr/bin/env bash
# Runs a command in the builder image with all caches under .tmp/.
#   tailscale/docker.sh --build-image
#   tailscale/docker.sh tailscale/build-aar.sh
#   tailscale/docker.sh ./gradlew :app:assembleOssDebug
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
image="${TSBRIDGE_BUILDER_IMAGE:-connectbot-tailscale-builder:local}"
ndk_version="30.0.16248370"

if [[ "${1:-}" == "--build-image" ]]; then
  docker build -f "$repo_root/tailscale/builder.Dockerfile" -t "$image" "$repo_root/tailscale"
  exit 0
fi

if [[ $# -eq 0 ]]; then
  printf 'Usage: %s --build-image | <command> [args...]\n' "$0" >&2
  exit 2
fi

docker image inspect "$image" >/dev/null 2>&1 || "$0" --build-image

mkdir -p "$repo_root/.tmp/android-sdk" "$repo_root/.tmp/gradle" "$repo_root/.tmp/home" \
  "$repo_root/.tmp/gomod" "$repo_root/.tmp/gocache"

tty_args=()
[[ -t 0 ]] && tty_args=(-it)

exec docker run --rm "${tty_args[@]}" \
  --user "$(id -u):$(id -g)" \
  --memory "${TSBRIDGE_BUILDER_MEMORY:-10g}" \
  --cpus "${TSBRIDGE_BUILDER_CPUS:-4}" \
  -e HOME=/workspace/.tmp/home \
  -e ANDROID_USER_HOME=/workspace/.tmp/home/.android \
  -e JAVA_TOOL_OPTIONS=-Duser.home=/workspace/.tmp/home \
  -e ANDROID_HOME=/workspace/.tmp/android-sdk \
  -e ANDROID_SDK_ROOT=/workspace/.tmp/android-sdk \
  -e ANDROID_NDK_HOME="/workspace/.tmp/android-sdk/ndk/$ndk_version" \
  -e NDK_VERSION="$ndk_version" \
  -e GRADLE_USER_HOME=/workspace/.tmp/gradle \
  -e GOMODCACHE=/workspace/.tmp/gomod \
  -e GOCACHE=/workspace/.tmp/gocache \
  -e GOFLAGS=-modcacherw \
  -v "$repo_root:/workspace" \
  -w /workspace \
  "$image" \
  "$@"
