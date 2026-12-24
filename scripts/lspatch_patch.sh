#!/usr/bin/env bash
# Build an LSPatch-patched copy of a split app with RecklessHook embedded (non-root).
#
# Verified with LSPatch v1.2 build 487 (JingMatrix, libxposed API 102) on a non-root
# Android 17 phone and Chess.com 4.10.40 (base + arm64 + xxhdpi splits).
#
# Usage:
#   LSPATCH_KEYSTORE=... LSPATCH_KEYSTORE_PASS=... LSPATCH_KEY_ALIAS=... LSPATCH_KEY_PASS=... \
#     scripts/lspatch_patch.sh <lspatch.jar> <recklesshook.apk> <out-dir> \
#       <base.apk> <split_config.arm64_v8a.apk> [more splits...]
#
# Requirements: Java 21+ for lspatch.jar, Android build-tools (apksigner, zipalign),
# python3, and a signing keystore (the same key signs the patched base and splits).
set -euo pipefail

if [ "$#" -lt 5 ]; then
  sed -n '2,13p' "$0"
  exit 2
fi

LSPATCH_JAR="$1"
MODULE_APK="$2"
OUT_DIR="$3"
shift 3
INPUT_APKS=("$@")

: "${LSPATCH_KEYSTORE:?set LSPATCH_KEYSTORE to a signing keystore}"
: "${LSPATCH_KEYSTORE_PASS:?set LSPATCH_KEYSTORE_PASS}"
: "${LSPATCH_KEY_ALIAS:?set LSPATCH_KEY_ALIAS}"
: "${LSPATCH_KEY_PASS:?set LSPATCH_KEY_PASS}"

BUILD_TOOLS="${ANDROID_BUILD_TOOLS:-}"
if [ -z "$BUILD_TOOLS" ]; then
  BUILD_TOOLS="$(dirname "$(command -v apksigner 2>/dev/null || echo /nonexistent/apksigner)")"
fi
APKSIGNER="$BUILD_TOOLS/apksigner"
[ -x "$APKSIGNER" ] || { echo "error: apksigner not found; set ANDROID_BUILD_TOOLS" >&2; exit 1; }
[ -f "$LSPATCH_JAR" ] || { echo "error: lspatch jar not found: $LSPATCH_JAR" >&2; exit 1; }
[ -f "$MODULE_APK" ] || { echo "error: module apk not found: $MODULE_APK" >&2; exit 1; }

# Extract the engine binary from the module APK before patching.
ENGINE_SO="$(mktemp)"
trap 'rm -f "$ENGINE_SO"' EXIT
unzip -p "$MODULE_APK" lib/arm64-v8a/libreckless.so > "$ENGINE_SO"
[ -s "$ENGINE_SO" ] || { echo "error: libreckless.so missing in $MODULE_APK" >&2; exit 1; }

rm -rf "$OUT_DIR"
mkdir -p "$OUT_DIR"

echo ">> patching with LSPatch (embedded module, signature bypass level 2)"
java -jar "$LSPATCH_JAR" \
  -o "$OUT_DIR" -f --extract-libs -l 2 \
  -k "$LSPATCH_KEYSTORE" "$LSPATCH_KEYSTORE_PASS" "$LSPATCH_KEY_ALIAS" "$LSPATCH_KEY_PASS" \
  -m "$MODULE_APK" \
  "${INPUT_APKS[@]}"

ARM64_SPLIT="$(find "$OUT_DIR" -maxdepth 1 -type f -name '*arm64*' | head -n 1 || true)"
[ -n "$ARM64_SPLIT" ] || { echo "error: patched arm64 split not found in $OUT_DIR" >&2; exit 1; }

echo ">> bundling libreckless.so into $(basename "$ARM64_SPLIT")"
python3 - "$ARM64_SPLIT" "$ENGINE_SO" <<'PY'
import os, struct, sys, zipfile

apk, lib = sys.argv[1], sys.argv[2]
name = "lib/arm64-v8a/libreckless.so"
with zipfile.ZipFile(apk, "a") as zf:
    offset = zf.fp.tell()
    pad = (4096 - ((offset + 30 + len(name)) % 4096)) % 4096
    if pad < 4:
        pad += 4096
    extra = struct.pack("<HH", 0x9999, pad - 4) + b"\x00" * (pad - 4)
    zi = zipfile.ZipInfo(name, date_time=(1981, 1, 1, 0, 0, 0))
    zi.compress_type = zipfile.ZIP_STORED
    zi.external_attr = 0o100755 << 16
    zi.extra = extra
    with open(lib, "rb") as f:
        zf.writestr(zi, f.read())
print("injected", name, os.path.getsize(lib), "bytes (stored, 4096-aligned)")
PY

echo ">> re-signing splits"
for split in "$OUT_DIR"/*split_config*.apk; do
  [ -e "$split" ] || continue
  "$APKSIGNER" sign \
    --ks "$LSPATCH_KEYSTORE" --ks-pass "pass:$LSPATCH_KEYSTORE_PASS" \
    --key-pass "pass:$LSPATCH_KEY_PASS" --ks-key-alias "$LSPATCH_KEY_ALIAS" \
    --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
    --min-sdk-version 28 --out "$split.signed" "$split"
  mv "$split.signed" "$split"
done

echo ">> done: $OUT_DIR"
ls -1 "$OUT_DIR"/*.apk
echo
echo "Install on the phone (use --user 0 on multi-user Samsung builds):"
echo "  adb install-multiple -r --user 0 $(find "$OUT_DIR" -maxdepth 1 -name '*.apk' | sort | tr '\n' ' ')"
