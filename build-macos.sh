#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT_DIR"
if [ -n "${ANDROID_HOME:-}" ]; then
    SDK_PATH="$ANDROID_HOME"
elif [ -n "${ANDROID_SDK_ROOT:-}" ]; then
    SDK_PATH="$ANDROID_SDK_ROOT"
elif [ -f "$ROOT_DIR/build/local-tools/android-sdk/platforms/android-36/android.jar" ]; then
    SDK_PATH="$ROOT_DIR/build/local-tools/android-sdk"
else
    SDK_PATH="$HOME/Library/Android/sdk"
fi
JAVA_HOME_ARG="${JAVA_HOME:-}"
BUILD_TOOLS_VERSION="${BUILD_TOOLS_VERSION:-36.1.0}"
SIGNING_KEYSTORE="${CARBRIDGE_SIGNING_KEYSTORE:-}"
SIGNING_PASSWORD="${CARBRIDGE_SIGNING_PASSWORD:-android}"
SIGNING_ALIAS="${CARBRIDGE_SIGNING_ALIAS:-probe}"
EXPECTED_SIGNER_SHA256="${CARBRIDGE_EXPECTED_SIGNER_SHA256:-}"
TEST_ONLY=0
ALLOW_NEW_SIGNING_KEY=0

usage() {
    cat <<'EOF'
Usage: ./build-macos.sh [options]

Options:
  --test-only                 Run domain tests only; do not build an APK
  --sdk PATH                  Android SDK path (default: $ANDROID_HOME / ~/Library/Android/sdk)
  --java-home PATH            JDK 11+ home
  --build-tools VERSION       Android build-tools version (default: 36.1.0)
  --signing-keystore PATH     Existing PKCS12/JKS signing keystore
  --signing-password PASSWORD Keystore/key password (default: CARBRIDGE_SIGNING_PASSWORD or android)
  --key-alias ALIAS           Key alias (default: probe)
  --expected-signer-sha256 HEX Expected release certificate SHA-256
  --allow-new-signing-key     Generate a new local key when missing and skip expected-signer check
  -h, --help                  Show this help
EOF
}

while [ "$#" -gt 0 ]; do
    case "$1" in
        --test-only) TEST_ONLY=1; shift ;;
        --sdk) SDK_PATH="$2"; shift 2 ;;
        --java-home) JAVA_HOME_ARG="$2"; shift 2 ;;
        --build-tools) BUILD_TOOLS_VERSION="$2"; shift 2 ;;
        --signing-keystore) SIGNING_KEYSTORE="$2"; shift 2 ;;
        --signing-password) SIGNING_PASSWORD="$2"; shift 2 ;;
        --key-alias) SIGNING_ALIAS="$2"; shift 2 ;;
        --expected-signer-sha256) EXPECTED_SIGNER_SHA256="$2"; shift 2 ;;
        --allow-new-signing-key) ALLOW_NEW_SIGNING_KEY=1; shift ;;
        -h|--help) usage; exit 0 ;;
        *) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
    esac
done

find_java_home() {
    local candidate
    for candidate in \
        "$JAVA_HOME_ARG" \
        "$ROOT_DIR/build/local-tools/jdk17/Contents/Home" \
        "$(/usr/libexec/java_home -v 21 2>/dev/null || true)" \
        "$(/usr/libexec/java_home -v 17 2>/dev/null || true)" \
        "$(/usr/libexec/java_home -v 11 2>/dev/null || true)" \
        "/usr/local/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home" \
        "/usr/local/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home" \
        "/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home" \
        "/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home"; do
        if [ -n "$candidate" ] && [ -x "$candidate/bin/javac" ]; then
            if ! "$candidate/bin/javac" -version 2>&1 | grep -Eq 'javac (1\.8|9\.)'; then
                echo "$candidate"
                return 0
            fi
        fi
    done
    return 1
}

JAVA_HOME_FOUND="$(find_java_home || true)"
if [ -z "$JAVA_HOME_FOUND" ]; then
    echo "ERROR: JDK 11+ not found. Install one, e.g.:" >&2
    echo "  brew install openjdk@17" >&2
    echo "  export JAVA_HOME=\"\$(brew --prefix openjdk@17)/libexec/openjdk.jdk/Contents/Home\"" >&2
    exit 1
fi
JAVA="$JAVA_HOME_FOUND/bin/java"
JAVAC="$JAVA_HOME_FOUND/bin/javac"
JAR="$JAVA_HOME_FOUND/bin/jar"
KEYTOOL="$JAVA_HOME_FOUND/bin/keytool"

