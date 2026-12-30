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
# Require a clean archive without vanished files so the backup never restores broken DB references (A15).
tar -cf "$work/data.tar" --exclude=./tmp -C "$DATA_DIR" .
tar -tf "$work/data.tar" > /dev/null

# Verify every non-virtual stored_path / storage_key referenced in the DB exists inside data.tar (A15).
pg psql -At -d "$DB_NAME" -c "SELECT stored_path FROM knowledge_documents WHERE stored_path IS NOT NULL AND stored_path NOT LIKE 'external://%' UNION SELECT storage_key FROM chat_attachments WHERE storage_key IS NOT NULL" \
  | sed 's|^|./|' | sort -u > "$work/referenced-files.txt"
if [[ -s "$work/referenced-files.txt" ]]; then
  tar -tf "$work/data.tar" | sort -u > "$work/archived-files.txt"
  missing=$(comm -23 "$work/referenced-files.txt" "$work/archived-files.txt" || true)
  rm -f -- "$work/archived-files.txt"
  [[ -z $missing ]] || fail "Backup inconsistent: files referenced by database are missing from data.tar"
fi
files+=(referenced-files.txt)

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

# Deletes old backups ONLY when every entry in the folder belongs to our known backup inventory (A38).
if (( 10#$KEEP_DAYS > 0 )); then
  limit=$(date -u -d "$((10#$KEEP_DAYS)) days ago" +%Y%m%dT%H%M%SZ)
  for old in "$BACKUP_DIR"/*/ ${COPY_TO:+"$COPY_TO"/*/}; do
    old=${old%/}; name=${old##*/}
    [[ $name =~ ^[0-9]{8}T[0-9]{6}Z(\.partial)?$ && $name < $limit && ! -L $old ]] || continue
    [[ -f "$old/SHA256SUMS" || $name == *.partial ]] || { echo "Kept, missing ownership marker: $old"; continue; }
    unexpected=0
    while IFS= read -r entry; do
      base=$(basename "$entry")
      case "$base" in
        db.dump|data.tar|app.env|SHA256SUMS|referenced-files.txt) ;;
        *) unexpected=1; break ;;
      esac
    done < <(find "$old" -mindepth 1 -maxdepth 1)
    if (( unexpected != 0 )); then
      echo "Kept untouched, contains extra files: $old"
      continue
    fi
    rm -f -- "$old/db.dump" "$old/data.tar" "$old/app.env" "$old/SHA256SUMS" "$old/referenced-files.txt"
    rmdir -- "$old" && echo "Deleted old backup: $old" || echo "Kept, could not remove: $old"
  done
fi
