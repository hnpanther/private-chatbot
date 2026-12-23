# Shared by backup.sh and restore.sh. Reads backup.env and runs the PostgreSQL tools.
umask 077
export LC_ALL=C.UTF-8

fail() { echo "ERROR: $*" >&2; exit 1; }

# The file is read line by line and never executed.
load_settings() {
  local file=$1 line
  [[ -f $file ]] || fail "Settings file not found: $file. Copy backup.env.example to backup.env first."
  DB_CONTAINER='' DB_NAME='' DB_USER='' DB_HOST=127.0.0.1 DB_PORT=5432 PG_BIN=''
  DATA_DIR='' CONFIG_FILE='' BACKUP_DIR='' COPY_TO='' KEEP_DAYS=14
  while IFS= read -r line || [[ -n $line ]]; do
    line=${line%$'\r'}
    [[ $line =~ ^[[:space:]]*(#|$) ]] && continue
    [[ $line =~ ^([A-Z_]+)=(.*)$ ]] || fail "Invalid line in $file: $line"
    case ${BASH_REMATCH[1]} in
      DB_CONTAINER|DB_NAME|DB_USER|DB_HOST|DB_PORT|PG_BIN|DATA_DIR|CONFIG_FILE|BACKUP_DIR|COPY_TO|KEEP_DAYS)
        printf -v "${BASH_REMATCH[1]}" '%s' "${BASH_REMATCH[2]}" ;;
      *) fail "Unknown setting in $file: ${BASH_REMATCH[1]}" ;;
    esac
  done < "$file"
  [[ -n $DB_NAME && -n $DB_USER ]] || fail "DB_NAME and DB_USER are required"
}

# Runs pg_dump, psql and the others inside the container, or on this machine when DB_CONTAINER is empty.
# "local" connections in the PostgreSQL container need no password. Otherwise the password file is used.
pg() {
  local tool=$1; shift
  if [[ -n $DB_CONTAINER ]]; then
    docker exec -i "$DB_CONTAINER" "$tool" -U "$DB_USER" "$@"
  else
    "${PG_BIN:+$PG_BIN/}$tool" -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -w "$@"
  fi
}
