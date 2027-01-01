-- 会话版本、登录记录关联和通知投递租约
ALTER TABLE sys_user ADD session_epoch NUMBER(19) DEFAULT 1 NOT NULL;
ALTER TABLE sys_login_log ADD lock_key_hash VARCHAR2(128);
ALTER TABLE sys_notify_record ADD lease_owner VARCHAR2(128);
ALTER TABLE sys_notify_record ADD lease_until TIMESTAMP;
CREATE INDEX idx_notify_record_init ON sys_notify_record (status, create_time);
CREATE INDEX idx_notify_record_lease ON sys_notify_record (status, lease_until);

-- section: 租户数据源配置版本
ALTER TABLE sys_tenant_datasource ADD config_version NUMBER(19) DEFAULT 1 NOT NULL;

-- section: 单号按周期持久化分配号段
CREATE TABLE sys_serial_number_segment (
    serial_code VARCHAR2(64) NOT NULL,
    period_key  VARCHAR2(16) NOT NULL,
    max_id      NUMBER(19) NOT NULL,
    step_size   NUMBER(10) NOT NULL,
    update_time TIMESTAMP NOT NULL,
    PRIMARY KEY (serial_code, period_key)
);

-- section: AI 配额与账单精度
ALTER TABLE ai_quota MODIFY amount_limit NUMBER(18,6);
ALTER TABLE ai_quota MODIFY used_amount NUMBER(18,6);
ALTER TABLE ai_bill MODIFY amount NUMBER(18,6);
ALTER TABLE ai_message MODIFY amount NUMBER(18,6);

-- 只对有当期有效账单的启用配额对账。无账单、已到重置点、配置生效前的金额不参与回填。
UPDATE ai_quota
SET used_amount = COALESCE((
    SELECT SUM(b.amount) FROM ai_bill b
    WHERE b.tenant_id = ai_quota.tenant_id AND b.is_deleted = 0
      AND (ai_quota.create_time IS NULL OR b.call_time >= ai_quota.create_time)
      AND b.call_time <= CURRENT_TIMESTAMP
      AND b.call_time >= CASE ai_quota.period
          WHEN 'day' THEN TRUNC(SYSDATE, 'DD')
          WHEN 'week' THEN TRUNC(SYSDATE, 'IW')
          WHEN 'month' THEN TRUNC(SYSDATE, 'MM')
          WHEN 'year' THEN TRUNC(SYSDATE, 'YYYY')
      END
), used_amount)
WHERE status = 1 AND is_deleted = 0
  AND (reset_time IS NULL OR reset_time > CURRENT_TIMESTAMP);

-- section: AI 请求幂等与回复代次
ALTER TABLE ai_bill ADD request_id VARCHAR2(64);
CREATE UNIQUE INDEX uk_ai_bill_request ON ai_bill (CASE WHEN request_id IS NOT NULL THEN tenant_id END, request_id);
ALTER TABLE ai_message ADD generation_version NUMBER(19) DEFAULT 1 NOT NULL;
ALTER TABLE ai_message ADD cancel_requested NUMBER(1) DEFAULT 0 NOT NULL;
ALTER TABLE ai_message ADD owner_request_id VARCHAR2(64);
CREATE INDEX idx_ai_message_request ON ai_message (tenant_id, request_id);

-- section: AI 配额预留与到期回收
CREATE TABLE ai_quota_reservation (
    id NUMBER(19) PRIMARY KEY,
    tenant_id VARCHAR2(12) NOT NULL,
    request_id VARCHAR2(64) NOT NULL,
    reservation_status VARCHAR2(24) NOT NULL,
    estimated_tokens NUMBER(19) NOT NULL,
    actual_tokens NUMBER(19),
    estimated_amount NUMBER(18,6) NOT NULL,
    actual_amount NUMBER(18,6),
    quota_ids CLOB,
    settlement_payload CLOB,
    expire_at TIMESTAMP NOT NULL,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    is_deleted NUMBER(1) DEFAULT 0 NOT NULL,
    UNIQUE (tenant_id, request_id)
);
CREATE INDEX idx_ai_reservation_expiry ON ai_quota_reservation (reservation_status, expire_at);
