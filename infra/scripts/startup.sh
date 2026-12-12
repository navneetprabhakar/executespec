#!/bin/bash
# ── ExecuteSpec GCE Startup Script ───────────────────────────────────────────
# This script runs on first boot AND every reboot of the GCE instance.
# It's idempotent — safe to run multiple times.
#
# Responsibilities:
#   1. Install Java 21, Docker, Node.js LTS, Python 3 + tools
#   2. Read metadata for DB/Redis/bucket config
#   3. Write systemd service + environment file
#   4. Fetch latest JAR from GCS and start the app
# ─────────────────────────────────────────────────────────────────────────────

set -euo pipefail

LOG_TAG="executespec-startup"
log() { logger -t "$LOG_TAG" "$1"; echo "[$(date '+%H:%M:%S')] $1"; }

METADATA_URL="http://metadata.google.internal/computeMetadata/v1/instance/attributes"
meta() { curl -sf -H "Metadata-Flavor: Google" "$METADATA_URL/$1" 2>/dev/null || echo ""; }

APP_DIR="/opt/app"
RELEASES_DIR="$APP_DIR/releases"
ENV_FILE="$APP_DIR/executespec.env"

# ── 1. System packages ──────────────────────────────────────────────────────

log "Phase 1: System packages"

export DEBIAN_FRONTEND=noninteractive

if ! command -v java &>/dev/null || ! java -version 2>&1 | grep -q "21"; then
  log "Installing Java 21 (JDK for compilation support)..."
  apt-get update -qq
  apt-get install -y -qq openjdk-21-jdk-headless
fi
log "Java: $(java -version 2>&1 | head -1)"

if ! command -v mvn &>/dev/null; then
  log "Installing Maven..."
  apt-get install -y -qq maven
fi
log "Maven: $(mvn --version 2>&1 | head -1)"

# ── 2. Docker ────────────────────────────────────────────────────────────────

log "Phase 2: Docker"

if ! command -v docker &>/dev/null; then
  log "Installing Docker..."
  apt-get install -y -qq ca-certificates curl gnupg
  install -m 0755 -d /etc/apt/keyrings
  curl -fsSL https://download.docker.com/linux/ubuntu/gpg | gpg --dearmor -o /etc/apt/keyrings/docker.gpg
  chmod a+r /etc/apt/keyrings/docker.gpg
  echo \
    "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.gpg] https://download.docker.com/linux/ubuntu \
    $(. /etc/os-release && echo "$VERSION_CODENAME") stable" | tee /etc/apt/sources.list.d/docker.list > /dev/null
  apt-get update -qq
  apt-get install -y -qq docker-ce docker-ce-cli containerd.io docker-compose-plugin
  systemctl enable docker
  systemctl start docker
fi
log "Docker: $(docker --version)"

# ── 3. Node.js LTS ──────────────────────────────────────────────────────────

log "Phase 3: Node.js"

if ! command -v node &>/dev/null; then
  log "Installing Node.js LTS..."
  curl -fsSL https://deb.nodesource.com/setup_lts.x | bash -
  apt-get install -y -qq nodejs
fi
log "Node: $(node --version), npm: $(npm --version)"

# ── 4. Python 3 + linting tools ─────────────────────────────────────────────

log "Phase 4: Python"

if ! command -v python3 &>/dev/null; then
  log "Installing Python 3..."
  apt-get install -y -qq python3 python3-pip python3-venv
fi

# Install global Python tools (validator fallbacks)
pip3 install --quiet --break-system-packages mypy ruff pytest 2>/dev/null \
  || pip3 install --quiet mypy ruff pytest 2>/dev/null \
  || log "Python tools install skipped (may already exist)"
log "Python: $(python3 --version)"

# ── 5. Additional tools ─────────────────────────────────────────────────────

log "Phase 5: Additional tools"

# Git (usually pre-installed on Ubuntu)
if ! command -v git &>/dev/null; then
  apt-get install -y -qq git
fi

# gsutil / gcloud (usually pre-installed on GCE)
if ! command -v gsutil &>/dev/null; then
  log "Installing Google Cloud SDK..."
  apt-get install -y -qq google-cloud-sdk
fi

# ── 5b. Docker → Artifact Registry auth ──────────────────────────────────────
# Configure Docker credential helper for Artifact Registry.
# This must run on every boot — MIG VM recreation wipes ~/.docker/config.json.

log "Phase 5b: Docker ↔ Artifact Registry auth"
AR_REGION=$(meta "es-ar-region")
AR_REGION="${AR_REGION:-us-east4}"
gcloud auth configure-docker "${AR_REGION}-docker.pkg.dev" --quiet 2>/dev/null \
  || log "WARN: gcloud auth configure-docker failed — preview pushes may fail"

