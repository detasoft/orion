#!/usr/bin/env bash
set -euo pipefail

port=${ARM64_PORT:-2222}
firmware=${ARM64_EFI:-/usr/share/AAVMF/AAVMF_CODE.fd}
[[ $port =~ ^[1-9][0-9]{0,4}$ && $port -le 65535 ]] || { echo "Invalid ARM64_PORT" >&2; exit 64; }
[[ -r $firmware ]] || { echo "Set ARM64_EFI to the AArch64 UEFI firmware file" >&2; exit 1; }
firmware=$(realpath "$firmware")
image=$("$(dirname "$0")/arm64-download.sh")
vm=
client=
work=$(mktemp -d "${TMPDIR:-/tmp}/orion-arm64.XXXXXXXX")
cleanup() {
    if [[ -n $client ]]; then
        kill "$client" 2>/dev/null || true
    fi
    if [[ -n $vm ]]; then
        kill "$vm" 2>/dev/null || true
        wait "$vm" || true
    fi
    rm -rf -- "$work"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP

ssh-keygen -q -t ed25519 -N '' -C orion -f "$work/key"
ssh-keygen -q -t ed25519 -N '' -C guest -f "$work/host"
echo "orion-arm64 $(cat "$work/host.pub")" > "$work/known_hosts"
echo 'instance-id: orion-arm64' > "$work/meta-data"
cat > "$work/user-data" <<CLOUD
#cloud-config
ssh_keys:
  ed25519_private: |
$(sed 's/^/    /' "$work/host")
  ed25519_public: $(cat "$work/host.pub")
ssh_authorized_keys:
  - $(cat "$work/key.pub")
CLOUD
mkisofs -quiet -output "$work/seed.iso" -volid cidata -joliet -rock "$work/user-data" "$work/meta-data"
qemu-img create -q -f qcow2 -F qcow2 -b "$image" "$work/disk.qcow2" 32G
(
    cd "$work"
    exec qemu-system-aarch64 -machine virt -cpu max -accel tcg -m 4096 -smp 4 \
        -bios "$firmware" -display none -monitor none -serial file:console.log -no-reboot \
        -drive if=virtio,format=qcow2,file=disk.qcow2 \
        -drive if=virtio,format=raw,readonly=on,file=seed.iso \
        -nic "user,model=virtio-net-pci,hostfwd=tcp:127.0.0.1:$port-:22"
) &
vm=$!
connect=(ssh -F /dev/null -p "$port" -i "$work/key" -o BatchMode=yes -o IdentitiesOnly=yes
    -o ConnectTimeout=5 -o HostKeyAlias=orion-arm64 -o StrictHostKeyChecking=yes
    -o "UserKnownHostsFile=$work/known_hosts"
    -o GlobalKnownHostsFile=/dev/null -o LogLevel=ERROR ubuntu@127.0.0.1)
echo "Booting disposable Ubuntu ARM64 on localhost:$port" >&2
deadline=$((SECONDS + 300))
until timeout 10 "${connect[@]}" true </dev/null 2>/dev/null; do
    if ! kill -0 "$vm" 2>/dev/null || (( SECONDS >= deadline )); then
        echo "ARM64 guest failed to start" >&2
        if [[ -f $work/console.log ]]; then tail -n 25 "$work/console.log" >&2; fi
        exit 1
    fi
    sleep 2
done
timeout 120 "${connect[@]}" cloud-init status --wait </dev/null >&2
if (( $# )); then
    printf -v command '%q ' "$@"
    connect+=("$command")
fi
"${connect[@]}" <&0 &
client=$!
wait "$client"
