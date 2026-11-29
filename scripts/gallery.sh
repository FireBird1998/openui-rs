#!/usr/bin/env bash
# Builds and opens the component gallery, the Mac app in tools/gallery/ that
# shows each component the Intelligent UI library draws: the core's Swift
# binding (scripts/swift-binding.sh), then the Swift package. Needs Xcode.
#
#   scripts/gallery.sh [rust|build|open|run|test] [--release]
#
#   rust   the binding library and its Swift bindings only
#   build  rust, then the app, wrapped as target/gallery/<config>/Gallery.app
#   open   build, then open the app (the default)
#   run    build, then run the app with its log in this terminal
#   test   rust, then the gallery's Swift tests (headless)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
export PATH="$HOME/.cargo/bin:$PATH"

command="open"
profile="debug"
for arg in "$@"; do
  case "$arg" in
    rust|build|open|run|test) command="$arg" ;;
    --release) profile="release" ;;
    *) echo "usage: scripts/gallery.sh [rust|build|open|run|test] [--release]" >&2; exit 2 ;;
  esac
done

rust() {
  if [[ "$profile" == "release" ]]; then
    scripts/swift-binding.sh --release
  else
    scripts/swift-binding.sh
  fi
}

# The Swift package builds a bare executable; a bundle around it gives the
# app its name, its Dock icon and its App Transport Security setting, which
# lets the image examples load from the gallery's own server on 127.0.0.1.
app() {
  swift build --package-path tools/gallery -c "$profile"
  local bin app="target/gallery/$profile/Gallery.app"
  bin="$(swift build --package-path tools/gallery -c "$profile" --show-bin-path)/Gallery"
  rm -rf "$app"
  mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources"
  cp tools/gallery/App/Info.plist "$app/Contents/"
  cp "$bin" "$app/Contents/MacOS/Gallery"
  # The library's Lucide artwork and the gallery's examples.
  for bundle in "$(dirname "$bin")"/*.bundle; do
    cp -R "$bundle" "$app/Contents/Resources/"
  done
  codesign --force --sign - "$app" 2>/dev/null
  echo "$app"
}

rust
case "$command" in
  rust) ;;
  build) app ;;
  open) open "$(app | tail -1)" ;;
  run) "$(app | tail -1)/Contents/MacOS/Gallery" ;;
  test) swift test --package-path tools/gallery ;;
esac