# ── 6. Read metadata and write environment file ─────────────────────────────

log "Phase 6: Environment configuration"

mkdir -p "$APP_DIR" "$RELEASES_DIR"
chmod 755 "$APP_DIR" "$RELEASES_DIR"

ES_ENV=$(meta "es-environment")
DB_HOST=$(meta "es-db-host")
DB_NAME=$(meta "es-db-name")
DB_USER=$(meta "es-db-user")
DB_PASSWORD=$(meta "es-db-password")
REDIS_HOST=$(meta "es-redis-host")
REDIS_PORT=$(meta "es-redis-port")
DEPLOY_BUCKET=$(meta "es-deploy-bucket")
WORKSPACE_BUCKET=$(meta "es-workspace-bucket")
AR_REPO=$(meta "es-ar-repo")
AR_HOST=$(meta "es-ar-host")

# ── 6b. Load SMTP credentials from GCS (if uploaded) ──────────────────────

SMTP_USERNAME=""
SMTP_PASSWORD=""
if [ -n "$DEPLOY_BUCKET" ]; then
  # SMTP credentials stored as a simple key=value file in GCS
  SMTP_CREDS_FILE="/tmp/smtp-creds"
  if gsutil -q stat "gs://${DEPLOY_BUCKET}/config/smtp-credentials" 2>/dev/null; then
    gsutil cp "gs://${DEPLOY_BUCKET}/config/smtp-credentials" "$SMTP_CREDS_FILE"
    SMTP_USERNAME=$(grep '^SMTP_USERNAME=' "$SMTP_CREDS_FILE" | cut -d= -f2-)
    SMTP_PASSWORD=$(grep '^SMTP_PASSWORD=' "$SMTP_CREDS_FILE" | cut -d= -f2-)
    rm -f "$SMTP_CREDS_FILE"
    log "SMTP credentials loaded from GCS"
  else
    log "No SMTP credentials in GCS — emails will be skipped"
  fi
fi

# ── 6c. API Keys ─────────────────────────────────────────────────────────
#
# PRIMARY: GCP Secret Manager (loaded by SecretManagerConfigLoader at app startup).
#          Secrets are labelled app=executespec and read via ADC.
#
# FALLBACK: GCS plain-text file (for bootstrapping before Secret Manager is seeded).
#          Upload once: gsutil cp api-keys gs://<DEPLOY_BUCKET>/config/api-keys
#
# The env file always gets empty defaults so Spring can start.
# Secret Manager values (if present) override these at runtime.

ANTHROPIC_API_KEY=""
OPENAI_API_KEY=""
GOOGLE_API_KEY=""
GITHUB_PAT=""
if [ -n "$DEPLOY_BUCKET" ]; then
  API_KEYS_FILE="/tmp/api-keys"
  if gsutil -q stat "gs://${DEPLOY_BUCKET}/config/api-keys" 2>/dev/null; then
    gsutil cp "gs://${DEPLOY_BUCKET}/config/api-keys" "$API_KEYS_FILE"
    ANTHROPIC_API_KEY=$(grep '^ANTHROPIC_API_KEY=' "$API_KEYS_FILE" | cut -d= -f2-)
    OPENAI_API_KEY=$(grep '^OPENAI_API_KEY=' "$API_KEYS_FILE" | cut -d= -f2-)
    GOOGLE_API_KEY=$(grep '^GOOGLE_API_KEY=' "$API_KEYS_FILE" | cut -d= -f2-)
    GITHUB_PAT=$(grep '^GITHUB_PAT=' "$API_KEYS_FILE" | cut -d= -f2-)
    rm -f "$API_KEYS_FILE"
    log "API keys loaded from GCS fallback (${#ANTHROPIC_API_KEY} / ${#OPENAI_API_KEY} / ${#GOOGLE_API_KEY} / ${#GITHUB_PAT} chars)"
  else
    log "No GCS api-keys file — app will load secrets from Secret Manager at startup"
  fi
fi

# ── 6e. Contact JIRA credentials from GCS (if uploaded) ──────────────────────

