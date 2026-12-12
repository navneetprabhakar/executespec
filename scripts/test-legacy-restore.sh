#!/usr/bin/env bash
# Disposable PostgreSQL only. No production data or inferred tier mapping.
set -euo pipefail
cd "$(dirname "$0")/.."
export PGHOST=127.0.0.1
: "${PGUSER:?Use a local test cluster}" "${PGPORT:?Specify the test cluster port}"
tmp="$(mktemp -d)"
base="legacy_test_$$_${RANDOM}"
source_db=""
restored_db=""
cleanup() {
  if [[ -n "$restored_db" ]]; then dropdb "$restored_db"; fi
  if [[ -n "$source_db" ]]; then dropdb "$source_db"; fi
  rm -rf "$tmp"
}
trap cleanup EXIT
cpval=$(python3 - <<'PY'
import glob, xml.etree.ElementTree as ET
report = glob.glob("target/surefire-reports/TEST-*MigratedSchemaBootSmokeTest.xml")[0]
print(ET.parse(report).find('.//property[@name="java.class.path"]').get("value"))
PY
)
cat > "$tmp/Upgrade.java" <<'JAVA'
import org.flywaydb.core.Flyway;
class Upgrade {
  public static void main(String[] args) {
    var flyway=Flyway.configure().dataSource("jdbc:postgresql://127.0.0.1:"+System.getenv("PGPORT")+"/"+args[0],
        System.getenv("PGUSER"),System.getenv("PGPASSWORD")).target(args[1]).load();
    flyway.migrate();
    if (!flyway.info().current().getVersion().getVersion().equals(args[1])) throw new IllegalStateException("Wrong migration head");
  }
}
JAVA
javac -cp "$cpval" -d "$tmp" "$tmp/Upgrade.java"
upgrade() { java -cp "$tmp:$cpval" Upgrade "$@"; }
sql() { psql -XqAt -v ON_ERROR_STOP=1 -d "$@"; }
for version in 140 164; do
  tier=TEAM
  if [[ "$version" = 164 ]]; then tier=MAX; fi
  createdb "${base}_origin"
  source_db="${base}_origin"
  upgrade "$source_db" "$version"
  sql "$source_db" -v tier="$tier" <<'SQL'
INSERT INTO app_user(id,email,first_name,last_name,password_hash,status)
VALUES('fixture','user@example.invalid','Synthetic','Test','synthetic','ACTIVE');
INSERT INTO billing_subscription(user_id,billing_plan_id,status)
SELECT 'fixture',id,'CANCELLED' FROM billing_plan WHERE tier=:'tier' LIMIT 1;
SQL
  signature="select id,billing_plan_id,status from billing_subscription where user_id='fixture'"
  before="$(sql "$source_db" -c "$signature")"
  [[ "$before" = *'|CANCELLED' ]]
  pg_dump -Fc "$source_db" > "$tmp/source.dump"
  createdb "${base}_copy"
  restored_db="${base}_copy"
  pg_restore --exit-on-error -d "$restored_db" "$tmp/source.dump"
  [[ "$(sql "$restored_db" -c "$signature")" = "$before" ]]
  if sql "$restored_db" -f scripts/preflight-legacy-upgrade.sql > "$tmp/check" 2>&1; then exit 1; fi
  grep -q 'subscriptions reference plans' "$tmp/check"
  # A fixture-only substitute exercises the FK path. No mapping is selected for real customers.
  sql "$restored_db" -c "update billing_subscription set billing_plan_id=(select id from billing_plan where tier='FREE' order by id limit 1) where user_id='fixture'"
  mapped="$(sql "$restored_db" -c "$signature")"
  [[ "$mapped" = *'|CANCELLED' && "$mapped" != "$before" ]]
  sql "$restored_db" -f scripts/preflight-legacy-upgrade.sql
  upgrade "$restored_db" 422
  [[ "$(sql "$restored_db" -c "$signature")" = "$mapped" ]]
  [[ "$(sql "$source_db" -c "$signature")" = "$before" ]]
  echo "V$version restore and V422 rehearsal passed"
  dropdb "$restored_db"
  restored_db=""
  dropdb "$source_db"
  source_db=""
done
