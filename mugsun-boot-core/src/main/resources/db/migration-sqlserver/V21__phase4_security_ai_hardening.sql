-- 会话版本、登录记录关联和通知投递租约
ALTER TABLE sys_user ADD session_epoch BIGINT NOT NULL DEFAULT 1;
ALTER TABLE sys_login_log ADD lock_key_hash NVARCHAR(128);
ALTER TABLE sys_notify_record ADD lease_owner NVARCHAR(128);
ALTER TABLE sys_notify_record ADD lease_until DATETIME2;
GO
CREATE INDEX idx_notify_record_init ON sys_notify_record (status, create_time);
CREATE INDEX idx_notify_record_lease ON sys_notify_record (status, lease_until);
GO

-- section: 租户数据源配置版本
ALTER TABLE sys_tenant_datasource ADD config_version BIGINT NOT NULL DEFAULT 1;
GO

-- section: 单号按周期持久化分配号段
CREATE TABLE sys_serial_number_segment (
    serial_code NVARCHAR(64) NOT NULL,
    period_key  NVARCHAR(16) NOT NULL,
    max_id      BIGINT NOT NULL,
    step_size   INT NOT NULL,
    update_time DATETIME2 NOT NULL,
    PRIMARY KEY (serial_code, period_key)
);
GO

-- section: AI 配额与账单精度
DECLARE @default_name sysname;
SELECT @default_name = dc.name
FROM sys.default_constraints dc
JOIN sys.columns c ON c.object_id = dc.parent_object_id AND c.column_id = dc.parent_column_id
WHERE dc.parent_object_id = OBJECT_ID(N'ai_quota') AND c.name = N'used_amount';
IF @default_name IS NOT NULL
BEGIN
    DECLARE @drop_default NVARCHAR(512) =
        N'ALTER TABLE ai_quota DROP CONSTRAINT ' + QUOTENAME(@default_name);
    EXEC sys.sp_executesql @drop_default;
END;
GO
ALTER TABLE ai_quota ALTER COLUMN amount_limit DECIMAL(18,6) NULL;
GO
ALTER TABLE ai_quota ALTER COLUMN used_amount DECIMAL(18,6) NULL;
GO
ALTER TABLE ai_bill ALTER COLUMN amount DECIMAL(18,6) NULL;
GO
ALTER TABLE ai_message ALTER COLUMN amount DECIMAL(18,6) NULL;
GO
ALTER TABLE ai_quota ADD CONSTRAINT df_ai_quota_used_amount DEFAULT 0 FOR used_amount;
GO

-- 只对有当期有效账单的启用配额对账。无账单、已到重置点、配置生效前的金额不参与回填。
UPDATE ai_quota
SET used_amount = COALESCE((
    SELECT SUM(b.amount) FROM ai_bill b
    WHERE b.tenant_id = ai_quota.tenant_id AND b.is_deleted = 0
      AND (ai_quota.create_time IS NULL OR b.call_time >= ai_quota.create_time)
      AND b.call_time <= CURRENT_TIMESTAMP
      AND b.call_time >= CASE ai_quota.period
          WHEN 'day' THEN DATETRUNC(day, CURRENT_TIMESTAMP)
          WHEN 'week' THEN DATETRUNC(iso_week, CURRENT_TIMESTAMP)
          WHEN 'month' THEN DATETRUNC(month, CURRENT_TIMESTAMP)
          WHEN 'year' THEN DATETRUNC(year, CURRENT_TIMESTAMP)
      END
), used_amount)
WHERE status = 1 AND is_deleted = 0
  AND (reset_time IS NULL OR reset_time > CURRENT_TIMESTAMP);
GO

-- section: AI 请求幂等与回复代次
ALTER TABLE ai_bill ADD request_id NVARCHAR(64);
GO
CREATE UNIQUE INDEX uk_ai_bill_request ON ai_bill (tenant_id, request_id) WHERE request_id IS NOT NULL;
GO
ALTER TABLE ai_message ADD generation_version BIGINT NOT NULL DEFAULT 1;
GO
ALTER TABLE ai_message ADD cancel_requested INT NOT NULL DEFAULT 0;
GO
ALTER TABLE ai_message ADD owner_request_id NVARCHAR(64);
GO
CREATE INDEX idx_ai_message_request ON ai_message (tenant_id, request_id);
GO

-- section: AI 配额预留与到期回收
CREATE TABLE ai_quota_reservation (
    id BIGINT PRIMARY KEY,
    tenant_id NVARCHAR(12) NOT NULL,
    request_id NVARCHAR(64) NOT NULL,
    reservation_status NVARCHAR(24) NOT NULL,
    estimated_tokens BIGINT NOT NULL,
    actual_tokens BIGINT,
    estimated_amount DECIMAL(18,6) NOT NULL,
    actual_amount DECIMAL(18,6),
    quota_ids NVARCHAR(MAX),
    settlement_payload NVARCHAR(MAX),
    expire_at DATETIME2 NOT NULL,
    create_time DATETIME2 NOT NULL,
    update_time DATETIME2 NOT NULL,
    is_deleted INT NOT NULL DEFAULT 0,
    UNIQUE (tenant_id, request_id)
);
GO
CREATE INDEX idx_ai_reservation_expiry ON ai_quota_reservation (reservation_status, expire_at);
GO
