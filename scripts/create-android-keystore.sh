#!/usr/bin/env bash
# Create a local Android release keystore for Gemma Chat and prepare GitHub secrets.
# Files are written OUTSIDE the repository under ~/.config/gemma-mobile.
set -euo pipefail

umask 077

KEYSTORE_DIR="$HOME/.config/gemma-mobile"
KEYSTORE_PATH="${KEYSTORE_PATH:-$KEYSTORE_DIR/release.keystore}"
KEY_ALIAS="${KEY_ALIAS:-gemma-chat}"
CREDENTIALS_FILE="$KEYSTORE_DIR/credentials.env"
B64_FILE="$KEYSTORE_DIR/release.keystore.b64"

generate_password() {
    python3 -c 'import secrets, string; alphabet = string.ascii_letters + string.digits; print("".join(secrets.choice(alphabet) for _ in range(24)))'
}

# Resolve passwords: env overrides, otherwise generate random alphanumeric values.
KEYSTORE_PASSWORD="${ANDROID_KEYSTORE_PASSWORD:-${KEYSTORE_PASSWORD:-}}"
if [ -z "$KEYSTORE_PASSWORD" ]; then
    KEYSTORE_PASSWORD="$(generate_password)"
fi

KEY_PASSWORD="${ANDROID_KEY_PASSWORD:-${KEY_PASSWORD:-}}"
if [ -z "$KEY_PASSWORD" ]; then
    KEY_PASSWORD="$(generate_password)"
fi

mkdir -p "$KEYSTORE_DIR"
chmod 700 "$KEYSTORE_DIR"

if [ -e "$KEYSTORE_PATH" ] && [ "${FORCE:-0}" != "1" ]; then
    echo "Keystore already exists at: $KEYSTORE_PATH" >&2
    echo "Refusing to overwrite. Set FORCE=1 to regenerate it." >&2
    exit 1
fi

# Locate keytool.
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/keytool" ]; then
    KEYTOOL="$JAVA_HOME/bin/keytool"
elif command -v keytool >/dev/null 2>&1; then
    KEYTOOL="$(command -v keytool)"
else
    echo "keytool not found. Set JAVA_HOME or install a JDK." >&2
    exit 1
fi

if [ "${FORCE:-0}" = "1" ] && [ -e "$KEYSTORE_PATH" ]; then
    rm -f "$KEYSTORE_PATH"
fi

"$KEYTOOL" -genkeypair -v \
    -keystore "$KEYSTORE_PATH" \
    -alias "$KEY_ALIAS" \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -storepass "$KEYSTORE_PASSWORD" \
    -keypass "$KEY_PASSWORD" \
    -dname "CN=Gemma Chat, OU=Personal, O=Mikan256, L=Tokyo, ST=Tokyo, C=JP"

chmod 600 "$KEYSTORE_PATH"

{
    printf 'KEYSTORE_PATH=%q\n' "$KEYSTORE_PATH"
    printf 'KEY_ALIAS=%q\n' "$KEY_ALIAS"
    printf 'ANDROID_KEYSTORE_PASSWORD=%q\n' "$KEYSTORE_PASSWORD"
    printf 'ANDROID_KEY_PASSWORD=%q\n' "$KEY_PASSWORD"
} > "$CREDENTIALS_FILE"
chmod 600 "$CREDENTIALS_FILE"

base64 -w0 < "$KEYSTORE_PATH" > "$B64_FILE"
chmod 600 "$B64_FILE"

echo "Keystore created: $KEYSTORE_PATH"
echo "Credentials saved: $CREDENTIALS_FILE"
echo "Base64 keystore saved: $B64_FILE"
echo
echo "Run these commands to configure GitHub secrets for Mikan256/gemma-tuning:"
echo
echo "gh secret set ANDROID_KEYSTORE_BASE64 --repo Mikan256/gemma-tuning < \"$B64_FILE\""
echo "gh secret set ANDROID_KEYSTORE_PASSWORD --repo Mikan256/gemma-tuning --body \"$KEYSTORE_PASSWORD\""
echo "gh secret set ANDROID_KEY_ALIAS --repo Mikan256/gemma-tuning --body \"$KEY_ALIAS\""
echo "gh secret set ANDROID_KEY_PASSWORD --repo Mikan256/gemma-tuning --body \"$KEY_PASSWORD\""
