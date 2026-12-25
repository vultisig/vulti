#!/bin/zsh
# Retakes the iPhone and Mac screenshots for the site (site/img) and the
# App Store (docs/store/assets/app-store/6.9) from a throwaway capture app,
# "VultiShot": a copy of apple/ patched by patch.py to use software keys and
# a temporary store, fill a demo vault ("atlas", alex@morgan.example) and
# step through the screens itself. Nothing touches a real vault or the
# installed Vulti apps (other bundle ids: com.vulti.shotdemo[.phone]).
#
#   zsh scripts/shots/take.sh            (from the repo root)
#   APPSTORE_ONLY=1 zsh scripts/shots/take.sh   (the iPhone run and the App
#                                        Store set alone; site/img is left as it is)
#
# Needs bindings/ios (scripts/build-ios.sh, scripts/build-vulti-net.sh apple,
# CTailcat.xcframework) and xcodegen. When the app code moves, an anchor in
# patch.py can stop matching: the assert names the file and the text.
set -eu
root=$PWD
work=${TMPDIR:-/tmp}/vulti-shots-$$
mkdir -p $work/bindings
rsync -a --exclude build --exclude 'build-*' apple $work/
cp -R i18n $work/
cp -R bindings/ios bindings/swift $work/bindings/
cd $work/apple
python3 $root/scripts/shots/patch.py
# The home shows the version: the apps' own (project.yml is still apple/'s here).
v=$(sed -n 's/^ *MARKETING_VERSION: "\(.*\)"$/\1/p' project.yml | head -1)
b=$(sed -n 's/^ *CURRENT_PROJECT_VERSION: "\(.*\)"$/\1/p' project.yml | head -1)
sed -e "s/\"VERSION\"/\"$v\"/" -e "s/\"BUILD\"/\"$b\"/" $root/scripts/shots/project.yml > shots.yml
mv shots.yml project.yml
xcodegen generate >/dev/null
schemes=(VultiShotPhone VultiShot)
[ -n "${APPSTORE_ONLY:-}" ] && schemes=(VultiShotPhone)
for scheme in $schemes; do
  dest=(); [ $scheme = VultiShotPhone ] && dest=(-destination "generic/platform=iOS Simulator")
  xcodebuild -project VultiShot.xcodeproj -scheme $scheme $dest -configuration Debug \
    -derivedDataPath build CODE_SIGNING_ALLOWED=NO ARCHS=arm64 build -quiet
done

# iPhone: 18 Pro Max captures at 1320 x 2868, the App Store's 6.9" size.
# Name the plain runtime: the newest-runtime guess picks an incompatible one.
U=$(xcrun simctl create "Vulti Shots" "iPhone 18 Pro Max" com.apple.CoreSimulator.SimRuntime.iOS-27-2)
xcrun simctl boot $U; xcrun simctl bootstatus $U -b >/dev/null
xcrun simctl status_bar $U override --time "9:41" --batteryState charged --batteryLevel 100 --cellularBars 4 --wifiBars 3
xcrun simctl install $U build/Build/Products/Debug-iphonesimulator/VultiPhone.app
mkdir -p $work/run/iosctl $work/run/ios
cd $work/run
SIMCTL_CHILD_VULTI_SHOTS=$PWD/iosctl xcrun simctl launch $U com.vulti.shotdemo.phone
sh $root/scripts/shots/loop.sh $U
xcrun simctl shutdown $U; xcrun simctl delete $U
[ -e iosctl/go-vault-name ] || { echo "the iPhone run stopped early: see $work/run/iosctl" >&2; exit 1; }

if [ -z "${APPSTORE_ONLY:-}" ]; then
# Mac: the app grabs its own 520 x 720 pt window at 2x (1040 x 1440).
mkdir -p $work/mac
VULTI_SHOTS=$work/mac $work/apple/build/Build/Products/Debug/Vulti.app/Contents/MacOS/Vulti >$work/mac/log 2>&1 || true
[ -e $work/mac/vault-name-dark-win0.png ] || { grep -E "blank|failed" $work/mac/log >&2; echo "the Mac run stopped early: see $work/mac/log" >&2; exit 1; }

cd $root
# Canonical names for flows/parity.py (locked-home, vault-list, login-detail, settings).
for m in light dark; do
  cp $work/run/ios/locked-$m.png $work/run/ios/locked-home-$m.png
  cp $work/run/ios/list-$m.png $work/run/ios/vault-list-$m.png
  cp $work/run/ios/detail-$m.png $work/run/ios/login-detail-$m.png
  # settings-$m.png already has its canonical name.
  cp $work/mac/locked-$m-win0.png $work/mac/locked-home-$m.png 2>/dev/null || true
  cp $work/mac/list-$m-win0.png $work/mac/vault-list-$m.png
  cp $work/mac/detail-$m-win0.png $work/mac/login-detail-$m.png 2>/dev/null || true
  cp $work/mac/settings-$m-win0.png $work/mac/settings-$m.png 2>/dev/null || true
done
# Site: iPhone at 690 x 1500, Mac as captured.
for p in "list vault" "detail login" "locked locked" "settings settings" "vault-name unlock" \
         "files files" "health health" "card card" "code code" \
         "key-made key" "key-picture keypick"; do
  set -- ${=p}
  for m in light dark; do sips -z 1500 690 $work/run/ios/$1-$m.png --out site/img/ios-$2-$m.png >/dev/null; done
done
for m in light dark; do
  cp $work/mac/list-$m-win0.png site/img/vault-$m.png
  cp $work/mac/setup-qr-$m-win0.png site/img/setup-$m.png
done
# The link preview shows the new locked home and list.
swift scripts/shots/render-html.swift scripts/og-image.html site/og.png 1200 630
fi

# App Store, in listing order. 6.3 is the size App Store Connect requires
# (1206 x 2622); 6.9 is the captures as they are.
cd $root
A=docs/store/assets/app-store/6.9
B=docs/store/assets/app-store/6.3
mkdir -p $A/light $A/dark $B/light $B/dark
i=1
for n in locked list detail code setup-qr health files card; do
  f=$(printf %02d $i)-$n.png
  for m in light dark; do
    cp $work/run/ios/$n-$m.png $A/$m/$f
    sips -z 2622 1206 $work/run/ios/$n-$m.png --out $B/$m/$f >/dev/null
  done
  i=$((i+1))
done
defaults delete com.vulti.shotdemo 2>/dev/null || true
echo "done; raw captures in $work"
