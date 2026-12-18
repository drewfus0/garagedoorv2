#!/usr/bin/env bash
set -euo pipefail

# Creates the Android release keystore ONCE, in ~/.garagedoor/ next to the OTA signing key:
#   ~/.garagedoor/rainbowgarage-release.jks
#   ~/.garagedoor/android-signing.properties   (passwords, storeFile is relative)
# Gradle picks these up automatically (see android/app/build.gradle.kts).
#
# Then copy the whole ~/.garagedoor/ folder to every release machine (see README) and register the
# printed SHA-1/SHA-256 in Firebase so Google Sign-In works in release builds.
#
# Never run this a second time for the same app: a new key cannot update installs signed by the old one.
#
# Usage: ./scripts/create-android-keystore.sh

DIR="${HOME}/.garagedoor"
JKS="${DIR}/rainbowgarage-release.jks"
PROPS="${DIR}/android-signing.properties"
ALIAS="rainbowgarage"

fail() { echo "ERROR: $*" >&2; exit 1; }
command -v keytool >/dev/null || fail "keytool not found; it ships with the JDK (put \$JAVA_HOME/bin on PATH)."
[[ -e "$JKS" || -e "$PROPS" ]] && fail "$JKS or $PROPS already exists. Not overwriting a release key."

mkdir -p "$DIR"
chmod 700 "$DIR" 2>/dev/null || true

read -rsp "Keystore password (min 6 chars): " PASS; echo
read -rsp "Repeat password: " PASS2; echo
[[ "$PASS" == "$PASS2" ]] || fail "Passwords do not match."
[[ ${#PASS} -ge 6 ]] || fail "Password too short."
[[ "$PASS" != *\\* ]] || fail "Avoid backslashes: they break the .properties file."

# Passed via the environment so it never appears on a command line. PKCS12 uses one password for
# the store and the key.
export PASS_ENV="$PASS"
keytool -genkeypair -v \
  -keystore "$JKS" -storetype PKCS12 \
  -alias "$ALIAS" -keyalg RSA -keysize 4096 -validity 36500 \
  -dname "CN=RainbowGarage" \
  -storepass:env PASS_ENV -keypass:env PASS_ENV
[[ -f "$JKS" ]] || fail "keytool did not create the keystore."

umask 077
cat > "$PROPS" <<EOF
# Android release signing. Relative storeFile is resolved against this folder.
storeFile=rainbowgarage-release.jks
storePassword=${PASS}
keyAlias=${ALIAS}
keyPassword=${PASS}
EOF
chmod 600 "$JKS" "$PROPS" 2>/dev/null || true

echo
echo "Created $JKS and $PROPS"
echo
echo "Fingerprints to register in Firebase (Project settings > Your apps > Android > Add fingerprint):"
keytool -list -v -keystore "$JKS" -alias "$ALIAS" -storepass:env PASS_ENV | grep -E 'SHA1:|SHA256:'
echo
echo "Next: back up ${DIR}/ (password manager or encrypted USB) and copy it to your other release machine."
