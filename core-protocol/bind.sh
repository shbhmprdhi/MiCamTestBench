#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
export ANDROID_NDK_HOME="${ANDROID_HOME:?Set ANDROID_HOME}/ndk/28.2.13676358"
export GOBIN="$PWD/build/tools"
export PATH="$GOBIN:$PATH"
export GOFLAGS="-buildvcs=false"
mkdir -p build/native "$GOBIN"
go mod download all
go install -mod=mod golang.org/x/mobile/cmd/{gomobile,gobind}
# gomobile init would replace the pinned gobind with @latest.
mkdir -p "$(go env GOPATH)/pkg/gomobile"
gomobile bind -target=android/arm64 -androidapi 33 -o build/native/bridge.aar ./bridge
