# shellcheck shell=bash
# Moves forge's GitHub login out of its home (~/.config/gh) to a folder of its own, where forge's `claude -p` children
# can't read it. In two steps, so that there is a whole login at every moment, also when a run stops halfway: first a
# copy, and the old one goes only when forge itself uses the new folder.

# forge_login_copy <old folder> <new folder>: run it as forge, in whose folders root follows no paths. Also takes over
# a login that was made in the old place later on.
forge_login_copy() (
  old=$1 new=$2
  [[ -s $old/hosts.yml ]] || return 0
  [[ ! -s $new/hosts.yml || $old/hosts.yml -nt $new/hosts.yml ]] || return 0
  umask 077
  for file in config.yml hosts.yml; do  # the login itself last
    [[ -e $old/$file ]] || continue
    cp "$old/$file" "$new/.$file.new" && mv -f "$new/.$file.new" "$new/$file" || return 1
  done
)

# forge_login_drop_old <old folder> <new folder>: as forge as well, and only after forge_login_copy.
forge_login_drop_old() {
  if [[ -s $2/hosts.yml ]]; then rm -f "$1/hosts.yml"; fi
}

# forge_uses_login <new folder> <pid of forge, 0 when it doesn't run> <unit file> [<proc>]: what the running process has,
# because a unit that is installed is not yet the one that runs.
forge_uses_login() {
  if [[ ${2:-0} != 0 ]]; then
    grep -qzxF "GH_CONFIG_DIR=$1" "${4:-/proc}/$2/environ"
  else
    grep -qsxF "Environment=GH_CONFIG_DIR=$1" "$3"
  fi
}