CONTACT_JIRA_BASE_URL=""
CONTACT_JIRA_EMAIL=""
CONTACT_JIRA_API_TOKEN=""
CONTACT_JIRA_PROJECT_KEY=""
if [ -n "$DEPLOY_BUCKET" ]; then
  CONTACT_CREDS_FILE="/tmp/contact-jira-creds"
  if gsutil -q stat "gs://${DEPLOY_BUCKET}/config/contact-jira-credentials" 2>/dev/null; then
    gsutil cp "gs://${DEPLOY_BUCKET}/config/contact-jira-credentials" "$CONTACT_CREDS_FILE"
    CONTACT_JIRA_BASE_URL=$(grep '^CONTACT_JIRA_BASE_URL=' "$CONTACT_CREDS_FILE" | cut -d= -f2-)
    CONTACT_JIRA_EMAIL=$(grep '^CONTACT_JIRA_EMAIL=' "$CONTACT_CREDS_FILE" | cut -d= -f2-)
    CONTACT_JIRA_API_TOKEN=$(grep '^CONTACT_JIRA_API_TOKEN=' "$CONTACT_CREDS_FILE" | cut -d= -f2-)
    CONTACT_JIRA_PROJECT_KEY=$(grep '^CONTACT_JIRA_PROJECT_KEY=' "$CONTACT_CREDS_FILE" | cut -d= -f2-)
    rm -f "$CONTACT_CREDS_FILE"
    log "Contact JIRA credentials loaded from GCS"
  else
    log "No contact JIRA credentials in GCS — contact form will fall back to email"
  fi
fi

# ── 6d. Derive public URL and CORS origins from environment ─────────────────

if [ "$ES_ENV" = "prod" ]; then
  APP_PUBLIC_URL="https://app.executespec.ai"
elif [ "$ES_ENV" = "dev" ]; then
  APP_PUBLIC_URL="https://dev.executespec.ai"
else
  APP_PUBLIC_URL="http://localhost:8080"
fi
CORS_ORIGINS="https://app.executespec.ai,https://dev.executespec.ai,http://localhost:5173"

GCP_PROJECT=$(curl -sf -H "Metadata-Flavor: Google" "http://metadata.google.internal/computeMetadata/v1/project/project-id" 2>/dev/null || echo "")

cat > "$ENV_FILE" << ENVEOF
# Auto-generated by startup script — do not edit manually
# Environment: ${ES_ENV:-unknown}
# Generated: $(date -u +"%Y-%m-%dT%H:%M:%SZ")

# Database
POSTGRES_HOST=${DB_HOST}
POSTGRES_PORT=5432
POSTGRES_DB=${DB_NAME}
POSTGRES_USER=${DB_USER}
POSTGRES_PASSWORD=${DB_PASSWORD}

# Redis
REDIS_HOST=${REDIS_HOST}
REDIS_PORT=${REDIS_PORT}

# GCS
GCS_WORKSPACE_BUCKET=${WORKSPACE_BUCKET}
DEPLOY_BUCKET=${DEPLOY_BUCKET}

# Mail (SMTP)
MAIL_TRANSPORT=smtp
MAIL_FROM=admin@executespec.ai
SMTP_HOST=smtp.gmail.com
SMTP_PORT=587
SMTP_USERNAME=${SMTP_USERNAME}
SMTP_PASSWORD=${SMTP_PASSWORD}

# API Keys (loaded from GCS)
ANTHROPIC_API_KEY=${ANTHROPIC_API_KEY}
OPENAI_API_KEY=${OPENAI_API_KEY}
GOOGLE_API_KEY=${GOOGLE_API_KEY}
GITHUB_PAT=${GITHUB_PAT}

# GCP (for Secret Manager + runtime config)
GCP_PROJECT=${GCP_PROJECT}
GCP_REGION=${AR_REGION}

# Artifact Registry
AR_REPOSITORY=${AR_REPO}
AR_HOST=${AR_HOST}

# Contact JIRA
CONTACT_JIRA_BASE_URL=${CONTACT_JIRA_BASE_URL}
CONTACT_JIRA_EMAIL=${CONTACT_JIRA_EMAIL}
CONTACT_JIRA_API_TOKEN=${CONTACT_JIRA_API_TOKEN}
CONTACT_JIRA_PROJECT_KEY=${CONTACT_JIRA_PROJECT_KEY}

# App
SPRING_PROFILES_ACTIVE=${ES_ENV:-prod},gcp
CORS_ALLOWED_ORIGINS=${CORS_ORIGINS}
DASHBOARD_URL=${APP_PUBLIC_URL}
APP_BASE_URL=${APP_PUBLIC_URL}
AGENT_DEPLOYMENT_GCP_PROJECT=${GCP_PROJECT}
OTEL_SAMPLING_PROBABILITY=${OTEL_SAMPLING:-1.0}
JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
# -Djdk.lang.Process.launchMechanism=vfork — survive in-place JDK upgrades.
# The default posix_spawn launch mechanism forks via the on-disk `jspawnhelper`
# binary, which refuses to run when its version drifts from the running JVM
# (Ubuntu's unattended apt upgrades bump openjdk-21 in place under the live
# JVM). When that happens EVERY ProcessBuilder.start() — git workspace init,
# gcloud, docker — fails with "Failed to exec spawn helper", which fails every
# run. vfork bypasses jspawnhelper entirely, so a stale-minor JVM keeps working
# until its next restart. Keep this in lockstep with the env-patch in
# scripts/deploy-local.sh so operator-managed deployment applies it without a reboot.
JAVA_OPTS="-Xms4g -Xmx12g -XX:+UseG1GC -Djdk.lang.Process.launchMechanism=vfork"

