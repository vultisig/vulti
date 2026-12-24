#!/bin/zsh
# Apple Watch screenshots for the App Store: the watch app's own screens with
# demo state, from a throwaway copy in a simulator this script makes and
# deletes. The real app and the paired watch simulators are not touched.
#
#   zsh scripts/shots/watch.sh          (from the repo root)
#
# Needs bindings/ios (scripts/build-ios.sh) and xcodegen.
set -e
root=$PWD
work=$(mktemp -d "${TMPDIR:-/tmp}/vulti-watch-shots.XXXXXX")
mkdir -p $work/bindings $work/out
rsync -a --exclude build --exclude 'build-*' apple $work/
cp -R i18n $work/
cp -R bindings/ios bindings/swift $work/bindings/
cd $work/apple
python3 - <<'PY'
p='Watch/WatchModel.swift'; s=open(p).read()
def r(a,b):
    global s
    assert a in s, a
    s=s.replace(a,b,1)
r("    init() {\n", """    private let demo = ProcessInfo.processInfo.environment["VULTI_SHOT"]
    init() {
        if let demo {
            let phone = "iPhone"
            if demo != "add" { helps = [Helps(vaultKey: Data([1]), phone: phone)]; connected = true }
            switch demo {
            case "ask": joining = .ask(phone: phone)
            case "unlocked": helped = "Unlocked"
            case "code": helped = "Code sent"
            default: break
            }
            return
        }
""")
r("    func phase(_ p: ScenePhase) {\n","    func phase(_ p: ScenePhase) {\n        if demo != nil { return }\n")
open(p,'w').write(s)
import re
y=open('project.yml').read()
m=re.search(r'(?ms)^  VultiWatch:\n    type: application.*?(?=^  (?:#|\w))',y)
t=m[0].replace('org.vulti.app.watch','com.vulti.shotdemo.watch').replace('WKCompanionAppBundleIdentifier: org.vulti.app\n','WKWatchOnly: true\n')
ver=lambda k: re.search(k+r': "(.*?)"',y)[1]
open('watch-shots.yml','w').write('name: VultiWatchShot\noptions:\n  deploymentTarget:\n    watchOS: "26.0"\nsettings:\n  base:\n    SWIFT_VERSION: "5.0"\n    MARKETING_VERSION: "'+ver('MARKETING_VERSION')+'"\n    CURRENT_PROJECT_VERSION: "'+ver('CURRENT_PROJECT_VERSION')+'"\ntargets:\n'+t)
PY
xcodegen generate --spec watch-shots.yml >/dev/null
xcodebuild -project VultiWatchShot.xcodeproj -scheme VultiWatch -configuration Debug \
  -destination "generic/platform=watchOS Simulator" -derivedDataPath build \
  CODE_SIGNING_ALLOWED=NO ARCHS=arm64 build -quiet
type=$(xcrun simctl list devicetypes | grep 'Series 12 (46mm)' | sed 's/.*(\(com[^)]*\)).*/\1/')
runtime=$(xcrun simctl list runtimes | grep watchOS | tail -1 | sed 's/.* \(com.apple[^ ]*\).*/\1/')
U=$(xcrun simctl create vulti-watch-shots "$type" "$runtime")
trap 'xcrun simctl shutdown $U 2>/dev/null; xcrun simctl delete $U' EXIT
xcrun simctl bootstatus $U -b >/dev/null
xcrun simctl install $U build/Build/Products/Debug-watchsimulator/VultiWatch.app
i=1
A=$root/docs/store/assets/app-store/watch
mkdir -p $A
for n in ask ready unlocked code; do
  SIMCTL_CHILD_VULTI_SHOT=$n xcrun simctl launch --terminate-running-process $U com.vulti.shotdemo.watch >/dev/null
  sleep 6
  xcrun simctl io $U screenshot $A/$(printf %02d $i)-$n.png >/dev/null 2>&1
  i=$((i+1))
done
echo "done; working copy in $work"
