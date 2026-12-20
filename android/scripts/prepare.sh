#!/usr/bin/env bash
# Generate the Android Gradle project (src-tauri/gen/android) and wire in
# Ultron's native pieces. Idempotent: safe to run before every build.
#
# Needs: ANDROID_HOME, NDK_HOME, JDK 17, and `npm ci` already run in frontend/
# (the Tauri CLI is reused from frontend/node_modules).
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"   # android/
ROOT="$(cd "$HERE/.." && pwd)"
TAURI="$ROOT/frontend/node_modules/.bin/tauri"
GEN="$HERE/src-tauri/gen/android"
PKG_DIR="$GEN/app/src/main/java/com/ultron/mobile"
MANIFEST="$GEN/app/src/main/AndroidManifest.xml"

[ -x "$TAURI" ] || { echo "Tauri CLI missing: run 'npm ci' in frontend/ first" >&2; exit 1; }
cd "$HERE"

if [ ! -d "$GEN" ]; then
  echo "==> tauri android init"
  "$TAURI" android init --ci
fi

echo "==> compileSdk: pin the exact SDK platform package"
# From API 37 on, Google publishes platforms with a minor version
# (platforms;android-37.0, 37.1, ...); there is no platforms;android-37. The
# Tauri 2.12 template says `compileSdk = 37`, which older AGP releases look up
# as "android-37". The explicit form below always means platforms;android-37.0.
# ANDROID_PLATFORM is shared with the CI workflow, which installs that package.
PLATFORM="${ANDROID_PLATFORM:-37.0}"
SDK_MAJOR="${PLATFORM%%.*}"
SDK_MINOR="${PLATFORM#*.}"
[ "$SDK_MINOR" != "$PLATFORM" ] || SDK_MINOR=0
APP_GRADLE="$GEN/app/build.gradle.kts"
if ! grep -q "compileSdk { version = release($SDK_MAJOR) { minorApiLevel = $SDK_MINOR } }" "$APP_GRADLE"; then
  tmpl="$(sed -n 's/^ *compileSdk = \([0-9][0-9]*\)$/\1/p' "$APP_GRADLE" | head -n1)"
  # Never move off the API level Tauri's template was built for without a review.
  [ "$tmpl" = "$SDK_MAJOR" ] || {
    echo "Tauri template has compileSdk='${tmpl:-?}', ANDROID_PLATFORM=$PLATFORM: review and update both" >&2
    exit 1
  }
  sed -i "s/^\( *\)compileSdk = $SDK_MAJOR\$/\1compileSdk { version = release($SDK_MAJOR) { minorApiLevel = $SDK_MINOR } }/" "$APP_GRADLE"
fi
grep -q "compileSdk { version = release($SDK_MAJOR) { minorApiLevel = $SDK_MINOR } }" "$APP_GRADLE" ||
  { echo "compileSdk patch failed" >&2; exit 1; }
grep -q "targetSdk = $SDK_MAJOR\$" "$APP_GRADLE" ||
  { echo "unexpected targetSdk in $APP_GRADLE (want $SDK_MAJOR)" >&2; exit 1; }

echo "==> app icons"
"$TAURI" icon "$ROOT/frontend/src-tauri/icons/icon.png" >/dev/null

echo "==> native voice plugin"
mkdir -p "$PKG_DIR"
cp "$HERE/native/kotlin/VoicePlugin.kt" "$PKG_DIR/VoicePlugin.kt"

echo "==> manifest: microphone permission + speech/TTS service visibility"
if ! grep -q 'android.permission.RECORD_AUDIO' "$MANIFEST"; then
  # Android 11+ package visibility: without <queries> the app cannot see the
  # system recognizer or TTS engine, and both silently report "unavailable".
  sed -i '0,/<application/s##<uses-permission android:name="android.permission.RECORD_AUDIO" />\n    <queries>\n        <intent><action android:name="android.speech.RecognitionService" /></intent>\n        <intent><action android:name="android.intent.action.TTS_SERVICE" /></intent>\n    </queries>\n    <application#' "$MANIFEST"
fi
grep -q 'android.permission.RECORD_AUDIO' "$MANIFEST" || { echo "manifest patch failed" >&2; exit 1; }

echo "==> manifest: no backup / device transfer of app data"
# WebView localStorage holds the cloud API key and chat history. allowBackup
# stops cloud backup; dataExtractionRules also stops Android 12+ device-to-device
# transfer, which ignores allowBackup="false".
mkdir -p "$GEN/app/src/main/res/xml"
cat > "$GEN/app/src/main/res/xml/data_extraction_rules.xml" <<'XML'
<?xml version="1.0" encoding="utf-8"?>
<data-extraction-rules>
    <cloud-backup>
        <exclude domain="root" path="." />
        <exclude domain="file" path="." />
        <exclude domain="database" path="." />
        <exclude domain="sharedpref" path="." />
        <exclude domain="external" path="." />
    </cloud-backup>
    <device-transfer>
        <exclude domain="root" path="." />
        <exclude domain="file" path="." />
        <exclude domain="database" path="." />
        <exclude domain="sharedpref" path="." />
        <exclude domain="external" path="." />
    </device-transfer>
</data-extraction-rules>
XML
if grep -q 'android:allowBackup=' "$MANIFEST"; then
  sed -i 's#android:allowBackup="[^"]*"#android:allowBackup="false"#' "$MANIFEST"
else
  sed -i '0,/<application/s##<application android:allowBackup="false"#' "$MANIFEST"
fi
if ! grep -q 'android:dataExtractionRules=' "$MANIFEST"; then
  sed -i '0,/<application/s##<application android:dataExtractionRules="@xml/data_extraction_rules"#' "$MANIFEST"
fi
grep -q 'android:allowBackup="false"' "$MANIFEST" && grep -q 'android:dataExtractionRules="@xml/data_extraction_rules"' "$MANIFEST" ||
  { echo "backup patch failed" >&2; exit 1; }

echo "==> ready: $GEN"