# Preview VM deployment
PREVIEW_MODE=vm
PREVIEW_GATEWAY_IP=34.186.68.141
PREVIEW_GW_INTERNAL_IP=10.150.0.2
PREVIEW_SSH_KEY_PATH=/opt/app/preview-ssh-key
PREVIEW_SSH_USER=admin_executespec_ai
ENVEOF

chmod 600 "$ENV_FILE"
log "Environment file written to $ENV_FILE (MAIL_TRANSPORT=smtp)"

# ── 7. Systemd service ──────────────────────────────────────────────────────

log "Phase 7: Systemd service"

cat > /etc/systemd/system/executespec.service << 'SVCEOF'
[Unit]
Description=ExecuteSpec Application
After=network-online.target docker.service
Wants=network-online.target
Requires=docker.service

[Service]
Type=simple
User=root
WorkingDirectory=/opt/app
EnvironmentFile=/opt/app/executespec.env
ExecStart=/usr/bin/java $JAVA_OPTS -jar /opt/app/app.jar
Restart=always
RestartSec=30
StartLimitIntervalSec=300
StartLimitBurst=5
StandardOutput=journal
StandardError=journal
SyslogIdentifier=executespec

# Security hardening
NoNewPrivileges=false
ProtectSystem=false
ProtectHome=false

# Resource limits
LimitNOFILE=65535
LimitNPROC=65535

[Install]
WantedBy=multi-user.target
SVCEOF

systemctl daemon-reload
systemctl enable executespec
log "Systemd service configured"

# ── 8. Fetch latest JAR from GCS ────────────────────────────────────────────

log "Phase 8: Fetch application JAR"

CURRENT_SHA=""
if [ -n "$DEPLOY_BUCKET" ]; then
  CURRENT_SHA=$(gsutil cat "gs://${DEPLOY_BUCKET}/CURRENT_SHA" 2>/dev/null || echo "")
  if [ -n "$CURRENT_SHA" ]; then
    [[ "$CURRENT_SHA" =~ ^[0-9a-f]{40}$ ]] || { log "Invalid release pointer"; exit 1; }
    JAR_PATH="$RELEASES_DIR/app-${CURRENT_SHA}.jar"
    JAR_URI="gs://${DEPLOY_BUCKET}/releases/app-${CURRENT_SHA}.jar"
    EXPECTED_DIGEST=$(gcloud storage objects describe "$JAR_URI" --format='value(metadata.sha256)') || exit 1
    [[ "$EXPECTED_DIGEST" =~ ^[0-9a-f]{64}$ ]] || { log "Missing release digest"; exit 1; }
    if ! printf '%s  %s\n' "$EXPECTED_DIGEST" "$JAR_PATH" | sha256sum -c - >/dev/null 2>&1; then
      candidate=$(mktemp "$RELEASES_DIR/.candidate.XXXXXXXX") || exit 1
      if ! gsutil cp "$JAR_URI" "$candidate" ||
         ! printf '%s  %s\n' "$EXPECTED_DIGEST" "$candidate" | sha256sum -c -; then
        rm -f "$candidate"
        log "Could not verify selected release"
        exit 1
      fi
      chmod 644 "$candidate"
      mv -f "$candidate" "$JAR_PATH"
    fi
    ln -sfn "$JAR_PATH" "$APP_DIR/app.jar"
  else
    log "No CURRENT_SHA found in GCS — skipping JAR download (first deploy?)"
  fi
else
  log "No deploy bucket configured — skipping JAR download"
fi

if [ -z "$CURRENT_SHA" ] && { [ -e "$APP_DIR/app.jar" ] || [ -L "$APP_DIR/app.jar" ]; }; then
  log "Cannot verify existing application without a release pointer"
  exit 1
fi

# ── 8b. Sync design system files from GCS ───────────────────────────────────

log "Phase 8b: Design system files"

DESIGNS_DIR="/opt/executespec/designs/design-md"
mkdir -p "$DESIGNS_DIR"

