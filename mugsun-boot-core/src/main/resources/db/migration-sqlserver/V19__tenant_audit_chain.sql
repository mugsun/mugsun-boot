-- V19__tenant_audit_chain.sql (SQL Server 2022)
-- 千万级按租户分链等保审计哈希链：消灭全局单行 sys_oper_log_chain(id=1) 锁竞争

IF OBJECT_ID(N'dbo.sys_oper_log_tenant_chain', N'U') IS NULL
CREATE TABLE sys_oper_log_tenant_chain (
	tenant_id     NVARCHAR(32)  PRIMARY KEY,
	last_log_id   BIGINT        NOT NULL DEFAULT 0,
	last_hash     NVARCHAR(128) NOT NULL DEFAULT N'0',
	chain_count   BIGINT        NOT NULL DEFAULT 0,
	anchor_log_id BIGINT        NOT NULL DEFAULT 0,
	anchor_hash   NVARCHAR(128) NOT NULL DEFAULT N'0',
	update_time   DATETIME2     DEFAULT SYSDATETIME()
);
GO

INSERT INTO sys_oper_log_tenant_chain (tenant_id, last_log_id, last_hash, chain_count, anchor_log_id, anchor_hash, update_time)
SELECT
	CASE WHEN l.tenant_id IS NULL OR l.tenant_id = N'' THEN N'__ANON__' ELSE l.tenant_id END,
	l.id,
	l.record_hash,
	agg.cnt,
	0,
	N'0',
	SYSDATETIME()
FROM sys_oper_log l
INNER JOIN (
	SELECT
		CASE WHEN tenant_id IS NULL OR tenant_id = N'' THEN N'__ANON__' ELSE tenant_id END AS t_key,
		MAX(id) AS max_id,
		COUNT(*) AS cnt
	FROM sys_oper_log
	WHERE record_hash IS NOT NULL
	GROUP BY CASE WHEN tenant_id IS NULL OR tenant_id = N'' THEN N'__ANON__' ELSE tenant_id END
) agg ON l.id = agg.max_id
WHERE NOT EXISTS (
	SELECT 1 FROM sys_oper_log_tenant_chain c
	WHERE c.tenant_id = (CASE WHEN l.tenant_id IS NULL OR l.tenant_id = N'' THEN N'__ANON__' ELSE l.tenant_id END)
);
GO

INSERT INTO sys_oper_log_tenant_chain (tenant_id, last_log_id, last_hash, chain_count, anchor_log_id, anchor_hash, update_time)
SELECT N'000000', 0, N'0', 0, 0, N'0', SYSDATETIME()
WHERE NOT EXISTS (SELECT 1 FROM sys_oper_log_tenant_chain WHERE tenant_id = N'000000');
GO

INSERT INTO sys_oper_log_tenant_chain (tenant_id, last_log_id, last_hash, chain_count, anchor_log_id, anchor_hash, update_time)
SELECT N'__ANON__', 0, N'0', 0, 0, N'0', SYSDATETIME()
WHERE NOT EXISTS (SELECT 1 FROM sys_oper_log_tenant_chain WHERE tenant_id = N'__ANON__');
GO

IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_oper_log_tenant_chain_id' AND object_id = OBJECT_ID(N'dbo.sys_oper_log'))
	CREATE INDEX idx_oper_log_tenant_chain_id ON sys_oper_log (tenant_id, id);
GO
