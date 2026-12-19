#!/bin/zsh
# Retakes the iPhone and Mac screenshots for the site (site/img) and the
# App Store (docs/store/assets/app-store/6.9) from a throwaway capture app,
# "VultiShot": a copy of apple/ patched by patch.py to use software keys and
# a temporary store, fill a demo vault ("atlas", alex@morgan.example) and
# step through the screens itself. Nothing touches a real vault or the
# installed Vulti apps (other bundle ids: com.vulti.shotdemo[.phone]).
#
#   zsh scripts/shots/take.sh            (from the repo root)
#
# Needs bindings/ios (scripts/build-ios.sh, scripts/build-vulti-net.sh apple,
# CTailcat.xcframework) and xcodegen. When the app code moves, an anchor in
# patch.py can stop matching: the assert names the file and the text.
set -eu
root=$PWD
work=${TMPDIR:-/tmp}/vulti-shots-$$
mkdir -p $work/bindings
rsync -a --exclude build --exclude 'build-*' apple $work/
cp -R bindings/ios bindings/swift $work/bindings/
cd $work/apple
python3 $root/scripts/shots/patch.py
cp $root/scripts/shots/project.yml .
xcodegen generate >/dev/null
for scheme in VultiShotPhone VultiShot; do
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

# Mac: the app grabs its own 520 x 720 pt window at 2x (1040 x 1440).
mkdir -p $work/mac
VULTI_SHOTS=$work/mac $work/apple/build/Build/Products/Debug/Vulti.app/Contents/MacOS/Vulti >/dev/null 2>&1 || true

cd $root
# Site: iPhone at 690 x 1500, Mac as captured. ios-key / ios-keypick are not
# in this run (see README).
for p in "list vault" "detail login" "locked locked" "settings settings" "vault-name unlock" \
         "files files" "health health" "card card" "code code"; do
  set -- ${=p}
  for m in light dark; do sips -z 1500 690 $work/run/ios/$1-$m.png --out site/img/ios-$2-$m.png >/dev/null; done
done
for m in light dark; do
  cp $work/mac/list-$m-win0.png site/img/vault-$m.png
  cp $work/mac/setup-qr-$m-win0.png site/img/setup-$m.png
done
# App Store, in listing order.
A=docs/store/assets/app-store/6.9
mkdir -p $A/light $A/dark
i=1
for n in locked list detail code setup-qr health files card; do
  for m in light dark; do cp $work/run/ios/$n-$m.png $A/$m/$(printf %02d $i)-$n.png; done
  i=$((i+1))
done
defaults delete com.vulti.shotdemo 2>/dev/null || true
echo "done; raw captures in $work"
