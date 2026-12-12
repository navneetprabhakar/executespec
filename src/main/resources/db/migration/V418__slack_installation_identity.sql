-- Resolve any existing duplicate org installations explicitly before upgrade.
CREATE UNIQUE INDEX slack_installation_org ON org_slack_integration(org_id);
ALTER TABLE org_slack_integration ADD COLUMN generation bigint NOT NULL DEFAULT 0;
CREATE TABLE slack_install_intent (
 nonce uuid PRIMARY KEY,
 org_id text NOT NULL,
 installer text NOT NULL,
 expires_at timestamptz NOT NULL
);
CREATE INDEX slack_install_expiry ON slack_install_intent(expires_at);
