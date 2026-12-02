#!/bin/sh
# Adds postinst and postrm (next to this script) to the Linux packages that
# jpackage built. Compose does not expose jpackage's resource folder (it
# passes its own, emptied on every run), so the built package is opened and
# rebuilt. build.gradle.kts runs this after packageDeb / packageRpm:
#
#   sh repack.sh deb <file.deb> <work dir>
#   sh repack.sh rpm <file.rpm> <work dir>
#
# The package is replaced in place. The work dir is emptied first.
#
# .deb: postinst / postrm are appended to jpackage's maintainer scripts of
#   the same name (dpkg-deb -R, then -b).
# .rpm: the package is rebuilt with rpmbuild from its own payload
#   (rpm2cpio) and its own metadata (rpm -qp), jpackage's scriptlets kept,
#   postinst appended to %post and postrm to %postun; then the rebuilt
#   package's files, modes, owners, links, dependencies and provides are
#   compared with the original's (file flags such as %doc included), and the
#   build fails on any difference.
#
# Each script runs in its own /bin/sh with the package manager's arguments
# (Debian: configure / remove / purge / upgrade ...; RPM: the count of
# installed instances after the operation, 1 on install, 2 on upgrade, 0 on
# erase), so its own `set -e` holds. Inlined into a jpackage script as
# `( ... ) || exit 1` it would not: POSIX shells ignore -e inside the left
# side of `||`.
set -eu

here=$(cd "$(dirname "$0")" && pwd)

die() { echo "repack.sh: $*" >&2; exit 1; }

# The text appended to a package script: $1 is postinst or postrm.
snippet() {
    script="$here/$1"
    [ -f "$script" ] || die "$script missing"
    eof="VULTI_$(echo "$1" | tr '[:lower:]' '[:upper:]')_EOF"
    grep -qx "$eof" "$script" && die "$script contains the line $eof"
    printf '\n# --- Vulti (desktop/packaging/linux/%s), in its own shell.\n' "$1"
    printf '/bin/sh -s -- "$@" <<'"'"'%s'"'"' || exit 1\n' "$eof"
    cat "$script"
    # The script may lack a final newline.
    [ -z "$(tail -c 1 "$script")" ] || echo
    printf '%s\n' "$eof"
}

# Stdin without a final `exit 0` (and the blank lines after it), so that what
# is appended after it runs.
drop_exit0() {
    awk '{ l[NR] = $0 }
         END {
             n = NR
             while (n > 0 && l[n] ~ /^[ \t]*$/) n--
             if (n > 0 && l[n] ~ /^[ \t]*exit 0[ \t]*;?[ \t]*$/) n--
             for (i = 1; i <= n; i++) print l[i]
         }'
}

repack_deb() {
    pkg=$1 work=$2
    dpkg-deb -R "$pkg" "$work/deb"
    for name in postinst postrm; do
        target="$work/deb/DEBIAN/$name"
        if [ -f "$target" ]; then
            drop_exit0 < "$target" > "$work/$name"
        else
            echo '#!/bin/sh' > "$work/$name"
        fi
        snippet "$name" >> "$work/$name"
        echo 'exit 0' >> "$work/$name"
        mv "$work/$name" "$target"
        chmod 0755 "$target"
    done
    dpkg-deb --root-owner-group -b "$work/deb" "$pkg" >/dev/null
    echo "repack.sh: $pkg now runs postinst and postrm"
}

# --- RPM

# rpm -qp with a query format.
q() { rpm -qp --nosignature --nodigest --qf "$1" "$rpm_in"; }

# The same for an array query: "(none)" lines dropped.
qa() { q "$1" | grep -vx '(none)' || true; }

# Stdin with every % doubled: rpmbuild expands macros in the spec, scriptlet
# bodies included.
esc() { sed 's/%/%%/g'; }

# "Tag: value" from the query tag $1, if the package has one.
tag() {
    v=$(q "%{$1}")
    case "$v" in ""|"(none)") ;; *) printf '%s: %s\n' "$2" "$(printf '%s' "$v" | esc)" ;; esac
}

