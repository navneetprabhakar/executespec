#!/usr/bin/env bash
# Disposable database only. Workspace and Redis are independent resources and are left intact.
set -euo pipefail
umask 077
DB_HOST="${DB_HOST:-127.0.0.1}"
DB_PORT="${DB_PORT:-5432}"
DB_USER="${DB_USER:-postgres}"
DB_NAME="${DB_NAME:?Specify an explicitly marked disposable database}"
[[ "$DB_HOST" == 127.0.0.1 && "$DB_NAME" =~ ^executespec_disposable_[a-z0-9_]+$ ]] || exit 2
unset PGHOSTADDR PGSERVICE
export PGPASSWORD="${PGPASSWORD:?PGPASSWORD environment variable is required}"
args=(-h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "$DB_NAME")
marker="$(psql -X "${args[@]}" -v ON_ERROR_STOP=1 -Atc "SELECT shobj_description(oid,'pg_database') FROM pg_database WHERE datname=current_database()")"
[[ "$marker" == 'executespec disposable reset allowed' ]] || { echo "Database marker missing" >&2; exit 2; }

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
BACKUP_DIR="$HOME/executespec-backups"
mkdir -p "$BACKUP_DIR"

DUMP_FILE="$(mktemp "$BACKUP_DIR/$DB_NAME.XXXXXXXX")"
pg_dump -Fc "${args[@]}" -f "$DUMP_FILE"
pg_restore -l "$DUMP_FILE" >/dev/null
echo "Backup saved to $DUMP_FILE"
psql -X "${args[@]}" -v ON_ERROR_STOP=1 -f "$REPO_DIR/scripts/dev-wipe-runs-and-projects.sql"
echo "Database reset complete. Redis and workspaces were left intact."
