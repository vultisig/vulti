#!/bin/sh
# Fetches the Java that CI builds with, and that the installers and vulti-agent
# carry: one Temurin release, by its SHA-256, so nothing else can take its place
# (not a newer release, not a file swapped after this was written).
#
#   scripts/ci-java.sh fetch <dir>     this system's archive into <dir>; its path goes to $GITHUB_OUTPUT as file=
#   scripts/ci-java.sh packed <dir>    every Java packed under <dir> is of the version in $JAVA_HOME
#
# desktop.yml hands the file to actions/setup-java (distribution: jdkfile), which
# then asks no service which Java to use. `packed` is for the runners' own Javas:
# Gradle could pick one of those instead.
#
# To move to a newer Java: download the five files and their .sig, check them
#   gpg --verify <archive>.sig <archive>
# against Adoptium's key, 3B04 D753 C905 0D9A 5D34 3F39 843C 48A5 65F8 F04B,
# fetched from a keyserver and not from Adoptium, and put their sums here.
# These were checked that way on 24 December 2026; the signatures are from
# 17 and 18 November 2026.
set -eu
if [ "$1" = packed ]; then
  want=$(grep '^JAVA_VERSION=' "$JAVA_HOME/release" | tr -d '\r')
  found=$(find "$2" -type f -name release)
  [ -n "$found" ] || { echo "no Java packed under $2" >&2; exit 1; }
  echo "$found" | while IFS= read -r f; do
    has=$(grep '^JAVA_VERSION=' "$f" | tr -d '\r')
    [ "$has" = "$want" ] || { echo "$f has $has, not $want" >&2; exit 1; }
    echo "$f: $has"
  done
  exit
fi
tag=jdk-17.0.21.1%2B2
v=17.0.21.1_2
case "$(uname -s)-$(uname -m)" in
  Linux-x86_64)   f=x64_linux_hotspot_$v.tar.gz     sum=0b0ac5eab6db6abaec68c9913bcddb31321e5da411c45073d520d9c125e6f7b4 ;;
  Linux-aarch64)  f=aarch64_linux_hotspot_$v.tar.gz sum=1d808f4b558e9de63d8ba3ead21ffc8b9de204894eff3c19d52c1480aa17cc58 ;;
  Darwin-x86_64)  f=x64_mac_hotspot_$v.tar.gz       sum=63a1469b52a8063a9f70e539f815093f3a33ef71e6f901b5f43545dbe4e72858 ;;
  Darwin-arm64)   f=aarch64_mac_hotspot_$v.tar.gz   sum=2a88ccb044a8fb00957be93245da6357c11b55717511509d147cbcc5d93b2109 ;;
  MINGW*-x86_64 | MSYS*-x86_64) f=x64_windows_hotspot_$v.zip sum=eafba0944f777abdc74d5aad16049c9b5a1275b6ce99e2939ba9f7f3e6f08c87 ;;
  *) echo "no Java listed for $(uname -s) $(uname -m)" >&2; exit 1 ;;
esac
out=$2/OpenJDK17U-jdk_$f
curl -fsSL --retry 5 --retry-all-errors -o "$out" \
  "https://github.com/adoptium/temurin17-binaries/releases/download/$tag/OpenJDK17U-jdk_$f"
if command -v sha256sum >/dev/null; then got=$(sha256sum < "$out"); else got=$(shasum -a 256 < "$out"); fi
if [ "${got%% *}" != "$sum" ]; then
  rm -f "$out"
  echo "OpenJDK17U-jdk_$f is not the file that was checked: ${got%% *}, not $sum" >&2
  exit 1
fi
echo "OpenJDK17U-jdk_$f: $sum"
if [ -n "${GITHUB_OUTPUT:-}" ]; then echo "file=$out" >> "$GITHUB_OUTPUT"; fi
