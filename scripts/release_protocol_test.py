"""Local release fixtures. No real build, cloud client or application service."""
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class ReleaseProtocolTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.env = dict(PATH=f"{self.root}:/usr/bin:/bin", HOME=str(self.root))

    def shell(self, body, success=True, **env):
        result = subprocess.run(["/bin/bash", "-euc", "set -o pipefail\n" + body],
                                cwd=self.root, env={**self.env, **env},
                                capture_output=True, text=True)
        self.assertEqual(result.returncode == 0, success, result.stderr + result.stdout)
        return result.stdout

    def stub(self, name, body):
        path = self.root / name
        path.write_text("#!/bin/bash\nset -eu\n" + body)
        path.chmod(0o700)

    def test_seed(self):
        self.stub("gsutil", """case "$2" in
          */api-keys) printf 'UNKNOWN=synthetic\\nOPENAI_API_KEY=synthetic' > "$3";;
          */smtp-credentials) printf 'SMTP_PASSWORD=synthetic' > "$3";;
          *) exit 10;;
        esac""")
        self.stub("gcloud", """if [[ "$2" = versions ]]; then
          [[ "$(cat)" = synthetic ]] || exit 5
          echo "$4" >> calls
        fi""")
        output = self.shell('/bin/bash "$SCRIPT" synthetic synthetic',
                            SCRIPT=str(ROOT / "infra/scripts/seed-secrets.sh"))
        self.assertIn("1 seeded, 1 skipped", output)
        self.assertEqual((self.root / "calls").read_text().splitlines(),
                         ["executespec-openai-api-key", "executespec-smtp-password"])

    def test_release(self):
        script = (ROOT / "infra/scripts/startup.sh").read_text()
        phase = script[script.index('log "Phase 8:'):script.index("8b. Sync design")]
        body = """
        APP_DIR=$PWD
        DEPLOY_BUCKET=synthetic
        RELEASES_DIR=$PWD
        log() { echo "$*"; }
        gsutil() { if [[ "$1" = cat ]]; then echo "$POINTER"; else printf build > "$3"; fi; }
        gcloud() { echo "$DIGEST"; }
        sha256sum() { shasum -a 256 "$@"; }
        """ + phase
        sha = "a" * 40
        digest = hashlib.sha256(b"build").hexdigest()
        self.shell(body, POINTER="")
        self.shell(body, False, POINTER="invalid")
        self.shell(body, False, POINTER=sha, DIGEST="b" * 64)
        self.assertFalse((self.root / "app.jar").is_symlink())
        self.shell(body, POINTER=sha, DIGEST=digest)
        app = self.root / "app.jar"
        self.assertEqual(app.read_bytes(), b"build")
        app.write_bytes(b"corrupt")
        self.shell(body, POINTER=sha, DIGEST=digest)
        self.assertEqual(app.read_bytes(), b"build")
        self.shell(body, False, POINTER="")

    def test_build_excludes_worktree_and_verifies_reuse(self):
        script = (ROOT / "scripts/deploy-local.sh").read_text()
        body = script[script.index("# ── 0. Materialize"):script.index("DEPLOY_ATTEMPT_ID=")]
        body += '\ncat "$JAR"'
        self.stub("npm", "exit 0")
        self.stub("mvn", "test ! -e extra; mkdir target; cp frontend/input target/app.jar")
        sha = self.shell("""
          git init -q
          mkdir frontend
          printf committed > frontend/input
          git add frontend
          git -c user.name=fixture -c user.email=test@example.test commit -qm fixture
          printf dirty > frontend/input
          touch extra
          git rev-parse HEAD
        """).strip()
        self.shell(body, False, SHA=sha, SKIP_BUILD="1")
        for skip in ("0", "1"):
            self.assertEqual(self.shell(body, SHA=sha, SKIP_BUILD=skip), "committed")
        next(self.root.glob(".git/deploy-candidates/*/*.jar")).write_bytes(b"changed")
        self.shell(body, False, SHA=sha, SKIP_BUILD="1")
        self.shell(body, False, SHA="f" * 40, SKIP_BUILD="0")

    def test_workspace_expiration_is_not_age_based(self):
        storage = (ROOT / "infra/modules/storage/main.tf").read_text()
        workspace = storage.split('resource "google_storage_bucket" "workspaces"')[1]
        self.assertNotIn('lifecycle_rule', workspace.split('\n}')[0])


if __name__ == '__main__':
    unittest.main()
