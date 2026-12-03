#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
SDK="${ANDROID_SDK_ROOT:-/opt/homebrew/share/android-commandlinetools}"
JDK="${GRLC_JDK:-/opt/homebrew/opt/openjdk@17}"
BT="$SDK/build-tools/34.0.0"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
# Optional: set GRLC_EXPECTED_CERT to a certificate SHA-256 to refuse any other signing key.
EXPECTED_CERT_SHA256="${GRLC_EXPECTED_CERT:-}"
KS_PASS="${GRLC_KS_PASS:-android}"
KEY_PASS="${GRLC_KEY_PASS:-$KS_PASS}"
KEY_ALIAS="${GRLC_KEY_ALIAS:-grlc-local}"
OUTPUT_APK="dist/grlc-tv.apk"
export JAVA_HOME="$JDK"
export PATH="$JDK/bin:$PATH"
rm -f "$OUTPUT_APK"
# GRLC_KEYSTORE picks another signing key, for example a release key: GRLC_KEYSTORE=.signing/release.keystore
KEYSTORE="${GRLC_KEYSTORE:-.signing/local.keystore}"
if [ ! -f "$KEYSTORE" ]; then
    echo "Signing keystore not found: $KEYSTORE. Build refused to protect upgrade compatibility." >&2
    exit 1
fi
mkdir -p build/classes build/dex dist
rm -rf build/resources.zip build/resources.apk build/unsigned.apk build/overlay build/overlay.zip build/generated
# The Home greeting: GRLC_GREETING, else the first line of .local/greeting.txt, else "你好".
GREETING="${GRLC_GREETING:-$(head -n 1 .local/greeting.txt 2>/dev/null || true)}"
GREETING="${GREETING:-你好}"
mkdir -p build/overlay/values
python3 - "$GREETING" > build/overlay/values/greeting.xml <<'PY'
import sys, html
text = html.escape(sys.argv[1], quote=False)
for raw, escaped in (("\\", "\\\\"), ("'", "\\'"), ('"', '\\"'), ("@", "\\@"), ("?", "\\?")):
    text = text.replace(raw, escaped)
print('<resources><string name="greeting">' + text + '</string></resources>')
PY
"$BT/aapt2" compile --dir res -o build/resources.zip
"$BT/aapt2" compile --dir build/overlay -o build/overlay.zip
"$BT/aapt2" link -o build/resources.apk -I "$ANDROID_JAR" --manifest AndroidManifest.xml --java build/generated --auto-add-overlay build/resources.zip -R build/overlay.zip
find src build/generated -name '*.java' > build/sources.txt
# A stale class left behind after a package rename would be bundled into the dex under its old name.
rm -rf build/classes build/dex
mkdir -p build/classes build/dex
javac -encoding UTF-8 --release 8 -classpath "$ANDROID_JAR" -d build/classes @build/sources.txt
find build/classes -name '*.class' > build/classes.txt
"$BT/d8" --lib "$ANDROID_JAR" --min-api 24 --output build/dex @build/classes.txt
cp build/resources.apk build/unsigned.apk
(cd build/dex && zip -q -u ../unsigned.apk classes.dex)
"$BT/zipalign" -f -p 4 build/unsigned.apk build/aligned.apk
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass "pass:$KS_PASS" --key-pass "pass:$KEY_PASS" --ks-key-alias "$KEY_ALIAS" --out "$OUTPUT_APK" build/aligned.apk
CERT_OUTPUT="$("$BT/apksigner" verify --print-certs "$OUTPUT_APK")"
ACTUAL_CERT_SHA256="$(printf '%s\n' "$CERT_OUTPUT" | awk -F': ' '/certificate SHA-256 digest/{print $2; exit}' | tr '[:lower:]' '[:upper:]')"
echo "Signing certificate SHA-256: $ACTUAL_CERT_SHA256"
if [ -n "$EXPECTED_CERT_SHA256" ] && [ "$ACTUAL_CERT_SHA256" != "$EXPECTED_CERT_SHA256" ]; then
    rm -f "$OUTPUT_APK"
    echo "Unexpected signing certificate: $ACTUAL_CERT_SHA256" >&2
    exit 1
fi
ls -lh "$OUTPUT_APK"