# The dependency list $1 (REQUIRE, PROVIDE, CONFLICT, OBSOLETE), one
# "name [op version]" per line. Requires: only the spec's own (deptype
# "manual"); rpmbuild adds the rest again (rpmlib() features, /bin/sh for the
# scriptlets). The package's own provides are listed as they are: rpm merges
# them with the ones rpmbuild adds.
deps() {
    qa "[%{${1}FLAGS:deptype}|%{${1}NAME} %{${1}FLAGS:depflags} %{${1}VERSION}\n]" |
        awk -F '|' -v kind="$1" 'kind == "REQUIRE" && $1 != "manual" { next }
                                 { s = $2; gsub(/[ \t]+/, " ", s); sub(/^ /, "", s); sub(/ $/, "", s) }
                                 s != "" { print s }'
}

# What the package's payload and dependencies look like, for the comparison.
fingerprint() {
    rpm -qp --nosignature --nodigest --qf '[%{FILEMODES:perms} %{FILEUSERNAME} %{FILEGROUPNAME} %{FILEFLAGS:fflags} %{FILENAMES} -> %{FILELINKTOS}\n]' "$1" | sort
    echo '--- requires'
    rpm -qp --nosignature --nodigest --requires "$1" | grep -v '^rpmlib(' | sort -u
    echo '--- provides'
    rpm -qp --nosignature --nodigest --provides "$1" | sort -u
    echo '--- conflicts'
    rpm -qp --nosignature --nodigest --conflicts "$1" | sort -u
    echo '--- obsoletes'
    rpm -qp --nosignature --nodigest --obsoletes "$1" | sort -u
    echo '--- info'
    rpm -qp --nosignature --nodigest --qf '%{NAME} %{EPOCH} %{VERSION} %{RELEASE} %{ARCH}\n%{SUMMARY}\n%{LICENSE}\n%{VENDOR}\n%{URL}\n%{GROUP}\n[%{PREFIXES}\n]' "$1"
}

# One scriptlet section: jpackage's body, then ours (postinst or postrm).
scriptlet() {
    section=$1 qtag=$2 ours=${3-}
    body=$(q "%{$qtag}")
    prog=$(q "%{${qtag}PROG}")
    case "$prog" in "(none)"|/bin/sh) ;; *) die "$rpm_in: %$section runs $prog, not /bin/sh" ;; esac
    [ "$body" = "(none)" ] && body=
    [ -n "$body" ] || [ -n "$ours" ] || return 0
    echo
    echo "%$section"
    if [ -n "$body" ]; then printf '%s\n' "$body" | drop_exit0 | esc; fi
    if [ -n "$ours" ]; then snippet "$ours" | esc; fi
}

