#!/usr/bin/env bash
# Build the tunnel as a C shared library for every desktop platform.
# The Go code is the Android plugin's tsnet/bridge.go (see go.mod replace).
#
# Cross C compiler: zig (ZIG=~/opt/zig/zig). macOS cannot be cross-built:
# tailscale's macOS code needs Apple's CoreFoundation/Security SDK, so the
# darwin targets are built only when this runs ON a Mac (native clang).
set -euo pipefail
cd "$(dirname "$0")"
export PATH=${GO_HOME:-$HOME/go-sdk}/bin:$PATH
ZIG=${ZIG:-$HOME/opt/zig/zig}
FLAGS=(-buildmode=c-shared -tags ts_omit_logtail -trimpath -ldflags=-s\ -w)

# out dir names = JNA's platform folder names (com.sun.jna.Platform).
build() { # dir goos goarch zig-target libname
    echo "== $1"
    mkdir -p "out/$1"
    if [ "$4" = native ]; then
        CGO_ENABLED=1 GOOS=$2 GOARCH=$3 go build "${FLAGS[@]}" -o "out/$1/$5" .
    else
        CGO_ENABLED=1 GOOS=$2 GOARCH=$3 CC="$ZIG cc -target $4" \
            CXX="$ZIG c++ -target $4" go build "${FLAGS[@]}" -o "out/$1/$5" .
    fi
    rm -f "out/$1"/*.h
}

if [ "$(uname)" = Darwin ]; then
    build darwin-aarch64 darwin arm64 native libtakonboard.dylib
    CC="clang -arch x86_64" build darwin-x86-64 darwin amd64 native libtakonboard.dylib
else
    build linux-x86-64 linux amd64 x86_64-linux-gnu.2.28 libtakonboard.so
    build linux-aarch64 linux arm64 aarch64-linux-gnu.2.28 libtakonboard.so
    build win32-x86-64 windows amd64 x86_64-windows-gnu takonboard.dll
fi
