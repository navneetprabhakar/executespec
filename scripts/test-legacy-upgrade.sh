#!/usr/bin/env bash
# Uses session-scoped tables only, with application schemas excluded.
set -euo pipefail
cd "$(dirname "$0")"
exercise() {
  local version="$1" tier="$2" expected="$3" copies="$4" result
  if result=$(psql -X -q -v ON_ERROR_STOP=1 -v head="$version" -v tier="$tier" -v n="$copies" 2>&1 <<'SQL'
SET search_path=pg_temp,pg_catalog;
CREATE TEMP TABLE flyway_schema_history(version text,success boolean);
CREATE TEMP TABLE billing_subscription(billing_plan_id int,status text);
CREATE TEMP TABLE billing_plan(id int,tier text);
CREATE TEMP TABLE org_slack_integration(org_id text);
INSERT INTO flyway_schema_history VALUES (:'head',true);
INSERT INTO billing_plan VALUES(1,:'tier');
INSERT INTO billing_subscription VALUES(1,'CANCELLED');
INSERT INTO org_slack_integration SELECT 'sample' FROM generate_series(1,:n);
\i preflight-legacy-upgrade.sql
SQL
  ); then
    [[ "$expected" = pass ]] || { echo "Unexpected success at V$version" >&2; exit 1; }
  else
    [[ "$expected" != pass && "$result" == *"$expected"* ]] || { echo "$result" >&2; exit 1; }
  fi
}
exercise 140 TEAM 'subscriptions reference' 1
exercise 143 TEAM 'subscriptions reference' 1
exercise 144 TEAM pass 1
exercise 164 MAX 'subscriptions reference' 1
exercise 165 MAX pass 1
exercise 417 TEAM 'multiple Slack' 2
exercise 417 TEAM pass 1
echo "Legacy preflight cases passed"