repack_rpm() {
    rpm_in=$1 work=$2
    for t in PRETRANS POSTTRANS VERIFYSCRIPT; do
        [ "$(q "%{$t}")" = "(none)" ] || die "$rpm_in has a %$t scriptlet; repack.sh does not carry it over"
    done
    [ -z "$(qa '[%{TRIGGERSCRIPTS}\n]')" ] || die "$rpm_in has triggers; repack.sh does not carry them over"
    # File flags carried over (files_with_flags below): %config (noreplace, missingok), %doc, %license, %ghost.
    other=$(qa '[%{FILEFLAGS:fflags}\n]' | tr -d 'cdlgnm\n')
    [ -z "$other" ] || die "$rpm_in has files flagged '$other'; repack.sh carries over only c, d, l, g, n and m"

    name=$(q '%{NAME}')
    arch=$(q '%{ARCH}')
    [ -n "$name" ] && [ -n "$arch" ] || die "$rpm_in: rpm -qp gave no name or arch"

    # The payload, as it installs.
    mkdir "$work/root"
    rpm2cpio "$rpm_in" > "$work/payload.cpio"
    (cd "$work/root" && cpio -idm --quiet < "$work/payload.cpio")
    rm "$work/payload.cpio"

    for d in BUILD BUILDROOT RPMS SOURCES SPECS SRPMS; do mkdir -p "$work/top/$d"; done
    spec="$work/$name.spec"
    {
        echo "# Rebuilt by desktop/packaging/linux/repack.sh from $(basename "$rpm_in")."
        # As jpackage's own spec: the payload is final, nothing to strip,
        # compile or repack, and no debug package.
        echo '%define __jar_repack %{nil}'
        echo '%define _build_id_links none'
        echo '%define debug_package %{nil}'
        echo '%global __os_install_post %{nil}'
        echo '%global __arch_install_post %{nil}'
        echo '%define _unpackaged_files_terminate_build 1'
        echo
        tag NAME Name
        tag EPOCH Epoch
        tag VERSION Version
        tag RELEASE Release
        summary=$(q '%{SUMMARY}')
        printf 'Summary: %s\n' "$(printf '%s' "${summary:-$name}" | esc)"
        tag LICENSE License
        tag VENDOR Vendor
        tag URL URL
        tag GROUP Group
        qa '[%{PREFIXES}\n]' | esc | sed 's/^/Prefix: /'
        echo 'AutoReqProv: no'
        deps REQUIRE | esc | sed 's/^/Requires: /'
        deps PROVIDE | esc | sed 's/^/Provides: /'
        deps CONFLICT | esc | sed 's/^/Conflicts: /'
        deps OBSOLETE | esc | sed 's/^/Obsoletes: /'
        echo
        echo '%description'
        description=$(q '%{DESCRIPTION}')
        printf '%s\n' "${description:-$name}" | esc
        echo
        echo '%prep'
        echo '%build'
        echo '%install'
        echo 'mkdir -p "%{buildroot}"'
        printf 'cp -a "%s/." "%%{buildroot}/"\n' "$(printf '%s' "$work/root" | esc)"
        echo
        # No %defattr, as in jpackage's spec: the same owners (compared below).
        echo '%files'
        # Each file with its flags: %config(noreplace) and the like, %doc, %license, %ghost.
        qa '[%{FILEMODES:perms}\t%{FILEFLAGS:fflags}\t%{FILENAMES}\n]' |
            awk -F '\t' '{
                p = $3; gsub(/%/, "%%", p); f = $2; pre = ""
                if (f ~ /c/) {
                    opts = ""
                    if (f ~ /n/) opts = "noreplace"
                    if (f ~ /m/) opts = opts (opts == "" ? "" : ",") "missingok"
                    pre = pre (opts == "" ? "%config " : "%config(" opts ") ")
                }
                if (f ~ /d/) pre = pre "%doc "
                if (f ~ /l/) pre = pre "%license "
                if (f ~ /g/) pre = pre "%ghost "
                if ($1 ~ /^d/) pre = pre "%dir "
                print pre "\"" p "\""
            }'
        scriptlet pre PREIN
        scriptlet post POSTIN postinst
        scriptlet preun PREUN
        scriptlet postun POSTUN postrm
    } > "$spec"

    # Every file the package lists is in the payload (a %ghost file never is).
    qa '[%{FILEFLAGS:fflags}:%{FILENAMES}\n]' | while IFS= read -r line; do
        flags=${line%%:*} path=${line#*:}
        case "$flags" in *g*) continue ;; esac
        [ -e "$work/root$path" ] || [ -L "$work/root$path" ] || die "$path is listed but not in the payload"
    done

    rpmbuild -bb --quiet --target "$arch" \
        --define "_topdir $work/top" --define "_rpmdir $work/out" \
        --define "_rpmfilename $(basename "$rpm_in" | esc)" "$spec" >/dev/null
    rpm_out="$work/out/$(basename "$rpm_in")"
    [ -f "$rpm_out" ] || die "rpmbuild did not write $rpm_out"

    fingerprint "$rpm_in" > "$work/before"
    fingerprint "$rpm_out" > "$work/after"
    if ! cmp -s "$work/before" "$work/after"; then
        diff "$work/before" "$work/after" >&2 || true
        die "the rebuilt $(basename "$rpm_in") differs from jpackage's (above)"
    fi
    for s in postinst postrm; do
        rpm -qp --nosignature --nodigest --scripts "$rpm_out" | grep -q "desktop/packaging/linux/$s" ||
            die "the rebuilt package lacks $s"
    done

    mv "$rpm_out" "$rpm_in"
    echo "repack.sh: $rpm_in now runs postinst (%post) and postrm (%postun)"
}

[ $# -eq 3 ] || die "usage: repack.sh deb|rpm <package> <work dir>"
kind=$1
pkg=$(cd "$(dirname "$2")" && pwd)/$(basename "$2")
work=$3
[ -f "$pkg" ] || die "$pkg not found"
if [ -d "$work" ]; then chmod -R u+w "$work"; rm -rf "$work"; fi
mkdir -p "$work"
work=$(cd "$work" && pwd)

case "$kind" in
    deb) repack_deb "$pkg" "$work" ;;
    rpm) repack_rpm "$pkg" "$work" ;;
    *) die "unknown kind $kind" ;;
esac