if [ -n "$DEPLOY_BUCKET" ]; then
  DESIGNS_BUCKET="gs://${DEPLOY_BUCKET}/designs/design-md"
  if gsutil -q stat "${DESIGNS_BUCKET}/vercel/DESIGN.md" 2>/dev/null; then
    gsutil -m rsync -r "$DESIGNS_BUCKET" "$DESIGNS_DIR"
    log "Design systems synced: $(ls "$DESIGNS_DIR" | wc -l) directories"
  else
    log "No design files in GCS bucket — app will use fallback styling"
  fi
else
  log "No deploy bucket — skipping design system sync"
fi

# ── 9. Start the app ────────────────────────────────────────────────────────

log "Phase 9: Starting application"

if [ -f "$APP_DIR/app.jar" ]; then
  systemctl restart executespec
  log "Application started. Check: journalctl -u executespec -f"
else
  log "No app.jar found — waiting for first deployment via CI/CD"
fi

# ── 10. Docker cleanup cron ─────────────────────────────────────────────────

log "Phase 10: Docker cleanup cron"

cat > /etc/cron.daily/docker-cleanup << 'CRONEOF'
#!/bin/bash
# Clean up unused Docker resources (dangling images, stopped containers)
docker system prune -f --filter "until=24h" 2>/dev/null || true
CRONEOF
chmod +x /etc/cron.daily/docker-cleanup

# ── 11. Caddy reverse proxy for previews ────────────────────────────────────

log "Phase 11: Caddy reverse proxy"

if ! command -v caddy &>/dev/null; then
  log "Installing Caddy..."
  apt-get install -y -qq debian-keyring debian-archive-keyring apt-transport-https
  curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/gpg.key' | gpg --dearmor -o /usr/share/keyrings/caddy-stable-archive-keyring.gpg 2>/dev/null
  curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/debian.deb.txt' | tee /etc/apt/sources.list.d/caddy-stable.list >/dev/null
  apt-get update -qq
  apt-get install -y -qq caddy
fi
log "Caddy: $(caddy version 2>/dev/null || echo 'installed')"

# Write Caddy JSON config for preview routing.
# Caddy listens on :443 with Cloudflare Origin Certificate (no ACME needed).
# Both dev and * DNS records are Cloudflare-proxied (orange cloud).
# Cloudflare SSL mode = "Full" — Cloudflare terminates client TLS,
# then connects to Caddy over TLS using the origin cert.
# Preview routes are added dynamically via admin API (localhost:2019).
# dev.executespec.ai → Spring Boot :8080, preview-*.executespec.ai → Docker containers.
#
# Origin cert and key must be pre-provisioned at:
#   /etc/caddy/origin.pem      (certificate, owned by caddy:caddy)
#   /etc/caddy/origin-key.pem  (private key, owned by caddy:caddy, mode 640)
cat > /etc/caddy/config.json << 'CADDYEOF'
{
  "admin": {
    "listen": "localhost:2019"
  },
  "apps": {
    "http": {
      "servers": {
        "srv0": {
          "listen": [":443"],
          "routes": [
            {
              "match": [{"host": ["dev.executespec.ai"]}],
              "handle": [
                {
                  "handler": "reverse_proxy",
                  "upstreams": [{"dial": "localhost:8080"}],
                  "transport": {"protocol": "http"}
                }
              ],
              "terminal": true
            }
          ],
          "tls_connection_policies": [
            {
              "certificate_selection": {
                "any_tag": ["origin"]
              }
            }
          ]
        }
      }
    },
    "tls": {
      "certificates": {
        "load_files": [
          {
            "certificate": "/etc/caddy/origin.pem",
            "key": "/etc/caddy/origin-key.pem",
            "tags": ["origin"]
          }
        ]
      },
      "automation": {
        "policies": [
          {
            "subjects": ["*.executespec.ai", "executespec.ai"],
            "issuers": []
          }
        ]
      }
    }
  }
}
CADDYEOF

# Stop default Caddy service (uses Caddyfile), start with JSON config
systemctl stop caddy 2>/dev/null || true

# Create systemd override for Caddy to use JSON config
mkdir -p /etc/systemd/system/caddy.service.d
cat > /etc/systemd/system/caddy.service.d/override.conf << 'OVERRIDEEOF'
[Service]
ExecStart=
ExecStart=/usr/bin/caddy run --config /etc/caddy/config.json --resume --environ
OVERRIDEEOF

systemctl daemon-reload
systemctl enable caddy
systemctl restart caddy
log "Caddy configured with JSON config and started"

# ── Done ────────────────────────────────────────────────────────────────────

log "Startup script complete. Environment: ${ES_ENV:-unknown}"
