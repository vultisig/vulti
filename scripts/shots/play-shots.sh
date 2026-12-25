#!/bin/zsh
# Play phone screenshots (1080 x 1920) from the raw emulator captures in
# docs/store/assets/play/raw: a caption over each. Light and dark sets.
#   zsh scripts/shots/play-shots.sh      (from the repo root)
set -eu
root=$PWD
raw=$root/docs/store/assets/play/raw
tmp=${TMPDIR:-/tmp}/vulti-play-$$; mkdir -p $tmp
shots=(
  "get|Look up a login while locked"
  "list|No master password. No Vulti account."
  "detail|Logins with their 2FA codes"
  "keypick|Hide your spare key in a picture"
  "health|Find reused and weak passwords"
  "files|Keep files in the vault too"
)
i=1
for s in $shots; do
  name=${s%%|*}; caption=${s#*|}
  for m in light dark; do
    mkdir -p $root/docs/store/assets/play/phone/$m
    sed -e "s|CAPTION|$caption|" -e "s|SHOT|$raw/$name-$m.png|" -e "s|MODE|$m|" \
      $root/scripts/shots/play-shot.html > $tmp/$name-$m.html
    swift $root/scripts/shots/render-html.swift $tmp/$name-$m.html \
      $root/docs/store/assets/play/phone/$m/$(printf %02d $i)-$name.png 1080 1920
  done
  i=$((i+1))
done
rm -rf $tmp
# Play's banner shows two of the same captures.
swift $root/scripts/shots/render-html.swift $root/scripts/shots/feature-graphic.html \
  $root/docs/store/assets/play/feature-graphic.png 1024 500
