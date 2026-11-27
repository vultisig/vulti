#!/bin/sh
# Registers the DEV native messaging host with Chrome so the unpacked
# extension can talk to it. Usage:
#   scripts/install-dev-host.sh <chrome-extension-id>
# The id is shown on chrome://extensions after "Load unpacked" → extension/.
set -eu
[ $# -eq 1 ] || { echo "usage: $0 <chrome-extension-id>" >&2; exit 1; }
root=$(cd "$(dirname "$0")/.." && pwd)
. "$HOME/.cargo/env"
(cd "$root" && cargo build --release -p vulti-host)
dir="$HOME/Library/Application Support/Google/Chrome/NativeMessagingHosts"
mkdir -p "$dir"
cat > "$dir/com.vulti.host.json" <<JSON
{
  "name": "com.vulti.host",
  "description": "Vulti development host",
  "path": "$root/target/release/vulti-host",
  "type": "stdio",
  "allowed_origins": ["chrome-extension://$1/"]
}
JSON
echo "Installed $dir/com.vulti.host.json"
