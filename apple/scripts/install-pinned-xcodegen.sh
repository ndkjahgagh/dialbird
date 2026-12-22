#!/bin/bash
set -euo pipefail
version=2.49.1
# https://github.com/yonaskolb/XcodeGen/releases/expanded_assets/2.49.1
sha=85a9fc411a8d0c1679093b9cd56f6cc4d6b360758eb8a0819cc730e10730f63b
dir="$(mktemp -d "$RUNNER_TEMP/xcodegen.XXXXXXXX")"
curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
  --max-time 180 --output "$dir/xcodegen.zip" \
  "https://github.com/yonaskolb/XcodeGen/releases/download/$version/xcodegen.zip"
printf '%s  %s\n' "$sha" "$dir/xcodegen.zip" | shasum -a 256 -c -
unzip -q "$dir/xcodegen.zip" -d "$dir"
exe="$(find "$dir" -type f -name xcodegen -print -quit)"
test -x "$exe"
"$exe" --help >/dev/null
dirname "$exe" >> "$GITHUB_PATH"
