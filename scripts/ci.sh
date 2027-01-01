#!/usr/bin/env bash
# homelab: the checks of every pull request (.github/workflows/ci.yml runs this). Run it yourself
# before a PR: bash scripts/ci.sh. The frontend/ checks (npm) are a separate job in ci.yml. For the rest of the repo:
#   lint       shellcheck on every shell script, a syntax check and pyflakes on every Python file; a program without an
#              extension is found by its first line (scripts/list-programs.py, scripts/lint-python.sh)
#   sizes      no source file over 400 lines, no test over 600 (scripts/check-file-sizes.py)
#   sqlite     no new code uses SQLite (scripts/check-sqlite.py)
#   validate   docker compose config on compose.yaml, and the exposure check on its definition
#   tests      python3 -m unittest discover -s tests
#   build      docker compose pull of the pinned image (CI, or CI_BUILD=1): proves the image tag exists
set -euo pipefail
cd "$(dirname "$(dirname "$(readlink -f "$0")")")"

echo "== shellcheck"
if command -v shellcheck >/dev/null; then
  found="$(scripts/list-programs.py shell)"
  mapfile -t shell_files <<<"$found"
  shellcheck -S error "${shell_files[@]}"
  echo "${#shell_files[@]} files checked"
else
  # In CI (CI=true, set by GitHub Actions) a missing shellcheck is a failure, never a silent skip.
  [[ ${CI:-} == true ]] && { echo "shellcheck is not installed" >&2; exit 1; }
  echo "shellcheck is not installed: skipped (CI would fail here)" >&2
fi

echo "== file sizes"
scripts/check-file-sizes.py

echo "== no SQLite"
scripts/check-sqlite.py

echo "== python"
found="$(scripts/list-programs.py python)"
mapfile -t python_files <<<"$found"
python3 -I - "${python_files[@]}" <<'PY'
import ast, pathlib, sys
for name in sys.argv[1:]:
    ast.parse(pathlib.Path(name).read_text(), name)
print(f"{len(sys.argv) - 1} files parse")
PY
result=0
scripts/lint-python.sh "${python_files[@]}" || result=$?
if [[ $result == 3 && ${CI:-} != true ]]; then
  echo "no linter: skipped (CI would fail here)" >&2
elif [[ $result != 0 ]]; then
  exit 1
fi

echo "== compose config and exposure"
docker compose -f compose.yaml config --quiet
bin/homelab-exposure --static

echo "== build"
# The only thing built from this repo is the pinned image reference: pulling it proves the tag exists.
# Needs the network and a Docker daemon, so it runs in CI (CI=true) or with CI_BUILD=1, not on every local run.
if [[ ${CI:-} == true || ${CI_BUILD:-} == 1 ]]; then
  docker compose -f compose.yaml pull --quiet
else
  echo "skipped locally (set CI_BUILD=1 to pull the image)"
fi

echo "== tests"
python3 -m unittest discover -s tests

echo "ci: all checks passed"
