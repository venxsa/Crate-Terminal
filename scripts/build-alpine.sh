#!/bin/bash
set -euo pipefail

OUT="${1:?usage: build-alpine.sh OUTPUT_DIR}"
MIRROR="${ALPINE_MIRROR:-https://dl-cdn.alpinelinux.org/alpine}"
BRANCH="${ALPINE_BRANCH:-latest-stable}"
SIZE="${ROOTFS_SIZE:-1G}"
WORK="$(mktemp -d)"
IMG="$WORK/root.img"
MNT="$WORK/mnt"
MOUNTS="dev/pts dev proc sys"

mkdir -p "$OUT" "$MNT"

cleanup() {
    for m in $MOUNTS; do
        sudo umount "$MNT/$m" 2>/dev/null || true
    done
    sudo umount "$MNT" 2>/dev/null || true
}
trap cleanup EXIT

in_guest() {
    sudo chroot "$MNT" /usr/bin/env PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin "$@"
}

guest_file() {
    sudo mkdir -p "$(dirname "$MNT$1")"
    sudo tee "$MNT$1" > /dev/null
}

RELEASES="$MIRROR/$BRANCH/releases/aarch64"
ROOTFS="$(curl -L --fail --retry 3 "$RELEASES/latest-releases.yaml" \
    | grep -oE 'alpine-minirootfs-[0-9.]+-aarch64\.tar\.gz' | head -1)"
curl -L --fail --retry 3 -o "$WORK/$ROOTFS" "$RELEASES/$ROOTFS"
curl -L --fail --retry 3 -o "$WORK/$ROOTFS.sha256" "$RELEASES/$ROOTFS.sha256"
(cd "$WORK" && sha256sum -c "$ROOTFS.sha256")

truncate -s "$SIZE" "$IMG"
mkfs.ext4 -q -F -L rootfs "$IMG"
sudo mount -o loop "$IMG" "$MNT"
sudo tar -xzf "$WORK/$ROOTFS" -C "$MNT"

sudo update-binfmts --enable qemu-aarch64 || true
sudo cp /usr/bin/qemu-aarch64-static "$MNT/usr/bin/"
sudo mount -t proc proc "$MNT/proc"
sudo mount -t sysfs sys "$MNT/sys"
sudo mount --bind /dev "$MNT/dev"
sudo mount --bind /dev/pts "$MNT/dev/pts"
sudo cp /etc/resolv.conf "$MNT/etc/resolv.conf"

in_guest apk add --no-cache alpine-base linux-virt mkinitfs e2fsprogs e2fsprogs-extra bash

VERSION="$(basename "$(ls -d "$MNT"/lib/modules/* | sort -V | tail -1)")"
echo 'features="base ext4 virtio"' | guest_file /etc/mkinitfs/mkinitfs.conf
in_guest mkinitfs -c /etc/mkinitfs/mkinitfs.conf -b / "$VERSION"

sudo gzip -dc "$MNT/boot/initramfs-virt" | cpio -it > "$WORK/initrd.list"
for module in virtio_mmio virtio_blk; do
    grep -qE "/$module\.ko" "$WORK/initrd.list" \
        || sudo grep -qE "/$module\.ko" "$MNT/lib/modules/$VERSION/modules.builtin" \
        || { echo "missing driver: $module"; exit 1; }
done

echo "alpine" | guest_file /etc/hostname
printf '127.0.0.1 localhost alpine\n::1 localhost\n' | guest_file /etc/hosts
echo "/dev/vda / ext4 rw,noatime 0 0" | guest_file /etc/fstab
printf 'virtio_net\nvirtio_gpu\nvirtio_input\nevdev\n' | sudo tee -a "$MNT/etc/modules" > /dev/null

guest_file /etc/network/interfaces <<'NET'
auto lo
iface lo inet loopback

auto eth0
iface eth0 inet static
    address 10.0.2.15
    netmask 255.255.255.0
    gateway 10.0.2.2
NET

guest_file /etc/inittab <<'INITTAB'
::sysinit:/sbin/openrc sysinit
::sysinit:/sbin/openrc boot
::wait:/sbin/openrc default
ttyAMA0::respawn:/sbin/getty -n -l /usr/local/sbin/autologin 115200 ttyAMA0 xterm-256color
::ctrlaltdel:/sbin/reboot
::shutdown:/sbin/openrc shutdown
INITTAB

printf '#!/bin/sh\nexec /bin/login -f root\n' | guest_file /usr/local/sbin/autologin
sudo chmod 755 "$MNT/usr/local/sbin/autologin"
sudo sed -i -E 's#^(root:.*):/bin/(a?sh)$#\1:/bin/bash#' "$MNT/etc/passwd"

printf '#!/bin/sh\nresize2fs /dev/vda\n' | guest_file /etc/local.d/grow.start
sudo chmod 755 "$MNT/etc/local.d/grow.start"

guest_file /etc/profile.d/crate-resize.sh <<'PROFILE'
if [ -n "${BASH_VERSION:-}" ] && [ "$(tty)" = /dev/ttyAMA0 ]; then
    resize() {
        local reply
        IFS= read -rs -t 1 -d R -p $'\e7\e[999;999H\e[6n\e8' reply || return 0
        reply="${reply##*[}"
        [[ "$reply" =~ ^([0-9]+)\;([0-9]+)$ ]] || return 0
        stty rows "${BASH_REMATCH[1]}" cols "${BASH_REMATCH[2]}"
    }
    crate_prompt() {
        local status=$?
        read -t 0 || resize
        return $status
    }
    resize
    PROMPT_COMMAND="crate_prompt${PROMPT_COMMAND:+; $PROMPT_COMMAND}"
    PS1='\u@\h:\w\$ '
fi
PROFILE

for entry in sysinit:devfs sysinit:dmesg sysinit:mdev sysinit:hwdrivers \
    boot:modules boot:sysctl boot:hostname boot:bootmisc boot:syslog boot:networking \
    default:local shutdown:mount-ro shutdown:killprocs shutdown:savecache; do
    in_guest rc-update add "${entry#*:}" "${entry%%:*}"
done

printf 'nameserver 10.0.2.3\nnameserver 1.1.1.1\n' | guest_file /etc/resolv.conf

sudo cp "$MNT/boot/vmlinuz-virt" "$WORK/vmlinuz"
sudo cp "$MNT/boot/initramfs-virt" "$OUT/initrd"
sudo chown "$(id -u):$(id -g)" "$WORK/vmlinuz" "$OUT/initrd"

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
elif data[:2] == b"\x1f\x8b":
    data = gzip.decompress(data)
if data[56:60] != b"ARMd":
    raise SystemExit("the unpacked kernel is not an arm64 Image")
open(dst, "wb").write(data)
PY

echo "root=/dev/vda rw rootfstype=ext4 modules=virtio_mmio,virtio_blk,ext4 console=ttyAMA0 loglevel=4 mitigations=off" > "$OUT/cmdline.txt"
e2fsck -fy "$IMG" || [ $? -le 1 ]
gzip -9 -c "$IMG" > "$OUT/root_part.gz"
rm -rf "$WORK"
ls -lh "$OUT"
