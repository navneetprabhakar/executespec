ALTER TABLE deployment ADD COLUMN cleanup_service_settled boolean NOT NULL DEFAULT false;
CREATE INDEX deployment_resource_lookup ON deployment(gcp_project, gcp_region, service_name);
