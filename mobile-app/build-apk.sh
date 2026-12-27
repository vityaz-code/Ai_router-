#!/usr/bin/env bash
# Тесты, lint и оба APK. Результат: dist/*.apk и dist/SHA256SUMS.
# Нужны JDK 21 и ANDROID_HOME (см. setup-sdk.sh). Подпись release - переменные AIHUB_*, см. README.
set -euo pipefail
cd "$(dirname "$0")"

: "${ANDROID_HOME:?укажи путь к Android SDK, поставить его можно через ./setup-sdk.sh}"
APKSIGNER="$ANDROID_HOME/build-tools/37.0.0/apksigner"

./gradlew :core:test :app:testDebugUnitTest :app:lintRelease :app:assembleDebug :app:assembleRelease "$@"

rm -rf dist && mkdir dist
cp app/build/outputs/apk/debug/app-debug.apk dist/ai-hub-debug.apk
if [ -f app/build/outputs/apk/release/app-release.apk ]; then
  cp app/build/outputs/apk/release/app-release.apk dist/ai-hub-release.apk
  "$APKSIGNER" verify --print-certs dist/ai-hub-release.apk | grep "SHA-256"
else
  cp app/build/outputs/apk/release/app-release-unsigned.apk dist/ai-hub-release-unsigned.apk
  echo "AIHUB_KEYSTORE не задан: release собран без подписи, на телефон он не поставится"
fi
"$APKSIGNER" verify dist/ai-hub-debug.apk
(cd dist && sha256sum ./*.apk | tee SHA256SUMS)
