#!/usr/bin/env bash
# Builds the small program with which the app updates a Codespace (see remote-helper/main.go).
# It uses GitHub CLI's own connection code at one pinned revision.
# Usage: ANDROID_HOME=... bash scripts/build-remote-helper.sh [--host FILE]
#   --host FILE  build only for this computer, for a test without a phone
set -euo pipefail
cd "$(dirname "$0")/.."

CLI_REF=9171e63e7e6028db976bd064d9f65ce62c93d2ff # v2.106.1
NDK_VERSION=28.2.13676358
export GOTOOLCHAIN=go1.27.4 GOFLAGS=-mod=readonly
source_dir="${G2RAY_REMOTE_WORK_DIR:-build/remote-helper}"
output=app/libs/remote
properties=app/libs/remote.properties

if [[ ! -d "$source_dir/.git" ]]; then
    mkdir -p "$source_dir"
    git -C "$source_dir" init --quiet
fi
if [[ "$(git -C "$source_dir" rev-parse --verify --quiet HEAD || true)" != "$CLI_REF" ]]; then
    git -C "$source_dir" fetch --quiet --depth 1 https://github.com/cli/cli.git "$CLI_REF"
fi
git -C "$source_dir" -c advice.detachedHead=false -c core.autocrlf=false checkout --quiet --force "$CLI_REF"
git -C "$source_dir" clean --quiet -ffdx
[[ "$(git -C "$source_dir" rev-parse HEAD)" == "$CLI_REF" ]]

rm -f "$source_dir"/internal/codespaces/api/*.go
cp scripts/remote-helper/api.go "$source_dir/internal/codespaces/api/api.go"
mkdir -p "$source_dir/cmd/g2ray-remote"
cp scripts/remote-helper/main.go "$source_dir/cmd/g2ray-remote/main.go"
# Five seconds are too short for the first contact over a slow mobile line.
invoker="$source_dir/internal/codespaces/rpc/invoker.go"
sed -i 's/ConnectionTimeout = 5 \* time.Second/ConnectionTimeout = 25 * time.Second/' "$invoker"
grep -q 'ConnectionTimeout = 25 \* time.Second' "$invoker"

flags=(-trimpath -buildvcs=false)
if [[ "${1:-}" == --host ]]; then
    target=$(realpath -m "${2:?file name missing}")
    (cd "$source_dir" && CGO_ENABLED=0 go build "${flags[@]}" -ldflags '-s -w' -o "$target" ./cmd/g2ray-remote)
    exit 0
fi

case "$(uname -s)" in
    Linux) host=linux-x86_64 suffix="" ;;
    Darwin) host=darwin-x86_64 suffix="" ;;
    *) host=windows-x86_64 suffix=.cmd ;;
esac
toolchain="${ANDROID_HOME:?ANDROID_HOME is not set}/ndk/$NDK_VERSION/toolchains/llvm/prebuilt/$host/bin"
[[ -d "$toolchain" ]] || { echo "Android NDK $NDK_VERSION is missing." >&2; exit 1; }
toolchain=$(cd "$toolchain" && (pwd -W 2>/dev/null || pwd))
{
    printf 'remote.cli.ref=%s\nremote.go=%s\n' "$CLI_REF" "$GOTOOLCHAIN"
    printf 'remote.main.sha256=%s\n' "$(sha256sum < scripts/remote-helper/main.go | cut -d' ' -f1)"
    printf 'remote.api.sha256=%s\n' "$(sha256sum < scripts/remote-helper/api.go | cut -d' ' -f1)"
} > "$properties.new"
while read -r abi arch triple; do
    mkdir -p "$output/$abi"
    # A system linker name (lib*.so) is what makes Android install the program with the app.
    target=$(realpath -m "$output/$abi/libg2ray_remote.so")
    (cd "$source_dir" && GOOS=android GOARCH="$arch" GOARM=7 CGO_ENABLED=1 CC="$toolchain/$triple-clang$suffix" \
        go build "${flags[@]}" -ldflags '-s -w -extldflags=-Wl,-z,max-page-size=16384' -o "$target" ./cmd/g2ray-remote)
    printf 'remote.%s.sha256=%s\n' "$abi" "$(sha256sum < "$target" | cut -d' ' -f1)" >> "$properties.new"
done <<'ABIS'
arm64-v8a arm64 aarch64-linux-android24
armeabi-v7a arm armv7a-linux-androideabi24
x86_64 amd64 x86_64-linux-android24
ABIS
mv "$properties.new" "$properties"
