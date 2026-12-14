CREATE TABLE IF NOT EXISTS kc_plugin_message_gate (id INT NOT NULL PRIMARY KEY);
INSERT IGNORE INTO kc_plugin_message_gate(id) VALUES(1);
CREATE TABLE IF NOT EXISTS kc_plugin_message_mailbox (actor_id BIGINT NOT NULL PRIMARY KEY, revision BIGINT NOT NULL);
CREATE TABLE IF NOT EXISTS kc_plugin_message_command (
 site_id VARCHAR(253) NOT NULL, actor_id BIGINT NOT NULL, operation_id VARBINARY(160) NOT NULL,
 action VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL, result_json TEXT NOT NULL, created_at BIGINT NOT NULL,
 PRIMARY KEY(site_id,actor_id,operation_id)
);
CREATE TABLE IF NOT EXISTS kc_plugin_message_plan (
 plan_id VARCHAR(36) NOT NULL PRIMARY KEY, site_id VARCHAR(253) NOT NULL, actor_id BIGINT NOT NULL, role_id BIGINT NOT NULL,
 plan_revision BIGINT NOT NULL, source_revision BIGINT NOT NULL, max_id BIGINT, target_count BIGINT NOT NULL,
 updated_total BIGINT NOT NULL, state VARCHAR(16) NOT NULL, expires_at BIGINT NOT NULL
);
