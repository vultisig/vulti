#!/bin/zsh
# Chrome Web Store screenshots (1280 x 800) and the small promo tile
# (440 x 280) and marquee (1400 x 560), into docs/store/assets/chrome-web-store. The popup is the
# real extension/popup.html and popup.js, given demo replies by stub.js.
#   zsh scripts/shots/chrome/chrome-shots.sh      (from the repo root)
set -eu
root=$PWD
out=$root/docs/store/assets/chrome-web-store
tmp=${TMPDIR:-/tmp}/vulti-cws-$$
mkdir -p $tmp/popup/icons $out
cp extension/popup.js $tmp/popup/
cp extension/icons/*.png $tmp/popup/icons/
cp scripts/shots/chrome/scene.js $tmp/popup/
# The popup stops at "Vulti was updated" unless the worker answers with its own API number.
api=$(sed -n 's/^const API = \([0-9][0-9]*\);.*/\1/p' extension/popup.js)
[ -n "$api" ] || { echo "no API number in extension/popup.js" >&2; exit 1; }
sed "s/POPUP_API/$api/" scripts/shots/chrome/stub.js > $tmp/popup/stub.js
grep -q "api: $api," $tmp/popup/stub.js || { echo "no POPUP_API in stub.js" >&2; exit 1; }
# The stand-in goes in before popup.js, the presses after it.
sed 's|<script src="popup.js"></script>|<script src="stub.js"></script><script src="popup.js"></script><script src="scene.js"></script>|' \
  extension/popup.html > $tmp/popup/popup.html
render() { swift $root/scripts/shots/render-html.swift "$1" "$2" "$3" "$4"; }
shots=(
  "home|github.com|250|Your logins, in any browser|Get fills the sign-in for this site after you approve in the Vulti app."
  "account|github.com|420|Password and 2FA code, filled|One approval fills the username, the password and the code."
  "list|amazon.com|250|Every account for the site|Pick one; Recent comes first."
  "search|github.com|215|Find any login|Search the vault from any page. Found logins are copied, never filled elsewhere."
)
i=1
for s in $shots; do
  IFS='|' read -r scene host h caption sub <<< "$s"
  sed -e "s|CAPTION|$caption|" -e "s|SUB|$sub|" -e "s|HOST|$host|" -e "s|SCENE|$scene|g" \
      -e "s|POPUP|$tmp/popup|g" -e "s|Hpx|${h}px|" $root/scripts/shots/chrome/shot.html > $tmp/$scene.html
  render $tmp/$scene.html $out/$(printf %02d $i)-$scene.png 1280 800
  i=$((i+1))
done
sed -e "s|LOGO|$root/site/logo.png|" $root/scripts/shots/chrome/tile.html > $tmp/tile.html
render $tmp/tile.html $out/promo-small-440x280.png 440 280
sed -e "s|LOGO|$root/site/logo.png|" -e "s|POPUP|$tmp/popup|" $root/scripts/shots/chrome/marquee.html > $tmp/marquee.html
render $tmp/marquee.html $out/promo-marquee-1400x560.png 1400 560
cp extension/icons/icon-128.png $out/icon-128.png
rm -rf $tmp
