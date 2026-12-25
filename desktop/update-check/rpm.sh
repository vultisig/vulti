#!/bin/sh
# The update again with the .rpm, on Fedora: 26.6's package with a vault in it,
# updated to this one, without the cases that cut the move short (the same code
# as in the .deb; each start is slow here with no system bus). As root, in a throwaway container with a JDK 17 on PATH,
# from the repository, after the drivers were built (desktop.yml):
#
#   sh desktop/update-check/rpm.sh OLD.rpm NEW.rpm
set -eu
old=$(realpath "$1") new=$(realpath "$2")
here=$(cd "$(dirname "$0")" && pwd)
drivers=${DRIVERS:-$here/build}
app=/opt/vulti/lib/app
work=$(mktemp -d)

dnf install -y -q python3 dbus-daemon gnome-keyring xorg-x11-server-Xvfb xorg-x11-xauth mesa-libEGL mesa-libGL
# As a desktop system has (packaging/linux/test-packages.sh).
mkdir -p /usr/share/applications /usr/share/desktop-directories

dnf install -y -q "$old"
cp -r "$app" "$work/old-app"
sh "$here/session.sh" make --app "$app" --driver "$drivers/old/libs/driver.jar" --work "$work/check"
rpm -U --oldpackage "$new"
sh "$here/session.sh" update --app "$app" --driver "$drivers/new/libs/driver.jar" \
    --old-app "$work/old-app" --old-driver "$drivers/old/libs/driver.jar" --work "$work/check" --launcher /opt/vulti/bin/Vulti \
    --only "the update" --only "the app itself"
