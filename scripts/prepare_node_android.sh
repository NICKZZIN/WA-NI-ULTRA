#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_DIR="$ROOT_DIR/app/src/main/jniLibs/arm64-v8a"
WORK_DIR="$(mktemp -d)"
trap 'rm -rf "$WORK_DIR"' EXIT

echo "==> Installing patchelf and binutils if needed..."
if ! command -v patchelf >/dev/null 2>&1 || ! command -v readelf >/dev/null 2>&1; then
  sudo apt-get update -qq
  sudo apt-get install -y -qq patchelf binutils curl xz-utils dpkg
fi

TERMUX_BASE="https://packages.termux.dev/apt/termux-main"
echo "==> Fetching Termux aarch64 package index..."
curl -fsSL "$TERMUX_BASE/dists/stable/main/binary-aarch64/Packages" -o "$WORK_DIR/Packages"

download_and_extract() {
  local pkg="$1"
  local rel
  rel="$(awk -v p="$pkg" '
    $0 == "Package: " p { found=1; next }
    found && /^Package:/ { exit }
    found && /^Filename:/ { print $2; exit }
  ' "$WORK_DIR/Packages")"

  if [[ -z "$rel" ]]; then
    echo "ERROR: Package '$pkg' not found in Termux index" >&2
    exit 1
  fi

  local deb="$WORK_DIR/${pkg//+/x}.deb"
  echo "  -> Downloading $pkg ($rel)..."
  curl -fsSL "$TERMUX_BASE/$rel" -o "$deb"
  dpkg-deb -x "$deb" "$WORK_DIR/root"
}

for pkg in nodejs-lts zlib c-ares libsqlite openssl libicu "libc++"; do
  download_and_extract "$pkg"
done

USR_DIR="$WORK_DIR/root/data/data/com.termux/files/usr"
mkdir -p "$OUT_DIR"

copy_first_match() {
  local dir="$1"
  local pattern="$2"
  local dest="$3"
  local src
  src="$(find "$dir" -maxdepth 1 -type f -name "$pattern" | sort | head -n 1)"
  if [[ -z "$src" ]]; then
    src="$(find "$dir" -maxdepth 1 -name "$pattern" | sort | head -n 1)"
  fi
  if [[ -z "$src" || ! -e "$src" ]]; then
    echo "ERROR: Could not find '$pattern' in $dir" >&2
    exit 1
  fi
  cp -L "$src" "$dest"
  chmod 0644 "$dest"
}

echo "==> Copying Node.js 24 LTS & dependencies into jniLibs/arm64-v8a..."
cp -L "$USR_DIR/bin/node" "$OUT_DIR/libnode_bot.so"
chmod 0644 "$OUT_DIR/libnode_bot.so"

copy_first_match "$USR_DIR/lib" "libz.so.1*"        "$OUT_DIR/libbot_z.so"
copy_first_match "$USR_DIR/lib" "libcares.so*"      "$OUT_DIR/libbot_cares.so"
copy_first_match "$USR_DIR/lib" "libsqlite3.so*"    "$OUT_DIR/libbot_sqlite3.so"
copy_first_match "$USR_DIR/lib" "libcrypto.so.*"    "$OUT_DIR/libbot_crypto.so"
copy_first_match "$USR_DIR/lib" "libssl.so.*"       "$OUT_DIR/libbot_ssl.so"
copy_first_match "$USR_DIR/lib" "libc++_shared.so*" "$OUT_DIR/libbot_cxx.so"
copy_first_match "$USR_DIR/lib" "libicudata.so.*"   "$OUT_DIR/libbot_icudata.so"
copy_first_match "$USR_DIR/lib" "libicuuc.so.*"     "$OUT_DIR/libbot_icuuc.so"
copy_first_match "$USR_DIR/lib" "libicui18n.so.*"   "$OUT_DIR/libbot_icui18n.so"

echo "==> Rewriting ELF SONAME, DT_NEEDED, and 16KB page-aligned RUNPATH..."
for so in "$OUT_DIR"/libbot_*.so "$OUT_DIR/libnode_bot.so"; do
  base="$(basename "$so")"
  patchelf --page-size 16384 --set-soname "$base" "$so"

  mapfile -t needed_list < <(patchelf --print-needed "$so" || true)
  if [[ "${#needed_list[@]}" -gt 0 ]]; then
    patchelf --page-size 16384 --set-rpath '$ORIGIN' "$so"
  fi

  for need in "${needed_list[@]}"; do
    [[ -z "$need" ]] && continue
    new_need=""
    case "$need" in
      libz.so*)            new_need="libbot_z.so" ;;
      libcares.so*)        new_need="libbot_cares.so" ;;
      libsqlite3*.so*)     new_need="libbot_sqlite3.so" ;;
      libcrypto.so*)       new_need="libbot_crypto.so" ;;
      libssl.so*)          new_need="libbot_ssl.so" ;;
      libc++_shared.so*)   new_need="libbot_cxx.so" ;;
      libicudata.so*)      new_need="libbot_icudata.so" ;;
      libicuuc.so*)        new_need="libbot_icuuc.so" ;;
      libicui18n.so*)      new_need="libbot_icui18n.so" ;;
    esac
    if [[ -n "$new_need" && "$need" != "$new_need" ]]; then
      patchelf --page-size 16384 --replace-needed "$need" "$new_need" "$so"
    fi
  done
done

echo "==> Verifying patched ELF dependencies and exported symbols..."
if ! readelf -Ws "$OUT_DIR/libnode_bot.so" | grep -q '_ZN4node5StartEiPPc'; then
  echo "ERROR: _ZN4node5StartEiPPc missing from libnode_bot.so!" >&2
  exit 1
fi

ALLOWED_DEPS="libc.so libm.so libdl.so liblog.so libbot_z.so libbot_cares.so libbot_sqlite3.so libbot_crypto.so libbot_ssl.so libbot_cxx.so libbot_icudata.so libbot_icuuc.so libbot_icui18n.so"
for so in "$OUT_DIR"/libbot_*.so "$OUT_DIR/libnode_bot.so"; do
  base="$(basename "$so")"
  while IFS= read -r dep; do
    [[ -z "$dep" ]] && continue
    if ! grep -qw "$dep" <<<"$ALLOWED_DEPS"; then
      echo "ERROR: Unexpected unresolved DT_NEEDED '$dep' in $base" >&2
      exit 1
    fi
  done < <(patchelf --print-needed "$so")
done

ls -lh "$OUT_DIR"
echo "==> Embedded Android arm64 Node.js runtime prepared and verified 100%!"
