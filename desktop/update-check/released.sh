#!/bin/sh
# An installer of a released version, checked against the SHA-256 it had when
# it was released:
#
#   sh desktop/update-check/released.sh 26.6 vulti-linux-x64.deb OUT
#
# Another version to update from needs its lines here.
set -eu
sum=$(awk -v f="$1/$2" '$2 == f { print $1 }' <<'EOF'
275da3ffe005ad2b43fdec4c986c5b6c4218d8bfbbe23907b725acb5ddd3ca28  26.6/vulti-linux-x64.deb
9d3d9d2a62b9b96ee1f020469eeb3d21a48e3394892e7ecb95e0bfa9de993638  26.6/vulti-linux-x64.rpm
bbd41574cd64636934e2c82c074b5f2748f9e6c46f4d5119fa947c42f6286127  26.6/vulti-windows-x64.msi
d8d99fcc9b1fc24c217ab5f1a41d8bc3068b9ac73a5a1c13e9268552884e91b3  26.7/vulti-linux-x64.deb
49d4e18a67136cb879ccca9da204f621809dd2e15eb712de471354765fe5aacf  26.7/vulti-linux-x64.rpm
757fcc1c0144a3b88c05533e60f6b4510579fd8810f3d91031164e4e8d7f1c96  26.7/vulti-windows-x64.msi
63dcaa09569e604835584847bd3c9a0bd26dc3340bc424ff53ba0cabaa99e604  26.8/vulti-linux-x64.deb
4a5e21ccebb1ab3a8ea6ab876699d0c9b5a43fe36b42498195e415992da95989  26.8/vulti-linux-x64.rpm
5cce3b334db02be692a5f05c1266aeaeb62b87a32d736ce7b1be70b1fbb8a9b9  26.8/vulti-windows-x64.msi
7a8ddb4c45f16047ffdb4b46862ed16c2d9a943947d1d7bf00f9860c58404daa  26.9/vulti-linux-x64.deb
b9ebfbab0ae27eadfeb7b60212a1b060d2e180a47ea0f230eb6eb5c25534a8dd  26.9/vulti-linux-x64.rpm
6e35ca520e513ce1469a5650713ec10b60a2ab012a8452b84240484057d49400  26.9/vulti-windows-x64.msi
EOF
)
[ -n "$sum" ] || { echo "no SHA-256 here for $1/$2" >&2; exit 1; }
curl -fsSL --retry 5 -o "$3" "https://github.com/${GITHUB_REPOSITORY:-vultisig/vulti}/releases/download/v$1/$2"
echo "$sum  $3" | sha256sum -c -
