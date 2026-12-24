#!/bin/sh
# Installs, reinstalls (the upgrade path) and removes a built package, and
# checks what postinst and postrm did (PLATFORM-TESTING.md L0, steps 1-3 and
# 5). As root, on a throwaway system: CI runs it for the .deb on the Ubuntu
# runner and for the .rpm in a Fedora container.
#
#   sh test-packages.sh deb /abs/path/vulti_1.0.0-1_amd64.deb
#   sh test-packages.sh rpm /abs/path/vulti-1.0.0-1.x86_64.rpm
set -eu

kind=$1 pkg=$2
case "$pkg" in /*) ;; *) pkg="$PWD/$pkg" ;; esac

# A desktop system has a system menu folder; a CI runner image may not
# (ubuntu-24.04-arm), and jpackage's postinst then fails in
# xdg-desktop-menu ("No writable system menu directory found").
mkdir -p /usr/share/applications /usr/share/desktop-directories

fail() { echo "test-packages.sh: FAIL: $*" >&2; exit 1; }
step() { echo "test-packages.sh: $*"; }

files="/usr/share/polkit-1/actions/org.vulti.desktop.policy
/usr/share/applications/vulti.desktop
/usr/share/icons/hicolor/512x512/apps/vulti.png
/usr/lib/systemd/user/vulti-remind.service
/usr/lib/systemd/user/vulti-remind.timer"

installed() {
    [ -x /opt/vulti/bin/Vulti ] || fail "/opt/vulti/bin/Vulti missing (vulti.desktop's Exec)"
    # Browsers start it as the user, straight from here.
    [ -x /opt/vulti/lib/app/resources/vulti-relay ] || fail "vulti-relay is missing or not executable after $1"
    [ ! -L /var/lib/vulti/shared ] && [ -d /var/lib/vulti/shared ] || fail "/var/lib/vulti/shared missing"
    got=$(stat -c '%a %U %G' /var/lib/vulti/shared)
    [ "$got" = "1777 root root" ] || fail "/var/lib/vulti/shared is $got, not 1777 root root"
    for f in $files; do [ -f "$f" ] || fail "$f missing after $1"; done
    if command -v systemctl >/dev/null 2>&1; then
        [ -L /etc/systemd/user/timers.target.wants/vulti-remind.timer ] || fail "vulti-remind.timer not enabled for users after $1"
    fi
    step "ok after $1"
}

removed() {
    [ ! -e /opt/vulti ] || fail "/opt/vulti left after $1"
    for f in $files; do [ ! -e "$f" ] || fail "$f left after $1"; done
    [ ! -e /etc/systemd/user/timers.target.wants/vulti-remind.timer ] || fail "vulti-remind.timer still enabled after $1"
    step "ok after $1"
}

case "$kind" in
    deb)
        export DEBIAN_FRONTEND=noninteractive
        apt-get install -y "$pkg"
        installed install
        # The same version again: postrm upgrade, then postinst configure.
        dpkg -i "$pkg"
        installed reinstall
        apt-get remove -y vulti
        removed remove
        [ -d /var/lib/vulti/shared ] || fail "remove deleted /var/lib/vulti/shared (only purge may)"
        apt-get purge -y vulti
        [ ! -e /var/lib/vulti ] || fail "/var/lib/vulti left after purge"
        step "ok after purge"
        ;;
    rpm)
        dnf install -y "$pkg"
        installed install
        # The same version again: the new %post with 2, the old %postun with 1.
        rpm -Uvh --replacepkgs "$pkg"
        installed reinstall
        rpm -e vulti
        removed erase
        [ -d /var/lib/vulti/shared ] || fail "erase deleted /var/lib/vulti/shared"
        ;;
    *) fail "usage: test-packages.sh deb|rpm <package>" ;;
esac
step "all good ($kind)"
