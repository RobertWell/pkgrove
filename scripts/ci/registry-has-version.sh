#!/usr/bin/env bash
# registry-has-version.sh <maven repository url> <version>: is this PkgroveKit version in the registry?
# Prints "present" or "absent" and exits 0; anything it cannot be sure of is exit 1, so nothing is published on a guess.
#
# Until 2026-12-29 the guard asked for .../com/pkgrove/pkgrovekit/pkgrovekit-core, a path nothing was ever published
# under, took the 404 for "not there yet" and republished 0.7.0 on every push to main. So it first asks for a version
# that IS there: if it cannot find that one, its "absent" means nothing.
set -euo pipefail
URL=${1:?repository url}; VERSION=${2:?version}; KNOWN=0.7.0

code() { # <module> <version> -> 200 or 404; any other answer ends the script
  local c; c=$(curl -sS -m 60 -o /dev/null -w '%{http_code}' "$URL/com/pkgrove/$1/$2/$1-$2.pom") || { echo "registry not reachable for $1 $2" >&2; return 1; }
  case "$c" in 200|404) echo "$c";; *) echo "registry answered $c for $1 $2" >&2; return 1;; esac
}

known=$(code pkgrovekit-core "$KNOWN")
[ "$known" = 200 ] || { echo "the guard does not find $KNOWN, which is published: its address is wrong" >&2; exit 1; }
# the BOM is published first: with it but without core, a publish has stopped half way
bom=$(code pkgrovekit-bom "$VERSION"); core=$(code pkgrovekit-core "$VERSION")
case "$bom$core" in
  200200) echo present;;
  404404) echo absent;;
  *) echo "$VERSION is only partly in the registry (bom $bom, core $core): look at it by hand" >&2; exit 1;;
esac
