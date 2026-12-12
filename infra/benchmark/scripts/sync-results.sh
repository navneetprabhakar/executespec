#!/usr/bin/env bash
# Sync eval results (manifests, scoring JSONs, set files, campaign logs, patches)
# to a GCS bucket so they survive `terraform destroy`.
#
#   sync-results.sh gs://bucket [prefix]
set -euo pipefail

BUCKET="${1:?usage: sync-results.sh gs://bucket [prefix]}"
PREFIX="${2:-$(date +%Y%m%d-%H%M%S)}"
BENCH_DIR="${BENCH_DIR:-$HOME/swebench-bench}"

cd "$BENCH_DIR" || { echo "FATAL: BENCH_DIR $BENCH_DIR missing"; exit 1; }
DEST="${BUCKET%/}/$PREFIX"
echo "[sync] → $DEST"

# small text artefacts (manifests / scoring reports / sets / campaign logs)
shopt -s nullglob
artifacts=(core-codegen-*.manifest.jsonl executespec-*.json set*.txt full*.txt campaign-*.log)
[ "${#artifacts[@]}" -gt 0 ] || { echo "No artifacts to sync" >&2; exit 1; }
gsutil -m cp "${artifacts[@]}" "$DEST/"
gsutil -m rsync -r runs "$DEST/runs"

echo "[sync] done → $DEST"
echo "  pull back later with:  gsutil -m rsync -r $DEST ./eval-results-$PREFIX"
