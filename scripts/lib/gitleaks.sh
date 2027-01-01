# shellcheck shell=bash
# install_gitleaks <folder> <version> <sha256 of the linux_x64 archive>: gitleaks in <folder>, one rename, so what runs
# meanwhile sees the old program or the new one. Does nothing when that version is there. The version and the hash are
# in config/claude.conf.
install_gitleaks() {
  local folder=$1 version=$2 sha=$3 file="gitleaks_$2_linux_x64.tar.gz" work
  if [[ $("$folder/gitleaks" version 2>/dev/null) != "$version" ]]; then
    work=$(mktemp -d) || return 1
    curl -fsSL -o "$work/$file" "https://github.com/gitleaks/gitleaks/releases/download/v$version/$file" &&
      echo "$sha  $work/$file" | sha256sum -c --quiet - &&
      tar -xzf "$work/$file" -C "$work" gitleaks &&
      install -m 755 "$work/gitleaks" "$folder/.gitleaks.new" &&
      mv -f "$folder/.gitleaks.new" "$folder/gitleaks" || { rm -rf "$work"; return 1; }
    rm -rf "$work"
  fi
  [[ $("$folder/gitleaks" version) == "$version" ]]
}
