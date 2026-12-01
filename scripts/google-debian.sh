#!/bin/bash
set -euo pipefail

OUT="${1:?usage: google-debian.sh OUTPUT_DIR}"
URL="${GOOGLE_IMAGE_URL:-https://dl.google.com/android/ferrochrome/latest/aarch64/images.tar.gz}"
EXTRA="${ROOTFS_EXTRA:-1G}"
WORK="$(mktemp -d)"
IMG="$WORK/root_part"
MNT="$WORK/mnt"
MOUNTS="dev/pts dev proc sys run"

mkdir -p "$OUT" "$MNT"

cleanup() {
    for m in $MOUNTS; do
        sudo umount "$MNT/$m" 2>/dev/null || true
    done
    sudo umount "$MNT" 2>/dev/null || true
}
trap cleanup EXIT

in_guest() {
    sudo chroot "$MNT" /usr/bin/env DEBIAN_FRONTEND=noninteractive \
        PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin "$@"
}

check_fs() {
    local status=0
    e2fsck -fy "$IMG" || status=$?
    [ "$status" -le 1 ]
}

curl -L --fail --retry 3 -o "$WORK/images.tar.gz" "$URL"
tar -tzvf "$WORK/images.tar.gz"
tar -xzf "$WORK/images.tar.gz" -C "$WORK" root_part
rm "$WORK/images.tar.gz"

check_fs
truncate -s "+$EXTRA" "$IMG"
resize2fs "$IMG"
sudo mount -o loop "$IMG" "$MNT"

sudo update-binfmts --enable qemu-aarch64 || true
sudo cp /usr/bin/qemu-aarch64-static "$MNT/usr/bin/"
sudo mount -t proc proc "$MNT/proc"
sudo mount -t sysfs sys "$MNT/sys"
sudo mount --bind /dev "$MNT/dev"
sudo mount --bind /dev/pts "$MNT/dev/pts"
sudo mount -t tmpfs tmpfs "$MNT/run"

HAD_RESOLV=false
if sudo test -e "$MNT/etc/resolv.conf" || sudo test -L "$MNT/etc/resolv.conf"; then
    sudo mv "$MNT/etc/resolv.conf" "$MNT/etc/resolv.conf.orig"
    HAD_RESOLV=true
fi
sudo cp /etc/resolv.conf "$MNT/etc/resolv.conf"
printf '#!/bin/sh\nexit 101\n' | sudo tee "$MNT/usr/sbin/policy-rc.d" > /dev/null
sudo chmod +x "$MNT/usr/sbin/policy-rc.d"

for hook in postinst.d postrm.d; do
    in_guest dpkg-divert --local --rename \
        --divert "/etc/kernel/$hook/zz-update-grub.disabled" \
        --add "/etc/kernel/$hook/zz-update-grub"
done

sudo cat "$MNT/etc/fstab" || true
sudo cp "$MNT/etc/fstab" "$MNT/etc/fstab.google" || true
echo "/dev/vda / ext4 defaults 0 1" | sudo tee "$MNT/etc/fstab" > /dev/null

sudo mkdir -p "$MNT/etc/initramfs-tools/conf.d"
echo "RESUME=none" | sudo tee "$MNT/etc/initramfs-tools/conf.d/resume" > /dev/null
printf 'virtio_mmio\nvirtio_blk\nvirtio_net\nvirtio_console\next4\n' \
    | sudo tee -a "$MNT/etc/initramfs-tools/modules" > /dev/null

in_guest apt-get update
in_guest apt-get install -y --no-install-recommends initramfs-tools linux-image-arm64 iproute2 kmod e2fsprogs

PACKAGE="$(in_guest dpkg-query -W -f='${Depends}' linux-image-arm64 | grep -oE 'linux-image-[^ ,]+' | head -1)"
VERSION="${PACKAGE#linux-image-}"
echo "Debian kernel: $VERSION"
in_guest update-initramfs -c -k "$VERSION" || in_guest update-initramfs -u -k "$VERSION"
in_guest lsinitramfs "/boot/initrd.img-$VERSION" > "$WORK/initrd.list"
for module in virtio_mmio virtio_blk; do
    grep -q "/$module\.ko" "$WORK/initrd.list" \
        || sudo grep -q "/$module\.ko" "$MNT/lib/modules/$VERSION/modules.builtin" \
        || { echo "missing driver: $module"; exit 1; }
done

sudo cp "$MNT/boot/vmlinuz-$VERSION" "$WORK/vmlinuz"
sudo cp "$MNT/boot/initrd.img-$VERSION" "$WORK/initrd"
sudo chown "$(id -u):$(id -g)" "$WORK/vmlinuz" "$WORK/initrd"

sudo mkdir -p "$MNT/etc/systemd/system/serial-getty@ttyAMA0.service.d"
printf '[Service]\nExecStart=\nExecStart=-/sbin/agetty --autologin root --noclear --keep-baud 115200,38400,9600 %%I $TERM\n' \
    | sudo tee "$MNT/etc/systemd/system/serial-getty@ttyAMA0.service.d/autologin.conf" > /dev/null

sudo tee "$MNT/usr/local/sbin/net-up.sh" > /dev/null <<'NET'
#!/bin/sh
for path in /sys/class/net/*; do
    [ -e "$path/device" ] || continue
    name="$(basename "$path")"
    ip link set "$name" up
    ip addr replace 10.0.2.15/24 dev "$name"
    ip route replace default via 10.0.2.2
    break
done
ip link set lo up
printf 'nameserver 10.0.2.3\nnameserver 1.1.1.1\n' > /etc/resolv.conf
NET
sudo chmod +x "$MNT/usr/local/sbin/net-up.sh"

sudo tee "$MNT/etc/systemd/system/net-up.service" > /dev/null <<'UNIT'
[Unit]
Description=Static user-mode network
After=systemd-udevd.service network.target

[Service]
Type=oneshot
RemainAfterExit=yes
ExecStart=/usr/local/sbin/net-up.sh

[Install]
WantedBy=multi-user.target
UNIT
printf 'virtio_gpu\nvirtio_input\nevdev\n' | sudo tee "$MNT/etc/modules-load.d/crate.conf" > /dev/null
in_guest systemctl enable net-up.service

sudo tee "$MNT/etc/systemd/system/grow-root.service" > /dev/null <<'UNIT'
[Unit]
Description=Grow the root filesystem to the disk size
After=systemd-remount-fs.service

[Service]
Type=oneshot
ExecStart=/usr/sbin/resize2fs /dev/vda

[Install]
WantedBy=multi-user.target
UNIT
in_guest systemctl enable grow-root.service

sudo tee "$MNT/etc/profile.d/crate-resize.sh" > /dev/null <<'PROFILE'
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
fi
PROFILE
in_guest apt-get clean

sudo rm -f "$MNT/usr/sbin/policy-rc.d" "$MNT/usr/bin/qemu-aarch64-static" "$MNT/etc/resolv.conf"
if [ "$HAD_RESOLV" = true ]; then
    sudo mv "$MNT/etc/resolv.conf.orig" "$MNT/etc/resolv.conf"
fi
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
open(dst, "wb").write(data)
PY

cp "$WORK/initrd" "$OUT/initrd"
check_fs
pigz -9 -c "$IMG" > "$OUT/root_part.gz"
rm -rf "$WORK"
ls -lh "$OUT"
