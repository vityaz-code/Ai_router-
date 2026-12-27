#!/usr/bin/env bash
# Ставит Android SDK нужных версий в $ANDROID_HOME (по умолчанию ~/android-sdk). Linux x86_64.
# Место: около 700 МБ. Лицензии Google показываются для подтверждения.
set -euo pipefail

export ANDROID_HOME="${ANDROID_HOME:-$HOME/android-sdk}"
TOOLS=commandlinetools-linux-17093898_latest.zip
SHA256=c71a5ad028f8cd0ed744b0876beb0007f93d082a7ba3e215685bb2b6420da9d3
MANAGER="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"

if [ ! -x "$MANAGER" ]; then
  work=$(mktemp -d)
  trap 'rm -rf "$work"' EXIT
  curl -fL --retry 3 -o "$work/tools.zip" "https://dl.google.com/android/repository/$TOOLS"
  echo "$SHA256  $work/tools.zip" | sha256sum -c -
  unzip -q "$work/tools.zip" -d "$work"
  mkdir -p "$ANDROID_HOME/cmdline-tools"
  mv "$work/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
fi

"$MANAGER" --licenses
"$MANAGER" "platforms;android-37.2" "build-tools;37.0.0" "platform-tools"
echo "Готово. Для сборки: export ANDROID_HOME=$ANDROID_HOME"
