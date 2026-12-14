-- Finite native hooks. This schema shares the original Java business datasource.
CREATE TABLE IF NOT EXISTS plugin_native_event_pending (
 domain_id BIGINT NOT NULL, topic VARCHAR(64) NOT NULL, operation_id VARCHAR(128) NOT NULL,
 actor_id VARCHAR(128) NOT NULL, owner_id VARCHAR(128) NOT NULL, detail_json TEXT NOT NULL,
 created_at BIGINT NOT NULL, deadline_at BIGINT NOT NULL, binding_key VARCHAR(64) NOT NULL,
 state VARCHAR(24) NOT NULL DEFAULT 'PENDING', confirm_attempts INTEGER NOT NULL DEFAULT 0,
 fence BIGINT NOT NULL DEFAULT 0, lease_until BIGINT NOT NULL DEFAULT 0,
 next_check_at BIGINT NOT NULL DEFAULT 0, last_error VARCHAR(80), PRIMARY KEY(domain_id, topic),
 INDEX idx_plugin_native_pending_due (state,next_check_at,lease_until)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS plugin_native_event_version (
 domain_id BIGINT PRIMARY KEY, resource_version BIGINT NOT NULL
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS plugin_native_event_outbox (
 event_id VARCHAR(64) PRIMARY KEY, envelope_json TEXT NOT NULL,
 state VARCHAR(24) NOT NULL, attempts INTEGER NOT NULL, fence BIGINT NOT NULL,
 lease_until BIGINT NOT NULL, available_at BIGINT NOT NULL, created_at BIGINT NOT NULL,
 last_error VARCHAR(80), INDEX idx_plugin_native_outbox_due (state,available_at,lease_until)
) ENGINE=InnoDB;
