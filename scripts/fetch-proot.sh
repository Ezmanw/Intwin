#!/bin/bash
# Fetches proot (+ deps) built for Android from Termux's package repo and
# repackages them as native libraries so the app can exec them without root.
#   scripts/fetch-proot.sh android/app/src/main/jniLibs/arm64-v8a
set -euo pipefail
OUT=${1:?usage: fetch-proot.sh OUTDIR}
B=https://packages.termux.dev/apt/termux-main
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
curl -fsSL "$B/dists/stable/main/binary-aarch64/Packages" -o "$T/Packages"
for p in proot libtalloc libandroid-shmem; do
  f=$(awk -v p="$p" '$1=="Package:"{n=$2} $1=="Filename:"&&n==p{print $2}' "$T/Packages" | tail -1)
  [ -n "$f" ] || { echo "package $p not found" >&2; exit 1; }
  curl -fsSL "$B/$f" -o "$T/$p.deb"; mkdir -p "$T/$p"; dpkg-deb -x "$T/$p.deb" "$T/$p"
done
U=data/data/com.termux/files/usr
mkdir -p "$OUT"
cp "$T/proot/$U/bin/proot"                  "$OUT/libproot.so"
cp "$T/proot/$U/libexec/proot/loader"       "$OUT/libproot-loader.so"
cp "$(readlink -f "$T/libtalloc/$U/lib/libtalloc.so.2")" "$OUT/libtalloc.so"
cp "$(readlink -f "$T/libandroid-shmem/$U/lib/libandroid-shmem.so")" "$OUT/libandroid-shmem.so"
# Android only unpacks lib*.so, so drop the versioned soname + Termux's prefix.
patchelf --replace-needed libtalloc.so.2 libtalloc.so --set-rpath '$ORIGIN' "$OUT/libproot.so"
ls -l "$OUT"
