#!/usr/bin/env bash
# Backs up the database and the files of the chatbot into one folder. The application keeps running.
# Usage: bash backup.sh [settings file]      The default is backup.env beside this script. See README.md.
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
source "$here/common.sh"
load_settings "${1:-$here/backup.env}"

[[ -d $DATA_DIR ]] || fail "DATA_DIR not found: $DATA_DIR"
[[ $BACKUP_DIR == /* ]] || fail "BACKUP_DIR must be a full path"
[[ $KEEP_DAYS =~ ^[0-9]{1,4}$ ]] || fail "KEEP_DAYS must be a number"
[[ -z $CONFIG_FILE || -f $CONFIG_FILE ]] || fail "CONFIG_FILE not found: $CONFIG_FILE"
# The second place must already exist. Otherwise an unmounted share would silently fill the local disk.
[[ -z $COPY_TO || -d $COPY_TO ]] || fail "COPY_TO not found: $COPY_TO"
mkdir -p "$BACKUP_DIR"
BACKUP_DIR=$(realpath "$BACKUP_DIR")
case "$BACKUP_DIR/" in "$(realpath "$DATA_DIR")/"*) fail "BACKUP_DIR must be outside DATA_DIR" ;; esac

exec 9> "$BACKUP_DIR/.lock"
flock -n 9 || fail "Another backup is running"

# The folder gets its final name only after all checks, so a folder without ".partial" is always complete.
id=$(date -u +%Y%m%dT%H%M%SZ)
work="$BACKUP_DIR/$id.partial"
mkdir "$work"
files=(db.dump data.tar)

# The database comes first. Every file it refers to is then still on disk when the files are read.
echo "Saving the database ..."
pg pg_dump -Fc -d "$DB_NAME" < /dev/null > "$work/db.dump"
pg pg_restore --list < "$work/db.dump" > /dev/null

echo "Saving the files ..."
# Exit code 1 of GNU tar means that a file changed or was deleted by a user meanwhile. The archive is still valid.
tar -cf "$work/data.tar" --exclude=./tmp -C "$DATA_DIR" . || [[ $? == 1 ]]
tar -tf "$work/data.tar" > /dev/null

if [[ -n $CONFIG_FILE ]]; then
  cp -- "$CONFIG_FILE" "$work/app.env"
  files+=(app.env)
fi
(cd "$work" && sha256sum "${files[@]}" > SHA256SUMS)
mv -T "$work" "$BACKUP_DIR/$id"
echo "Backup complete: $BACKUP_DIR/$id ($(du -sh "$BACKUP_DIR/$id" | cut -f1))"

if [[ -n $COPY_TO ]]; then
  mkdir "$COPY_TO/$id.partial"
  cp -- "$BACKUP_DIR/$id"/* "$COPY_TO/$id.partial/"
  (cd "$COPY_TO/$id.partial" && sha256sum --check --quiet SHA256SUMS)
  mv -T "$COPY_TO/$id.partial" "$COPY_TO/$id"
  echo "Second copy complete: $COPY_TO/$id"
fi

# Deletes old backups. Only files that this script creates are removed, so a folder with anything else stays.
if (( 10#$KEEP_DAYS > 0 )); then
  limit=$(date -u -d "$((10#$KEEP_DAYS)) days ago" +%Y%m%dT%H%M%SZ)
  for old in "$BACKUP_DIR"/*/ ${COPY_TO:+"$COPY_TO"/*/}; do
    old=${old%/}; name=${old##*/}
    [[ $name =~ ^[0-9]{8}T[0-9]{6}Z(\.partial)?$ && $name < $limit && ! -L $old ]] || continue
    rm -f -- "$old/db.dump" "$old/data.tar" "$old/app.env" "$old/SHA256SUMS"
    rmdir -- "$old" && echo "Deleted old backup: $old" || echo "Kept, it contains other files: $old"
  done
fi
