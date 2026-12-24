#!/usr/bin/env bash
set -euo pipefail

port=${ARM64_PORT:-2222}
firmware=${ARM64_EFI:-/usr/share/AAVMF/AAVMF_CODE.fd}
[[ $port =~ ^[1-9][0-9]{0,4}$ && $port -le 65535 ]] || { echo "Invalid ARM64_PORT" >&2; exit 64; }
[[ -r $firmware ]] || { echo "Set ARM64_EFI to the AArch64 UEFI firmware file" >&2; exit 1; }
firmware=$(realpath "$firmware")
here=$(dirname "$(realpath "$0")")
prepare=no
tmp=${TMPDIR:-/tmp}
case ${1:-} in
    --prepare)
        prepare=yes
        rust=$(awk -F '"' '/^channel = / {print $2}' "$here/../agent/session-host/rust-toolchain.toml")
        image=$("$here/arm64-download.sh")
        tmp=$(dirname "$image")
        key=$(cat "$here/arm64-download.sh" "$0" "$here/../agent/session-host/rust-toolchain.toml" | sha256sum)
        builder=$tmp/builder-${key%% *}.qcow2
        if [[ -f $builder ]]; then
            echo "$builder"
            exit 0
        fi
        ;;
    --builder)
        shift
        image=$("$0" --prepare)
        ;;
    *) image=$("$here/arm64-download.sh") ;;
esac
vm=
client=
work=$(mktemp -d "$tmp/orion-arm64.XXXXXXXX")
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
if [[ $prepare == yes ]]; then
    "${connect[@]}" bash -se -- "$rust" >&2 <<'INSTALL'
set -eu
sudo apt-get -o Acquire::ForceIPv4=true -o Acquire::Languages=none -o Acquire::Retries=3 update -qq
sudo DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
    make gcc g++ libc6-dev pkg-config unzip
sudo apt-get clean

jdk=https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13.1%2B2
curl -fsSL --retry 3 "$jdk/OpenJDK21U-jdk_aarch64_linux_hotspot_21.0.13.1_2.tar.gz" -o jdk.tar.gz
echo '8c72816a6b308842d5ed1f13e5826b69c567da4784f7238d7e800efa71fe54b1  jdk.tar.gz' | sha256sum -c -
sudo mkdir -p /opt/temurin
sudo tar xzf jdk.tar.gz --strip-components=1 -C /opt/temurin
sudo ln -s /opt/temurin/bin/java /usr/local/bin/java
java -version

curl -fsSL --retry 3 https://static.rust-lang.org/rustup/archive/1.29.4/aarch64-unknown-linux-gnu/rustup-init \
    -o rustup-init
echo '62688ed6e38d7331725d3d7d6029811188350be85d74f07f6edf22929a8a9125  rustup-init' | sha256sum -c -
chmod +x rustup-init
./rustup-init -y --profile minimal --default-toolchain "$1" --no-modify-path
.cargo/bin/rustc --version
rm jdk.tar.gz rustup-init
sudo cloud-init clean --logs --machine-id
rm -f .ssh/authorized_keys
sudo rm -f /etc/ssh/ssh_host_*key*
sudo systemd-run --on-active=3s systemctl poweroff
INSTALL
    timeout 120 tail --pid="$vm" -f /dev/null
    wait "$vm"
    vm=
    qemu-img check -q "$work/disk.qcow2"
    mv -T "$work/disk.qcow2" "$builder"
    echo "$builder"
    exit 0
fi
if (( $# )); then
    printf -v command '%q ' "$@"
    connect+=("$command")
fi
"${connect[@]}" <&0 &
client=$!
wait "$client"
