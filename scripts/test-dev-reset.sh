#!/usr/bin/env bash
# Explicit, local, disposable PostgreSQL fixture. Never accepts an existing target database.
set -euo pipefail
export DB_HOST=127.0.0.1 DB_PORT="${PGPORT:?Specify the disposable test cluster port}" DB_USER="${PGUSER:?}"
export PGHOST="$DB_HOST"
unset PGHOSTADDR PGSERVICE
export DB_NAME="executespec_disposable_test_${RANDOM}_$$"
restore="${DB_NAME}_restore"
export HOME="$(mktemp -d)"
createdb "$DB_NAME"
trap 'dropdb "$DB_NAME"' EXIT
createdb "$restore"
trap 'dropdb "$restore"; dropdb "$DB_NAME"' EXIT
reset() { bash "$(dirname "$0")/dev-wipe-runs-and-projects.sh"; }
if reset; then exit 1; fi
psql -X -v ON_ERROR_STOP=1 "$DB_NAME" <<SQL
COMMENT ON DATABASE "$DB_NAME" IS 'executespec disposable reset allowed';
CREATE TABLE project(id int primary key);
CREATE TABLE app_user(id int primary key, sandbox_project_id int references project on delete set null, personal_run_count int);
CREATE TABLE org(monthly_run_count int);
CREATE TABLE billing_subscription(id int references app_user on delete cascade);
CREATE TABLE invoice(id int references app_user on delete cascade);
CREATE TABLE webhook_event_log(id int);
CREATE TABLE unexpected(id int references project on delete cascade);
INSERT INTO project VALUES (1);
INSERT INTO app_user VALUES (1,1,2);
INSERT INTO org VALUES (3);
INSERT INTO billing_subscription VALUES (1);
INSERT INTO invoice VALUES (1);
INSERT INTO webhook_event_log VALUES (1);
INSERT INTO unexpected VALUES (1);
SQL
if reset; then exit 1; fi
[[ "$(psql -XAt "$DB_NAME" -c 'select personal_run_count from app_user')" == 2 ]]
psql -X -v ON_ERROR_STOP=1 "$DB_NAME" -c 'drop table unexpected'
reset
[[ "$(psql -XAt "$DB_NAME" -c 'select (select count(*) from project), personal_run_count, monthly_run_count, sandbox_project_id is null from app_user, org, billing_subscription, invoice, webhook_event_log')" == '0|0|0|t' ]]
backup="$(find "$HOME/executespec-backups" -type f | head -1)"
pg_restore --exit-on-error -d "$restore" "$backup"
[[ "$(psql -XAt "$restore" -c 'select personal_run_count from app_user, project, billing_subscription, invoice')" == 2 ]]
echo 'Disposable reset and restore passed'
