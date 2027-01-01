#!/usr/bin/env bash
# homelab: pyflakes on the Python files given (scripts/ci.sh gives it all of them, HL-13). It finds real mistakes: names
# that don't exist, imports and variables that nothing uses. It knows no `noqa`: fix what it finds.
# Nothing is installed: one file from PyPI, pinned by its hash and kept in ~/.cache, which Python can run as it is.
#   scripts/lint-python.sh <file>...      exit 1: found something; exit 3: pyflakes can't be fetched
set -euo pipefail

WHEEL=pyflakes-4.1.0-py2.py3-none-any.whl
SHA256=b2e05e6bac8e49b67be2a6ffa63422c60f7193fc72e8180255907b41ec997dc1
URL=https://files.pythonhosted.org/packages/fd/52/98c9a0e4718abe887121279457bc7140115df22d714b7183880eb61e359f/$WHEEL
CACHE="${XDG_CACHE_HOME:-$HOME/.cache}/homelab-ci"

pinned() { echo "$SHA256  $1" | sha256sum --check --status 2>/dev/null; }

if ! pinned "$CACHE/$WHEEL"; then
  mkdir -p "$CACHE"
  new="$(mktemp "$CACHE/.new-XXXXXX")"
  trap 'rm -f "$new"' EXIT
  curl -fsSL --retry 5 --retry-all-errors -o "$new" "$URL" || { echo "pyflakes can't be fetched from PyPI" >&2; exit 3; }
  pinned "$new" || { echo "pyflakes from PyPI doesn't have the pinned hash: not used" >&2; exit 3; }
  mv "$new" "$CACHE/$WHEEL"
fi
PYTHONPATH="$CACHE/$WHEEL" python3 -P -m pyflakes "$@"