mkdir -p "$ROOT_DIR/build"
TMP_DIR="$(mktemp -d "$ROOT_DIR/build/run-macos-XXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT
mkdir -p "$TMP_DIR/classes" "$TMP_DIR/dex" "$TMP_DIR/tests" "$ROOT_DIR/out"

if [ "$TEST_ONLY" -eq 0 ]; then
    if [ ! -f "$SDK_PATH/platforms/android-36/android.jar" ]; then
        echo "ERROR: Missing Android SDK platform 36: $SDK_PATH/platforms/android-36/android.jar" >&2
        echo "Run: sdkmanager --sdk_root=\"$SDK_PATH\" \"platforms;android-36\" \"build-tools;$BUILD_TOOLS_VERSION\"" >&2
        exit 1
    fi
    BUILD_TOOLS="$SDK_PATH/build-tools/$BUILD_TOOLS_VERSION"
    if [ ! -x "$BUILD_TOOLS/aapt2" ] || [ ! -x "$BUILD_TOOLS/zipalign" ] \
            || [ ! -f "$BUILD_TOOLS/lib/d8.jar" ] || [ ! -f "$BUILD_TOOLS/lib/apksigner.jar" ]; then
        echo "ERROR: Missing Android build-tools $BUILD_TOOLS_VERSION under $BUILD_TOOLS" >&2
        echo "Run: sdkmanager --sdk_root=\"$SDK_PATH\" \"build-tools;$BUILD_TOOLS_VERSION\"" >&2
        exit 1
    fi
fi

