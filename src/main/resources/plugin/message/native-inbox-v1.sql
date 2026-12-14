-- Only the bridge-owned command receipt/audit is new. Original message/sys_user tables remain native-owned.
CREATE TABLE IF NOT EXISTS kc_plugin_message_receipt (
  site_id VARCHAR(253) NOT NULL,
  actor_id BIGINT NOT NULL,
  operation_id VARBINARY(160) NOT NULL,
  message_id BIGINT NOT NULL,
  request_hash VARCHAR(64) NOT NULL,
  before_status VARCHAR(16) NOT NULL,
  result_json TEXT NOT NULL,
  created_at BIGINT NOT NULL,
  PRIMARY KEY(site_id,actor_id,operation_id)
);
