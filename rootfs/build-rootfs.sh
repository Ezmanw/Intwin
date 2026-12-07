#!/bin/bash
# Builds the Intwin Debian rootfs (arm64). Run as root on an arm64 host.
#   ./build-rootfs.sh OUTPUT.tar.zst
set -euo pipefail
OUT=${1:?usage: build-rootfs.sh OUT.tar.zst}
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=${ROOT:-/var/tmp/intwin-rootfs}
MESA_VERSION=${MESA_VERSION:-25.3.6}
SUITE=trixie

rm -rf "$ROOT"
debootstrap --arch=arm64 --variant=minbase --include=ca-certificates "$SUITE" "$ROOT" http://deb.debian.org/debian

mount --bind /dev "$ROOT/dev"; mount -t proc proc "$ROOT/proc"; mount -t sysfs sys "$ROOT/sys"
trap 'umount -lf "$ROOT/dev" "$ROOT/proc" "$ROOT/sys" 2>/dev/null || true' EXIT
inroot() { chroot "$ROOT" /usr/bin/env -i HOME=/root PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin DEBIAN_FRONTEND=noninteractive "$@"; }

cat > "$ROOT/etc/apt/sources.list.d/debian.sources" <<EOT
Types: deb
URIs: http://deb.debian.org/debian
Suites: $SUITE $SUITE-updates
Components: main contrib non-free-firmware
Signed-By: /usr/share/keyrings/debian-archive-keyring.gpg

Types: deb
URIs: http://deb.debian.org/debian-security
Suites: $SUITE-security
Components: main contrib non-free-firmware
Signed-By: /usr/share/keyrings/debian-archive-keyring.gpg
EOT
rm -f "$ROOT/etc/apt/sources.list"
printf 'APT::Install-Recommends "false";\n' > "$ROOT/etc/apt/apt.conf.d/90intwin"
echo "nameserver 1.1.1.1" > "$ROOT/etc/resolv.conf"

inroot apt-get update
inroot apt-get install -y $(grep -vE '^\s*(#|$)' "$HERE/packages.txt")

# --- Mesa with the KGSL backend (Adreno on the stock Android kernel) -------
cp "$HERE/build-mesa.sh" "$ROOT/root/build-mesa.sh"
inroot env MESA_VERSION="$MESA_VERSION" bash /root/build-mesa.sh
rm -f "$ROOT/root/build-mesa.sh"

# --- Wayland bridge -------------------------------------------------------
mkdir -p "$ROOT/root/bridge" && cp -r "$HERE/../bridge/." "$ROOT/root/bridge/"
inroot bash -c 'cd /root/bridge && meson setup build --prefix=/usr/local --buildtype=release && ninja -C build install'
rm -rf "$ROOT/root/bridge"

# --- overlay, user, config ------------------------------------------------
cp -a "$HERE/overlay/." "$ROOT/"
# Android group ids so an unprivileged user can use network, GPU, audio, input.
for g in "3003 aid_inet" "3004 aid_net_raw" "1003 aid_graphics" "1004 aid_input" "1005 aid_audio" "1007 aid_log"; do
  set -- $g; inroot groupadd -g "$1" "$2" || true
done
inroot useradd -m -u 1000 -s /bin/bash -G audio,video,render,input,aid_inet,aid_net_raw,aid_graphics,aid_input,aid_audio intwin
echo "intwin ALL=(ALL) NOPASSWD:ALL" > "$ROOT/etc/sudoers.d/intwin"; chmod 440 "$ROOT/etc/sudoers.d/intwin"
echo "intwin" > "$ROOT/etc/hostname"
printf '127.0.0.1 localhost intwin\n' > "$ROOT/etc/hosts"
printf 'en_US.UTF-8 UTF-8\n' > "$ROOT/etc/locale.gen"; inroot locale-gen
echo 'LANG=en_US.UTF-8' > "$ROOT/etc/default/locale"
ln -sf /run/systemd/resolve/stub-resolv.conf "$ROOT/etc/resolv.conf.sys" 2>/dev/null || true
echo "$(date -u +%Y-%m-%d) mesa-$MESA_VERSION" > "$ROOT/etc/intwin-release"

# --- slim down --------------------------------------------------------------
inroot apt-mark manual libwlroots-0.18 libwayland-server0 libwayland-client0 libwayland-egl1 libxkbcommon0 libvulkan1 libelf1t64 libexpat1 libzstd1 libdrm2 libglvnd0 libegl1 libpixman-1-0 libinput10 libseat1 libdisplay-info2 libliftoff0 libxcb-errors0 || true
inroot apt-get purge -y $(grep -vE '^\s*(#|$)' "$HERE/build-deps.txt") || true
inroot apt-get -y autoremove --purge
inroot apt-get clean
rm -rf "$ROOT"/var/lib/apt/lists/* "$ROOT"/var/cache/* "$ROOT"/usr/share/doc/* "$ROOT"/usr/share/man/* "$ROOT"/tmp/* "$ROOT"/root/.cache
rm -f "$ROOT/etc/resolv.conf"; : > "$ROOT/etc/resolv.conf"

umount -lf "$ROOT/dev" "$ROOT/proc" "$ROOT/sys"; trap - EXIT
tar --numeric-owner -C "$ROOT" -cf - . | zstd -T0 -19 --long=27 -o "$OUT"
ls -lh "$OUT"
