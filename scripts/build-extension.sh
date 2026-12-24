#!/bin/sh
# Builds the Vulti browser extension for Chromium browsers and for Firefox
# from the one source tree in extension/. Usage:
#   scripts/build-extension.sh [out-dir]        (default: target/extension)
# Writes:
#   <out>/chromium/                 unpacked, = extension/ (Load unpacked)
#   <out>/vulti-chromium-<ver>.zip  for the Chrome Web Store and Edge Add-ons:
#                                   as chromium/ but without "key" (a store
#                                   assigns its own id and refuses the field)
#   <out>/firefox/                  unpacked (about:debugging, Load Temporary Add-on)
#   <out>/vulti-firefox-<ver>.xpi   unsigned; addons.mozilla.org signs it
#
# The Firefox manifest differs from extension/manifest.json only in:
#   - no "key" (Chromium's; it fixes the Chrome id lpoabbcehnneneflmhfkmfahdhieedgm)
#   - background.scripts instead of background.service_worker (Firefox MV3
#     has no service workers; it runs background.js as an event page)
#   - browser_specific_settings.gecko: the id the desktop and Mac apps allow
#     in Firefox's host manifest (allowed_extensions), FIREFOX_ID below; the
#     minimum version; and data_collection_permissions (AMO requires it for
#     new add-ons; "none": nothing leaves the computer, logins go only to the
#     local Vulti app).
# The scripts use chrome.* only, which Firefox provides too (with promises).
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
src="$root/extension"
out="${1:-$root/target/extension}"
case "$out" in /*) ;; *) out="$(pwd)/$out" ;; esac

# Must match NativeHost.FIREFOX_EXTENSION_ID (desktop) and BrowserService.firefoxExtensionId (Mac).
FIREFOX_ID="vulti@vulti.app"
# 128 (ESR): host permissions granted at install (127+), storage.session,
# scripting.executeScript with func/args, action.openPopup.
FIREFOX_MIN="128.0"

files="manifest.json background.js content.js popup.html popup.js icons/icon-16.png icons/icon-32.png icons/icon-48.png icons/icon-128.png"
# The languages: made by scripts/i18n.py from i18n/ (which fails here if one is behind).
python3 "$root/scripts/i18n.py" check
for d in "$src"/_locales/*/; do files="$files _locales/$(basename "$d")/messages.json"; done

rm -rf "$out/chromium" "$out/firefox"
mkdir -p "$out/chromium/icons" "$out/firefox/icons"
for f in $files; do
  mkdir -p "$(dirname "$out/chromium/$f")" "$(dirname "$out/firefox/$f")"
  cp "$src/$f" "$out/chromium/$f"
  [ "$f" = manifest.json ] || cp "$src/$f" "$out/firefox/$f"
done

python3 -I - "$src/manifest.json" "$out/firefox/manifest.json" "$FIREFOX_ID" "$FIREFOX_MIN" <<'PY'
import json, sys
src, dst, gecko_id, min_version = sys.argv[1:5]
with open(src, encoding="utf-8") as f:
    m = json.load(f)
assert m["manifest_version"] == 3
assert m["background"] == {"service_worker": "background.js"}, m["background"]
m.pop("key")
m["background"] = {"scripts": ["background.js"]}
m["browser_specific_settings"] = {
    "gecko": {
        "id": gecko_id,
        "strict_min_version": min_version,
        "data_collection_permissions": {"required": ["none"]},
    }
}
with open(dst, "w", encoding="utf-8") as f:
    json.dump(m, f, indent=2, ensure_ascii=False)
    f.write("\n")
PY

version=$(python3 -I -c 'import json,sys; print(json.load(open(sys.argv[1]))["version"])' "$src/manifest.json")
rm -f "$out/vulti-chromium-$version.zip" "$out/vulti-firefox-$version.xpi"
# -X: no extra file attributes; files at the archive root, as both stores expect.
store=$(mktemp -d)
mkdir -p "$store/icons"
for f in $files; do mkdir -p "$(dirname "$store/$f")"; cp "$out/chromium/$f" "$store/$f"; done
python3 -I - "$src/manifest.json" "$store/manifest.json" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as f:
    m = json.load(f)
m.pop("key")
with open(sys.argv[2], "w", encoding="utf-8") as f:
    json.dump(m, f, indent=2, ensure_ascii=False)
    f.write("\n")
PY
(cd "$store" && zip -qX -r "$out/vulti-chromium-$version.zip" $files)
rm -rf "$store"
(cd "$out/firefox" && zip -qX -r "$out/vulti-firefox-$version.xpi" $files)
echo "Built $out/vulti-chromium-$version.zip and $out/vulti-firefox-$version.xpi"
