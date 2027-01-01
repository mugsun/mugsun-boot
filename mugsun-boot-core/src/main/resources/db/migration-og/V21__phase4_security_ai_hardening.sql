-- 会话版本、登录记录关联和通知投递租约
ALTER TABLE sys_user ADD COLUMN session_epoch BIGINT NOT NULL DEFAULT 1;
ALTER TABLE sys_login_log ADD COLUMN lock_key_hash VARCHAR(128);
ALTER TABLE sys_notify_record ADD COLUMN lease_owner VARCHAR(128);
ALTER TABLE sys_notify_record ADD COLUMN lease_until TIMESTAMP;
CREATE INDEX idx_notify_record_init ON sys_notify_record (status, create_time);
CREATE INDEX idx_notify_record_lease ON sys_notify_record (status, lease_until);

-- section: 租户数据源配置版本
ALTER TABLE sys_tenant_datasource ADD config_version BIGINT DEFAULT 1 NOT NULL;

-- section: 单号按周期持久化分配号段
CREATE TABLE sys_serial_number_segment (
    serial_code VARCHAR(64) NOT NULL,
    period_key  VARCHAR(16) NOT NULL,
    max_id      BIGINT NOT NULL,
    step_size   INT NOT NULL,
    update_time TIMESTAMP NOT NULL,
    PRIMARY KEY (serial_code, period_key)
);

-- section: AI 配额与账单精度
ALTER TABLE ai_quota ALTER COLUMN amount_limit TYPE NUMERIC(18,6);
ALTER TABLE ai_quota ALTER COLUMN used_amount TYPE NUMERIC(18,6);
ALTER TABLE ai_bill ALTER COLUMN amount TYPE NUMERIC(18,6);
ALTER TABLE ai_message ALTER COLUMN amount TYPE NUMERIC(18,6);

-- 只对有当期有效账单的启用配额对账。无账单、已到重置点、配置生效前的金额不参与回填。
UPDATE ai_quota
SET used_amount = COALESCE((
    SELECT SUM(b.amount) FROM ai_bill b
    WHERE b.tenant_id = ai_quota.tenant_id AND b.is_deleted = 0
      AND (ai_quota.create_time IS NULL OR b.call_time >= ai_quota.create_time)
      AND b.call_time <= CURRENT_TIMESTAMP
      AND b.call_time >= CASE ai_quota.period
          WHEN 'day' THEN DATE_TRUNC('day', CURRENT_TIMESTAMP)
          WHEN 'week' THEN DATE_TRUNC('week', CURRENT_TIMESTAMP)
          WHEN 'month' THEN DATE_TRUNC('month', CURRENT_TIMESTAMP)
          WHEN 'year' THEN DATE_TRUNC('year', CURRENT_TIMESTAMP)
      END
), used_amount)
WHERE status = 1 AND is_deleted = 0
  AND (reset_time IS NULL OR reset_time > CURRENT_TIMESTAMP);

-- section: AI 请求幂等与回复代次
ALTER TABLE ai_bill ADD request_id VARCHAR(64);
CREATE UNIQUE INDEX uk_ai_bill_request ON ai_bill (tenant_id, request_id);
ALTER TABLE ai_message ADD generation_version BIGINT DEFAULT 1 NOT NULL;
ALTER TABLE ai_message ADD cancel_requested INT DEFAULT 0 NOT NULL;
ALTER TABLE ai_message ADD owner_request_id VARCHAR(64);
CREATE INDEX idx_ai_message_request ON ai_message (tenant_id, request_id);

-- section: AI 配额预留与到期回收
CREATE TABLE ai_quota_reservation (
    id BIGINT PRIMARY KEY,
    tenant_id VARCHAR(12) NOT NULL,
    request_id VARCHAR(64) NOT NULL,
    reservation_status VARCHAR(24) NOT NULL,
    estimated_tokens BIGINT NOT NULL,
    actual_tokens BIGINT,
    estimated_amount NUMERIC(18,6) NOT NULL,
    actual_amount NUMERIC(18,6),
    quota_ids TEXT,
    settlement_payload TEXT,
    expire_at TIMESTAMP NOT NULL,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    is_deleted INT DEFAULT 0 NOT NULL,
    UNIQUE (tenant_id, request_id)
);
CREATE INDEX idx_ai_reservation_expiry ON ai_quota_reservation (reservation_status, expire_at);
