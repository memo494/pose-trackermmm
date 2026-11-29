#!/usr/bin/env bash
# scripts/check-release-signing.sh — release-signing gate (ARCHITECTURE §10, T1).
#
# Fails unless ALL of these hold:
#   1. Static: the release build type never references the debug signing config.
#   2. Fail-loud: assembling release WITHOUT signing secrets fails with a clear
#      error (never silently falls back to debug signing).
#   3. Positive: assembling release + bundle WITH a throwaway keystore signs the
#      APK with that key (not the debug key) and produces an AAB.
#
# Only throwaway keys in build/tmp/ are used — never the real upload key.
# Run it directly, from scripts/verify.sh, or from CI (.github/workflows/android.yml).
#
#   bash scripts/check-release-signing.sh
#
set -uo pipefail
cd "$(dirname "$0")/.."
export ANDROID_HOME="${ANDROID_HOME:-$HOME/android-sdk}"
latest_build_tools="$(ls -d "$ANDROID_HOME"/build-tools/*/ 2>/dev/null | sort -V | tail -1 || true)"
[ -n "$latest_build_tools" ] && export PATH="$latest_build_tools:${PATH:-}"
if [ -n "${JAVA_HOME:-}" ]; then export PATH="$JAVA_HOME/bin:$PATH"; fi

GRADLE_FILE="app/build.gradle.kts"
DEBUG_KEYSTORE="signing/debug.keystore"
WORKDIR="build/tmp/release-signing-check"
mkdir -p "$WORKDIR"
FAIL=0

say() { echo "==> $*"; }
fail() { echo "FAIL: $*"; FAIL=1; }

# --- 1. Static: release must never reference the debug signing config ----------------------
say "1/3 static: release build type must not use debug signing"
debug_assignments="$(grep -c 'signingConfig = signingConfigs.getByName("debug")' "$GRADLE_FILE" || true)"
if [ "$debug_assignments" != "1" ]; then
  fail "expected exactly 1 debug signingConfig assignment (the debug build type), found $debug_assignments in $GRADLE_FILE"
else
  echo "    ok: debug signing is assigned only to the debug build type"
fi
if grep -q 'signingConfig = signingConfigs.getByName("release")' "$GRADLE_FILE"; then
  echo "    ok: release build type references a release signing config"
else
  fail "release build type does not reference a release signing config in $GRADLE_FILE"
fi

# --- helpers --------------------------------------------------------------------------------
cert_sha256_of_keystore() { # $1=keystore $2=storepass $3=alias
  keytool -list -v -keystore "$1" -storepass "$2" -alias "$3" 2>/dev/null \
    | grep -i 'SHA256:' | head -1 | sed 's/.*SHA256: *//; s/://g' | tr '[:upper:]' '[:lower:]'
}
cert_sha256_of_apk() { # $1=apk
  apksigner verify --print-certs --verbose "$1" 2>/dev/null \
    | grep -i 'certificate SHA-256 digest' | head -1 | awk '{print $NF}' | tr '[:upper:]' '[:lower:]'
}

# --- 2. Fail-loud: release without secrets must fail ----------------------------------------
say "2/3 fail-loud: assembleRelease without signing secrets must fail"
: > "$WORKDIR/gradle.log"
if env -u RELEASE_KEYSTORE_FILE -u RELEASE_KEYSTORE_PASSWORD -u RELEASE_KEY_ALIAS -u RELEASE_KEY_PASSWORD \
    ./gradlew --no-daemon --console=plain :app:assembleRelease >>"$WORKDIR/gradle.log" 2>&1; then
  fail "assembleRelease SUCCEEDED without signing secrets — it must fail loudly instead of falling back to debug signing"
else
  if grep -q 'Release signing is not configured' "$WORKDIR/gradle.log"; then
    echo "    ok: assembleRelease failed with the expected 'Release signing is not configured' error"
  else
    fail "assembleRelease failed, but not with the expected error (see $WORKDIR/gradle.log)"
  fi
fi

# --- 3. Positive: throwaway key signs the APK (not the debug key) + AAB exists ---------------
say "3/3 positive: assembleRelease + bundleRelease with a throwaway keystore"
THROWAWAY_KEYSTORE="$WORKDIR/throwaway.keystore"
rm -f "$THROWAWAY_KEYSTORE"
keytool -genkeypair -keystore "$THROWAWAY_KEYSTORE" -storepass throwaway -alias throwaway \
  -keypass throwaway -keyalg RSA -keysize 2048 -validity 1 \
  -dname "CN=Release Signing Check, OU=CI, O=pose-trackermmm, C=JO" -noprompt >/dev/null 2>&1 \
  || { fail "could not generate the throwaway keystore"; }
: > "$WORKDIR/gradle.log"
if ! RELEASE_KEYSTORE_FILE="$THROWAWAY_KEYSTORE" RELEASE_KEYSTORE_PASSWORD=throwaway \
     RELEASE_KEY_ALIAS=throwaway RELEASE_KEY_PASSWORD=throwaway \
     ./gradlew --no-daemon --console=plain :app:assembleRelease :app:bundleRelease >>"$WORKDIR/gradle.log" 2>&1; then
  fail "assembleRelease+bundleRelease with a throwaway keystore failed (see $WORKDIR/gradle.log)"
else
  apk="$(ls -1 app/build/outputs/apk/release/*.apk 2>/dev/null | head -1 || true)"
  aab="$(ls -1 app/build/outputs/bundle/release/*.aab 2>/dev/null | head -1 || true)"
  [ -n "$apk" ] || fail "no release APK produced"
  [ -n "$aab" ] || fail "no release AAB produced"
  if [ -n "$apk" ]; then
    echo "    APK: $apk"
    release_cert="$(cert_sha256_of_apk "$apk")"
    debug_cert="$(cert_sha256_of_keystore "$DEBUG_KEYSTORE" android androiddebugkey)"
    if [ -z "$release_cert" ]; then
      fail "could not read the release APK signing certificate (apksigner)"
    elif [ -n "$debug_cert" ] && [ "$release_cert" = "$debug_cert" ]; then
      fail "release APK is signed with the DEBUG key"
    else
      echo "    ok: release APK is signed, and not with the debug key"
    fi
    if apksigner verify "$apk" >/dev/null 2>&1; then
      echo "    ok: apksigner verify passes"
    else
      fail "apksigner verify failed for $apk"
    fi
  fi
  [ -n "$aab" ] && echo "    AAB: $aab"
fi

if [ "$FAIL" -ne 0 ]; then
  echo "FAIL — release signing gate (full log: $WORKDIR/gradle.log)"
  exit 1
fi
echo "PASS: release signing gate"
exit 0
