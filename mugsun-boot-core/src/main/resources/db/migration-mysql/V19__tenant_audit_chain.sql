-- V19__tenant_audit_chain.sql (MySQL 8)
-- 千万级按租户分链等保审计哈希链：消灭全局单行 sys_oper_log_chain(id=1) 锁竞争

CREATE TABLE IF NOT EXISTS sys_oper_log_tenant_chain (
	tenant_id     VARCHAR(32)  PRIMARY KEY COMMENT '租户标识（匿名/无租户请求归入 __ANON__）',
	last_log_id   BIGINT       NOT NULL DEFAULT 0 COMMENT '该租户最新已签名操作日志主键 id',
	last_hash     VARCHAR(128) NOT NULL DEFAULT '0' COMMENT '该租户最新已签名操作日志 SM3 record_hash',
	chain_count   BIGINT       NOT NULL DEFAULT 0 COMMENT '该租户累计入链审计条数',
	anchor_log_id BIGINT       NOT NULL DEFAULT 0 COMMENT '该租户最近一次保留期清理截断的最大日志 id',
	anchor_hash   VARCHAR(128) NOT NULL DEFAULT '0' COMMENT '该租户截断边界 record_hash',
	update_time   DATETIME     DEFAULT CURRENT_TIMESTAMP COMMENT '链头最近推进时间'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='操作日志按租户分链链头与截断锚点';

INSERT INTO sys_oper_log_tenant_chain (tenant_id, last_log_id, last_hash, chain_count, anchor_log_id, anchor_hash, update_time)
SELECT
	CASE WHEN l.tenant_id IS NULL OR l.tenant_id = '' THEN '__ANON__' ELSE l.tenant_id END,
	l.id,
	l.record_hash,
	agg.cnt,
	0,
	'0',
	CURRENT_TIMESTAMP
FROM sys_oper_log l
INNER JOIN (
	SELECT
		CASE WHEN tenant_id IS NULL OR tenant_id = '' THEN '__ANON__' ELSE tenant_id END AS t_key,
		MAX(id) AS max_id,
		COUNT(*) AS cnt
	FROM sys_oper_log
	WHERE record_hash IS NOT NULL
	GROUP BY CASE WHEN tenant_id IS NULL OR tenant_id = '' THEN '__ANON__' ELSE tenant_id END
) agg ON l.id = agg.max_id
WHERE NOT EXISTS (
	SELECT 1 FROM sys_oper_log_tenant_chain c
	WHERE c.tenant_id = (CASE WHEN l.tenant_id IS NULL OR l.tenant_id = '' THEN '__ANON__' ELSE l.tenant_id END)
);

INSERT INTO sys_oper_log_tenant_chain (tenant_id, last_log_id, last_hash, chain_count, anchor_log_id, anchor_hash, update_time)
SELECT '000000', 0, '0', 0, 0, '0', CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM sys_oper_log_tenant_chain WHERE tenant_id = '000000');

INSERT INTO sys_oper_log_tenant_chain (tenant_id, last_log_id, last_hash, chain_count, anchor_log_id, anchor_hash, update_time)
SELECT '__ANON__', 0, '0', 0, 0, '0', CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM sys_oper_log_tenant_chain WHERE tenant_id = '__ANON__');

CREATE INDEX idx_oper_log_tenant_chain_id ON sys_oper_log (tenant_id, id);
