#!/system/bin/sh
# Starts the Intwin Linux session in a chroot. Must run as root.
#   intwin-launch.sh ROOTFS RUNDIR WIDTHxHEIGHT SCALE_PCT POSTURE
# Cleans up all mounts when the session ends, however it ends.
ROOT="$1"; RUN="$2"; SIZE="$3"; SCALE="$4"; POSTURE="$5"
[ -d "$ROOT/usr" ] || { echo "rootfs missing at $ROOT" >&2; exit 2; }
W=${SIZE%x*}; H=${SIZE#*x}

M="$ROOT/dev $ROOT/dev/pts $ROOT/proc $ROOT/sys $ROOT/run $ROOT/tmp $ROOT/run/intwin"
cleanup() {
  pkill -f "$ROOT/.*intwin-bridge" 2>/dev/null
  for m in $ROOT/run/intwin $ROOT/tmp $ROOT/run $ROOT/sys $ROOT/proc $ROOT/dev/pts $ROOT/dev; do
    umount -l "$m" 2>/dev/null
  done
}
trap cleanup EXIT INT TERM HUP
cleanup   # recover from a previous crashed session

mount --bind "$ROOT" "$ROOT" 2>/dev/null
mount -o bind /dev "$ROOT/dev" || exit 3
mount -t devpts -o gid=5,mode=620 devpts "$ROOT/dev/pts" 2>/dev/null
mount -t proc proc "$ROOT/proc"
mount -t sysfs sysfs "$ROOT/sys"
mount -t tmpfs -o mode=755 tmpfs "$ROOT/run"
mount -t tmpfs -o mode=1777 tmpfs "$ROOT/tmp"
mkdir -p "$ROOT/run/intwin" "$ROOT/run/user/1000"
mount --bind "$RUN" "$ROOT/run/intwin"
chmod 700 "$ROOT/run/user/1000"; chown 1000:1000 "$ROOT/run/user/1000"
chmod 777 "$RUN"
printf 'INTWIN_WIDTH=%s\nINTWIN_HEIGHT=%s\nINTWIN_SCALE_PCT=%s\nINTWIN_POSTURE=%s\n' \
  "$W" "$H" "$SCALE" "$POSTURE" > "$RUN/display.env"
chmod 666 "$RUN/display.env"

# Run as the unprivileged 'intwin' user, keeping the Android groups it needs
# (network 3003, raw net 3004, graphics 1003, input 1004, audio 1005).
chroot "$ROOT" /usr/bin/setpriv --reuid=1000 --regid=1000 \
  --groups=1000,3003,3004,1003,1004,1005 --inh-caps=-all \
  /usr/bin/env -i HOME=/home/intwin USER=intwin LOGNAME=intwin SHELL=/bin/bash \
  PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
  LANG=en_US.UTF-8 /usr/local/bin/intwin-session
