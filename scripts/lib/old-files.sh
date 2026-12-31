# shellcheck shell=bash
# Files that a move to PostgreSQL left behind: kept for 30 days, then removed.
TMPFILES_DIR=/etc/tmpfiles.d

# keep_old_files <name> <folder> <owner> <file>...: moves the files to the folder. systemd-tmpfiles-clean.timer looks
# daily and removes a file there 30 days after this moment. A file that does not exist is skipped.
keep_old_files() {
  local rule="$TMPFILES_DIR/homelab-$1.conf" kept=$2 owner=$3 file folder
  shift 3
  printf '%s\n' '# homelab (scripts/lib/old-files.sh): the files from before PostgreSQL, removed after 30 days.' \
    "d $kept 0700 $owner $owner m:30d" > "$rule" || return 1
  systemd-tmpfiles --create "$rule" || return 1
  for file in "$@"; do
    [[ -e $file ]] || continue
    touch "$file" && mv "$file" "$kept/" || return 1
    # The service keeps nothing on disk any more. Only an empty folder goes, and the link DynamicUser= made to it.
    folder="$(readlink -f "$(dirname "$file")")"
    if [[ -L $(dirname "$file") ]]; then unlink "$(dirname "$file")"; fi
    rmdir "$folder" 2>/dev/null || true
  done
  echo "old files: in $kept until $(date -d '+30 days' +%F)"
}
