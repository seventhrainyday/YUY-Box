#!/usr/bin/env bash
# Build and verify signed release APKs (per-ABI). The signing keystore is never read from the repo.
# Provide: YUYBOX_KEYSTORE (path), YUYBOX_KEYSTORE_PASSWORD, YUYBOX_KEY_ALIAS, YUYBOX_KEY_PASSWORD
# or point YUYBOX_KEYSTORE_PROPERTIES to a private properties file with storePass/keyPass/keyAlias
# and YUYBOX_KEYSTORE to the .jks path.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
if [ -n "${YUYBOX_KEYSTORE_PROPERTIES:-}" ]; then
  export YUYBOX_KEYSTORE="${YUYBOX_KEYSTORE:?set YUYBOX_KEYSTORE to the .jks path}"
  export YUYBOX_KEYSTORE_PASSWORD="$(grep '^storePass=' "$YUYBOX_KEYSTORE_PROPERTIES" | cut -d= -f2-)"
  export YUYBOX_KEY_PASSWORD="$(grep '^keyPass=' "$YUYBOX_KEYSTORE_PROPERTIES" | cut -d= -f2-)"
  export YUYBOX_KEY_ALIAS="$(grep '^keyAlias=' "$YUYBOX_KEYSTORE_PROPERTIES" | cut -d= -f2-)"
fi
: "${YUYBOX_KEYSTORE:?signing keystore not configured}"
: "${YUYBOX_KEYSTORE_PASSWORD:?missing keystore password}"
: "${YUYBOX_KEY_ALIAS:?missing key alias}"
: "${YUYBOX_KEY_PASSWORD:?missing key password}"
if [ -z "${JAVA_HOME:-}" ]; then
  for candidate in "$HOME/.jdks"/*21* /usr/lib/jvm/*21*; do
    if [ -x "$candidate/bin/java" ]; then JAVA_HOME="$candidate"; break; fi
  done
fi
export JAVA_HOME="${JAVA_HOME:?set JAVA_HOME to JDK 21}"
if [ -z "${ANDROID_HOME:-}" ]; then
  for candidate in "$HOME/Android/Sdk" /usr/local/lib/android/sdk /opt/android-sdk; do
    if [ -d "$candidate" ]; then ANDROID_HOME="$candidate"; break; fi
  done
fi
export ANDROID_HOME="${ANDROID_HOME:?set ANDROID_HOME}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export PATH="$JAVA_HOME/bin:$PATH"
# Keep the source base version independent of tags. A tag selects the stable display only.
TAG="$(git describe --tags --exact-match 2>/dev/null || true)"
if [[ "$TAG" == v* ]]; then
  export YUYBOX_BUILD_CHANNEL=stable
fi
export YUYBOX_BUILD_NUMBER="${YUYBOX_BUILD_NUMBER:-${GITHUB_RUN_NUMBER:-}}"
: "${YUYBOX_BUILD_NUMBER:?set the next shared CI build number; never reuse a distributed number}"
echo "Build number: $YUYBOX_BUILD_NUMBER; channel: ${YUYBOX_BUILD_CHANNEL:-test}"
./gradlew --no-daemon clean :app:assembleRelease
APKSIGNER="$ANDROID_HOME/build-tools/37.0.0/apksigner"
OUT="$ROOT/app/build/outputs/apk/release"
for apk in "$OUT"/*.apk; do
  echo "=== verify $apk"
  "$APKSIGNER" verify --verbose --print-certs "$apk" | grep -E 'Verifies|Verified using|Signer #1 certificate SHA-256'
  echo "--- ABIs: $(unzip -l "$apk" | grep -o 'lib/[^/]*/lib[a-z]*\.so' | sort -u | tr '\n' ' ')"
done
echo "OK: signed APKs in $OUT. Next: cover-install each APK on a device holding the previous version and confirm data is preserved."
