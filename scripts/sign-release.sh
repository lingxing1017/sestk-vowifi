#!/usr/bin/env bash
# Use the existing SESTK signing key. Never store credentials in this repository.
set -euo pipefail

if [[ $# -ne 4 ]]; then
  printf 'Usage: SESTK_SIGN_STOREPASS=… %s unsigned.apk keystore alias output-dir\n' "$0" >&2
  exit 2
fi
unsigned=$1
keystore=$2
alias=$3
out_dir=$4
[[ -f "$unsigned" && -f "$keystore" ]]
: "${SESTK_SIGN_STOREPASS:?Set SESTK_SIGN_STOREPASS in the environment}"
export SESTK_SIGN_STOREPASS
export SESTK_SIGN_KEYPASS="${SESTK_SIGN_KEYPASS:-$SESTK_SIGN_STOREPASS}"

sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
bt=${SESTK_BUILD_TOOLS_DIR:-${sdk:?Set ANDROID_HOME, ANDROID_SDK_ROOT or SESTK_BUILD_TOOLS_DIR}/build-tools/36.0.0}
for tool in aapt2 zipalign apksigner; do
  [[ -x "$bt/$tool" ]] || { printf 'Build tool missing: %s\n' "$bt/$tool" >&2; exit 1; }
done
expected=${SESTK_EXPECT_CERT_SHA1:-C9D8C1DF03960EA53DAAF8D25E6FDA27B4E893B5}
[[ "$expected" =~ ^[[:xdigit:]]{40}$ ]]
expected=$(printf '%s' "$expected" | tr '[:upper:]' '[:lower:]')
badging=$("$bt/aapt2" dump badging "$unsigned")
version=$(awk -F "'" '$1=="package: name=" && $2=="me.sestk.vowifi" { print $6; exit }' <<< "$badging")
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?$ ]] || {
  printf 'Expected a me.sestk.vowifi APK with a SemVer version name\n' >&2
  exit 1
}

mkdir -p "$out_dir"
name="SESTK-VoWiFi-v${version}-signed.apk"
[[ ! -e "$out_dir/$name" && ! -e "$out_dir/$name.sha256" ]] || {
  printf 'Output already exists: %s\n' "$out_dir/$name" >&2
  exit 1
}
staging=$(mktemp -d "$out_dir/.sestk-sign.XXXXXXXX")
trap 'rm -rf -- "$staging"' EXIT
"$bt/zipalign" -f -P 16 4 "$unsigned" "$staging/aligned.apk"
"$bt/apksigner" sign --ks "$keystore" --ks-key-alias "$alias" \
  --ks-pass env:SESTK_SIGN_STOREPASS --key-pass env:SESTK_SIGN_KEYPASS \
  --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true --v4-signing-enabled false \
  --out "$staging/$name" "$staging/aligned.apk"
"$bt/zipalign" -c -P 16 4 "$staging/$name"
verified=$("$bt/apksigner" verify --verbose --print-certs "$staging/$name")
actual=$(awk '/^Signer #1 certificate SHA-1 digest:/ { print tolower($NF) }' <<< "$verified")
[[ "$actual" == "$expected" ]] || {
  printf 'Unexpected certificate SHA-1: %s (expected %s)\n' "$actual" "$expected" >&2
  exit 1
}
printf '%s\n' "$verified"
(
  cd "$staging"
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$name" > "$name.sha256"
  else
    shasum -a 256 "$name" > "$name.sha256"
  fi
)
mv -- "$staging/$name" "$staging/$name.sha256" "$out_dir/"
printf 'APK: %s/%s\n' "$out_dir" "$name"
