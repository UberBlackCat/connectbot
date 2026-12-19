#!/usr/bin/env bash
# Installs the SDK parts that gomobile needs before Gradle runs. Idempotent.
set -euo pipefail

: "${ANDROID_HOME:?}" "${NDK_VERSION:?}"

if [[ ! -d "$ANDROID_HOME/licenses" ]]; then
  # yes ends with SIGPIPE once sdkmanager stops reading.
  (set +o pipefail; yes | sdkmanager --sdk_root="$ANDROID_HOME" --licenses >/dev/null)
fi

if [[ ! -d "$ANDROID_HOME/ndk/$NDK_VERSION" || ! -d "$ANDROID_HOME/platform-tools" ]]; then
  sdkmanager --sdk_root="$ANDROID_HOME" "platform-tools" "ndk;$NDK_VERSION"
fi
