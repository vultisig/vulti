#!/bin/sh
set -eu
cd "$(dirname "$0")"
mkdir -p .blood
blood build hero -o "$PWD/.blood/hero"
blood build landing --target wasm32-unknown-unknown --emit cdylib --release --opt z -o "$PWD/../site/landing.wasm"
.blood/hero > .blood/hero.html
node render.mjs
