#!/usr/bin/env bash
# Builds the chat app, the sandboxed Mac app in tools/chat/. It draws with
# upstream's Swift OpenUI runtime and Intelligent UI library, which SwiftPM
# fetches from thesysdev/openui (tools/chat/Package.swift; OPENUI_CHECKOUT
# names a local checkout instead), so it needs no Rust: the core's binding
# is not built. Needs Xcode 27 (Swift 6.4, which swift-lang requires).
#
#   scripts/chat.sh [build|run|test] [--release]
#
#   build  the app, wrapped and signed as <app dir>/<config>/Chat.app (the default)
#   run    build, then open the app
#   test   the chat app's Swift tests
#
# CHAT_BUILD_DIR sets SwiftPM's scratch path (default: tools/chat/.build) and
# CHAT_APP_DIR where Chat.app goes (default: target/chat), so a build can stay
# outside the repository.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

command="build"
profile="debug"
for arg in "$@"; do
  case "$arg" in
    build|run|test) command="$arg" ;;
    --release) profile="release" ;;
    *) echo "usage: scripts/chat.sh [build|run|test] [--release]" >&2; exit 2 ;;
  esac
done

swiftpm=(--package-path tools/chat)
if [[ -n "${CHAT_BUILD_DIR:-}" ]]; then swiftpm+=(--scratch-path "$CHAT_BUILD_DIR"); fi
app_dir="${CHAT_APP_DIR:-target/chat}"

# The Swift package builds a bare executable; the bundle around it gives the
# app its identity (its Keychain item and sandbox container follow the
# bundle identifier), keyboard focus, and the sandbox entitlements. The
# packages' resource bundles go in Contents/Resources, where each
# `Bundle.module` looks first (Bundle.main.resourceURL). It is signed ad
# hoc, for this Mac only: no paid developer account, no Keychain access
# group, no associated domains.
app() {
  swift build "${swiftpm[@]}" -c "$profile"
  local bin app="$app_dir/$profile/Chat.app"
  bin="$(swift build "${swiftpm[@]}" -c "$profile" --show-bin-path)/Chat"
  rm -rf "$app"
  mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources"
  cp tools/chat/App/Info.plist "$app/Contents/"
  cp "$bin" "$app/Contents/MacOS/Chat"
  # The Intelligent UI bundle is named after its package, as Package.swift
  # names it: `openui` by URL, or the folder OPENUI_CHECKOUT names.
  local package="openui"
  if [[ -n "${OPENUI_CHECKOUT:-}" ]]; then
    package="$(basename "$(cd "tools/chat" && cd "$OPENUI_CHECKOUT" && pwd)" | tr '[:upper:]' '[:lower:]')"
  fi
  local bundles=("$(dirname "$bin")/Chat_ChatKit.bundle" "$(dirname "$bin")/${package}_OpenUIIntelligentUI.bundle")
  cp -R "${bundles[@]}" "$app/Contents/Resources/"
  codesign --force --sign - --entitlements tools/chat/App/Chat.entitlements "$app"
  echo "$app"
}

case "$command" in
  build) app ;;
  run) open "$(app | tail -1)" ;;
  test) swift test "${swiftpm[@]}" ;;
esac
