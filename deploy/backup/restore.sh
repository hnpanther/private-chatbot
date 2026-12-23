#!/usr/bin/env bash
# Restores one backup into a NEW database and a NEW folder. It never changes the current ones, so it is also
# the way to test a backup. README.md explains how to switch the application to the restored data.
# Usage: bash restore.sh <backup folder> <new database name> <new data folder> [settings file]
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
source "$here/common.sh"
(( $# == 3 || $# == 4 )) || fail "Usage: restore.sh <backup folder> <new database name> <new data folder> [settings file]"
set_dir=$1 new_db=$2 new_data=$3
load_settings "${4:-$here/backup.env}"

[[ -f $set_dir/SHA256SUMS ]] || fail "Not a complete backup: $set_dir"
[[ $new_db =~ ^[a-z][a-z0-9_]{0,62}$ ]] || fail "Use lowercase letters, digits and _ for the database name"
# A backup made on Windows holds a zip file instead of a tar file.
[[ ! -f $set_dir/data.zip ]] || command -v python3 > /dev/null || fail "Install python3 to restore a backup made on Windows"
[[ ! -e $new_data ]] || fail "The folder already exists: $new_data"

echo "Checking the backup ..."
(cd "$set_dir" && sha256sum --check --quiet SHA256SUMS) || fail "The backup is damaged"

# createdb fails when the database exists, so existing data is never overwritten.
echo "Restoring the database into $new_db ..."
pg createdb -T template0 "$new_db" < /dev/null
pg pg_restore --exit-on-error --no-owner -d "$new_db" < "$set_dir/db.dump"

echo "Restoring the files into $new_data ..."
mkdir -p "$new_data"
if [[ -f $set_dir/data.zip ]]; then
  python3 -m zipfile -e "$set_dir/data.zip" "$new_data"
else
  tar -xpf "$set_dir/data.tar" --numeric-owner -C "$new_data"
fi

echo "Restored. Users, conversations and documents:"
pg psql -X -At -F ' / ' -d "$new_db" -c \
  'SELECT (SELECT count(*) FROM users), (SELECT count(*) FROM chat_sessions), (SELECT count(*) FROM knowledge_documents)' < /dev/null
