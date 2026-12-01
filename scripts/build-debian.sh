#!/bin/bash
set -euo pipefail

OUT="${1:?usage: build-debian.sh OUTPUT_DIR}"
SUITE="${DEBIAN_SUITE:-trixie}"
SIZE="${ROOTFS_SIZE:-3G}"
MIRROR="${DEBIAN_MIRROR:-http://deb.debian.org/debian}"
WORK="$(mktemp -d)"
IMG="$WORK/root.img"
MNT="$WORK/mnt"

mkdir -p "$OUT" "$MNT"

cleanup() {
    for m in dev/pts dev proc sys; do
        sudo umount "$MNT/$m" 2>/dev/null || true
    done
    sudo umount "$MNT" 2>/dev/null || true
}
trap cleanup EXIT

truncate -s "$SIZE" "$IMG"
mkfs.ext4 -q -F -L rootfs "$IMG"
sudo mount -o loop "$IMG" "$MNT"

PACKAGES="systemd-sysv,udev,dbus,iproute2,iputils-ping,ca-certificates,curl,nano,less,procps,kmod,sudo,locales,initramfs-tools,login,util-linux,e2fsprogs"

sudo update-binfmts --enable qemu-aarch64 || true
sudo debootstrap --arch=arm64 --foreign --variant=minbase --include="$PACKAGES" "$SUITE" "$MNT" "$MIRROR" \
    || sudo debootstrap --no-check-gpg --arch=arm64 --foreign --variant=minbase --include="$PACKAGES" "$SUITE" "$MNT" "$MIRROR"
sudo cp /usr/bin/qemu-aarch64-static "$MNT/usr/bin/"
sudo chroot "$MNT" /debootstrap/debootstrap --second-stage

sudo mount -t proc proc "$MNT/proc"
sudo mount -t sysfs sys "$MNT/sys"
sudo mount --bind /dev "$MNT/dev"
sudo mount --bind /dev/pts "$MNT/dev/pts"
sudo cp /etc/resolv.conf "$MNT/etc/resolv.conf"

sudo mkdir -p "$MNT/etc/initramfs-tools/conf.d"
echo "RESUME=none" | sudo tee "$MNT/etc/initramfs-tools/conf.d/resume" > /dev/null

sudo chroot "$MNT" env DEBIAN_FRONTEND=noninteractive apt-get update
sudo chroot "$MNT" env DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends linux-image-arm64
sudo chroot "$MNT" apt-get clean

echo "crate" | sudo tee "$MNT/etc/hostname" > /dev/null
printf '127.0.0.1 localhost\n127.0.1.1 crate\n' | sudo tee "$MNT/etc/hosts" > /dev/null
echo "/dev/vda / ext4 defaults 0 1" | sudo tee "$MNT/etc/fstab" > /dev/null
echo "root:root" | sudo chroot "$MNT" chpasswd

sudo mkdir -p "$MNT/etc/systemd/system/serial-getty@.service.d"
printf '[Service]\nExecStart=\nExecStart=-/sbin/agetty --autologin root --noclear --keep-baud 115200,38400,9600 %%I $TERM\n' \
    | sudo tee "$MNT/etc/systemd/system/serial-getty@.service.d/autologin.conf" > /dev/null

sudo tee "$MNT/usr/local/sbin/net-up.sh" > /dev/null <<'NET'
#!/bin/sh
for path in /sys/class/net/*; do
    name="$(basename "$path")"
    [ "$name" = "lo" ] && continue
    ip link set "$name" up
    ip addr add 10.0.2.15/24 dev "$name"
    ip route add default via 10.0.2.2
    break
done
ip link set lo up
NET
sudo chmod +x "$MNT/usr/local/sbin/net-up.sh"

sudo tee "$MNT/etc/systemd/system/net-up.service" > /dev/null <<'UNIT'
[Unit]
Description=Static user-mode network
After=systemd-udevd.service
Before=network.target

[Service]
Type=oneshot
RemainAfterExit=yes
ExecStart=/usr/local/sbin/net-up.sh

[Install]
WantedBy=multi-user.target
UNIT
sudo chroot "$MNT" systemctl enable net-up.service

printf 'nameserver 10.0.2.3\nnameserver 1.1.1.1\n' | sudo tee "$MNT/etc/resolv.conf" > /dev/null

KERNEL="$(ls "$MNT"/boot/vmlinuz-* | sort | tail -1)"
INITRD="$(ls "$MNT"/boot/initrd.img-* | sort | tail -1)"
sudo cp "$KERNEL" "$WORK/vmlinuz"
sudo cp "$INITRD" "$WORK/initrd"
sudo chown "$(id -u):$(id -g)" "$WORK/vmlinuz" "$WORK/initrd"

sudo rm -f "$MNT/usr/bin/qemu-aarch64-static"
cleanup
trap - EXIT

python3 - "$WORK/vmlinuz" "$OUT/kernel" <<'PY'
import gzip
import struct
import subprocess
import sys

src, dst = sys.argv[1], sys.argv[2]
data = open(src, "rb").read()
if data[4:8] == b"zimg":
    offset, size = struct.unpack("<II", data[8:16])
    kind = data[24:32].split(b"\0")[0]
    payload = data[offset:offset + size]
    if kind == b"gzip":
        data = gzip.decompress(payload)
    elif kind == b"zstd":
        data = subprocess.run(["zstd", "-d", "-c"], input=payload, stdout=subprocess.PIPE, check=True).stdout
    else:
        raise SystemExit("unsupported zboot compression: %r" % kind)
open(dst, "wb").write(data)
PY

cp "$WORK/initrd" "$OUT/initrd"
e2fsck -fy "$IMG" || true
gzip -9 -c "$IMG" > "$OUT/root_part.gz"
rm -rf "$WORK"
ls -la "$OUT"