VERSION_NAME="$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$ROOT_DIR/AndroidManifest.xml" | head -n 1)"
VERSION_CODE="$(sed -n 's/.*android:versionCode="\([^"]*\)".*/\1/p' "$ROOT_DIR/AndroidManifest.xml" | head -n 1)"
if ! printf '%s' "$VERSION_NAME" | grep -Eq '^[0-9]+\.[0-9]+\.[0-9]+$'; then
    echo "ERROR: Unexpected versionName: $VERSION_NAME" >&2
    exit 1
fi
if ! printf '%s' "$VERSION_CODE" | grep -Eq '^[1-9][0-9]*$'; then
    echo "ERROR: Unexpected versionCode: $VERSION_CODE" >&2
    exit 1
fi

cat > "$TMP_DIR/Version.java" <<EOF
package dev.carbridge.probe;
public final class Version {
    public static final String NAME = "$VERSION_NAME";
    private Version() {}
}
EOF

DOMAIN_SOURCES=()
while IFS= read -r file; do DOMAIN_SOURCES+=("$file"); done < <(
    find "$ROOT_DIR/src/dev/carbridge/probe/domain" -type f -name '*.java' | sort
)
TEST_SOURCES=()
while IFS= read -r file; do TEST_SOURCES+=("$file"); done < <(
    find "$ROOT_DIR/tests" -type f -name '*.java' | sort
)

echo ">> Running domain tests"
"$JAVAC" -encoding UTF-8 --release 11 -d "$TMP_DIR/tests" \
    "${DOMAIN_SOURCES[@]}" "${TEST_SOURCES[@]}"
"$JAVA" -cp "$TMP_DIR/tests" ProbeTests

if [ "$TEST_ONLY" -eq 1 ]; then
    echo "Domain tests complete; APK was not built."
    exit 0
fi

echo ">> Compiling Android sources"
APP_SOURCES=()
while IFS= read -r file; do APP_SOURCES+=("$file"); done < <(
    find "$ROOT_DIR/src" -type f -name '*.java' | sort
)
APP_SOURCES+=("$TMP_DIR/Version.java")
"$JAVAC" -encoding UTF-8 --release 11 \
    -classpath "$SDK_PATH/platforms/android-36/android.jar" \
    -d "$TMP_DIR/classes" "${APP_SOURCES[@]}"

"$JAR" cfM "$TMP_DIR/classes.jar" -C "$TMP_DIR/classes" .
"$JAVA" -cp "$BUILD_TOOLS/lib/d8.jar" com.android.tools.r8.D8 \
    --lib "$SDK_PATH/platforms/android-36/android.jar" \
    --min-api 31 --output "$TMP_DIR/dex" "$TMP_DIR/classes.jar"

echo ">> Linking resources and APK"
"$BUILD_TOOLS/aapt2" compile --dir "$ROOT_DIR/res" -o "$TMP_DIR/res.zip"
"$BUILD_TOOLS/aapt2" link \
    -o "$TMP_DIR/unsigned.apk" \
    -I "$SDK_PATH/platforms/android-36/android.jar" \
    --manifest "$ROOT_DIR/AndroidManifest.xml" \
    "$TMP_DIR/res.zip"

(
    cd "$TMP_DIR/dex"
    zip -q "$TMP_DIR/unsigned.apk" classes.dex
)
"$BUILD_TOOLS/zipalign" -f 4 "$TMP_DIR/unsigned.apk" "$TMP_DIR/aligned.apk"

if [ -z "$SIGNING_KEYSTORE" ]; then
    SIGNING_KEYSTORE="$ROOT_DIR/.local-signing/probe-debug.p12"
fi
if [ ! -f "$SIGNING_KEYSTORE" ]; then
    if [ "$ALLOW_NEW_SIGNING_KEY" -ne 1 ]; then
        echo "ERROR: Signing keystore not found: $SIGNING_KEYSTORE" >&2
        echo "To update an existing installation, copy the original .local-signing/probe-debug.p12" >&2
        echo "or pass --signing-keystore. For a throwaway local test build, add" >&2
        echo "--allow-new-signing-key (existing app must be uninstalled first)." >&2
        exit 1
    fi
    mkdir -p "$(dirname "$SIGNING_KEYSTORE")"
    "$KEYTOOL" -genkeypair -keystore "$SIGNING_KEYSTORE" -storetype PKCS12 \
        -storepass "$SIGNING_PASSWORD" -keypass "$SIGNING_PASSWORD" \
        -alias "$SIGNING_ALIAS" -keyalg RSA -keysize 2048 -validity 3650 \
        -dname "CN=CarBridge Local Research,OU=Research,O=Local"
fi

OUT_APK="$ROOT_DIR/out/carbridge-$VERSION_NAME.apk"
"$JAVA" -jar "$BUILD_TOOLS/lib/apksigner.jar" sign \
    --ks "$SIGNING_KEYSTORE" --ks-key-alias "$SIGNING_ALIAS" \
    --ks-pass "pass:$SIGNING_PASSWORD" --key-pass "pass:$SIGNING_PASSWORD" \
    --out "$OUT_APK" "$TMP_DIR/aligned.apk"

VERIFY_OUTPUT="$("$JAVA" -jar "$BUILD_TOOLS/lib/apksigner.jar" verify --verbose --print-certs "$OUT_APK")"
printf '%s\n' "$VERIFY_OUTPUT"
CERT_DIGEST="$(printf '%s\n' "$VERIFY_OUTPUT" | sed -n 's/^Signer #1 certificate SHA-256 digest: \([a-fA-F0-9]\{64\}\)$/\1/p' | head -n 1 | tr '[:upper:]' '[:lower:]')"
if [ -z "$CERT_DIGEST" ]; then
    echo "ERROR: Signing certificate digest missing" >&2
    exit 1
fi

if [ "$ALLOW_NEW_SIGNING_KEY" -eq 0 ]; then
    if [ -z "$EXPECTED_SIGNER_SHA256" ] && [ -f "$ROOT_DIR/signing-certificate.sha256" ]; then
        EXPECTED_SIGNER_SHA256="$(tr -d '[:space:]' < "$ROOT_DIR/signing-certificate.sha256" | tr '[:upper:]' '[:lower:]')"
    fi
    if [ -n "$EXPECTED_SIGNER_SHA256" ]; then
        EXPECTED_SIGNER_SHA256="$(printf '%s' "$EXPECTED_SIGNER_SHA256" | tr '[:upper:]' '[:lower:]')"
        if [ "$CERT_DIGEST" != "$EXPECTED_SIGNER_SHA256" ]; then
            echo "ERROR: APK signing certificate differs from the expected update identity" >&2
            echo "Expected: $EXPECTED_SIGNER_SHA256" >&2
            echo "Actual:   $CERT_DIGEST" >&2
            exit 1
        fi
    fi
fi

if command -v shasum >/dev/null 2>&1; then
    SHA256="$(shasum -a 256 "$OUT_APK" | awk '{print $1}')"
else
    SHA256="$(sha256sum "$OUT_APK" | awk '{print $1}')"
fi
BYTES="$(stat -f '%z' "$OUT_APK" 2>/dev/null || stat -c '%s' "$OUT_APK")"
BUILT_UTC="$(date -u '+%Y-%m-%dT%H:%M:%SZ')"
cat > "$ROOT_DIR/out/build-info.json" <<EOF
{
  "version": "$VERSION_NAME",
  "version_code": $VERSION_CODE,
  "package": "dev.carbridge.probe",
  "sha256": "$SHA256",
  "bytes": $BYTES,
  "build_tools": "$BUILD_TOOLS_VERSION",
  "target_sdk": 36,
  "test_command": "ProbeTests",
  "built_utc": "$BUILT_UTC"
}
EOF
printf '%s  carbridge-%s.apk\n' "$SHA256" "$VERSION_NAME" > "$ROOT_DIR/out/SHA256SUMS.txt"

echo "Built and signature-verified: $OUT_APK"
