#!/bin/sh
# Registers the DEV native messaging host (crates/vulti-host) with Chrome on
# macOS so the unpacked extension can talk to it without the Mac app. Usage:
#   scripts/install-dev-host.sh [chrome-extension-id]
# The id defaults to the one fixed by the `key` in extension/manifest.json.
# The Mac app overwrites this registration with its own on launch.
set -eu
[ $# -le 1 ] || { echo "usage: $0 [chrome-extension-id]" >&2; exit 1; }
id="${1:-cdjidhmjomifpbpcpkfaafcplpjeffge}"
root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
. scripts/env.sh
export CARGO_TARGET_DIR="$root/target"
cargo build --release -p vulti-host
dir="$HOME/Library/Application Support/Google/Chrome/NativeMessagingHosts"
mkdir -p "$dir"
cat > "$dir/com.vulti.host.json" <<JSON
{
  "name": "com.vulti.host",
  "description": "Vulti development host",
  "path": "$root/target/release/vulti-host",
  "type": "stdio",
  "allowed_origins": ["chrome-extension://$id/"]
}
JSON
echo "Installed $dir/com.vulti.host.json"
