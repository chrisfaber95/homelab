# shellcheck shell=bash
# install_shared_python <repo> <dest>: puts the repo's python/ folder (code shared by the programs in bin/) next to the
# installed bin/. Call it before installing those programs. It first starts the new programs from the repo: a version
# that can't even load stops the install script, and the installed version keeps running.
# The switch is one rename of a link, so a program that starts meanwhile sees the old folder or the new one, whole.
install_shared_python() {
  local repo=$1 dest=$2 program new link
  for program in homelab-admin homelab-backup homelab-deploy homelab-monitor; do
    python3 -B "$repo/bin/$program" --help >/dev/null
  done
  new=$(mktemp -d "$dest/.python-XXXXXXXX")
  cp -r "$repo/python/." "$new/"
  find "$new" -name __pycache__ -prune -exec rm -rf {} +
  chmod -R u=rwX,go=rX "$new"
  link="$dest/.python-link"
  ln -sfn "$(basename "$new")" "$link"
  mv -T "$link" "$dest/python"
  find "$dest" -maxdepth 1 -type d -name '.python-*' ! -name "$(basename "$new")" -exec rm -rf {} +
}
