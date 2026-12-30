-- V19__tenant_audit_chain.sql (PostgreSQL / 金仓)
-- 千万级按租户分链等保审计哈希链：消灭全局单行 sys_oper_log_chain(id=1) 锁竞争，
-- 每租户独立行锁推进并缓存 last_hash 与保留期截断锚点；兼容存量 sys_oper_log_chain 与历史验链。

CREATE TABLE IF NOT EXISTS sys_oper_log_tenant_chain (
	tenant_id     VARCHAR(32)  PRIMARY KEY,
	last_log_id   BIGINT       NOT NULL DEFAULT 0,
	last_hash     VARCHAR(128) NOT NULL DEFAULT '0',
	chain_count   BIGINT       NOT NULL DEFAULT 0,
	anchor_log_id BIGINT       NOT NULL DEFAULT 0,
	anchor_hash   VARCHAR(128) NOT NULL DEFAULT '0',
	update_time   TIMESTAMP    DEFAULT CURRENT_TIMESTAMP
);

COMMENT ON TABLE  sys_oper_log_tenant_chain               IS '操作日志按租户分链链头与截断锚点（消灭全局单行锁热点）';
COMMENT ON COLUMN sys_oper_log_tenant_chain.tenant_id     IS '租户标识（匿名/无租户请求归入 __ANON__）';
COMMENT ON COLUMN sys_oper_log_tenant_chain.last_log_id   IS '该租户最新已签名操作日志主键 id';
COMMENT ON COLUMN sys_oper_log_tenant_chain.last_hash     IS '该租户最新已签名操作日志 SM3 record_hash（无记录为创世 0）';
COMMENT ON COLUMN sys_oper_log_tenant_chain.chain_count   IS '该租户累计入链审计条数';
COMMENT ON COLUMN sys_oper_log_tenant_chain.anchor_log_id IS '该租户最近一次保留期清理或删分区截断的最大日志 id';
COMMENT ON COLUMN sys_oper_log_tenant_chain.anchor_hash   IS '该租户截断边界 record_hash（全量验链自此续起，防删旧日志断链）';
COMMENT ON COLUMN sys_oper_log_tenant_chain.update_time   IS '链头最近推进时间';

-- 平滑回填存量已签名操作日志的各租户最新链头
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

-- 预置平台租户与匿名链头行（空库冷启即可直接行锁，无需首次竞争建行）
INSERT INTO sys_oper_log_tenant_chain (tenant_id, last_log_id, last_hash, chain_count, anchor_log_id, anchor_hash, update_time)
SELECT '000000', 0, '0', 0, 0, '0', CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM sys_oper_log_tenant_chain WHERE tenant_id = '000000');

INSERT INTO sys_oper_log_tenant_chain (tenant_id, last_log_id, last_hash, chain_count, anchor_log_id, anchor_hash, update_time)
SELECT '__ANON__', 0, '0', 0, 0, '0', CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM sys_oper_log_tenant_chain WHERE tenant_id = '__ANON__');

-- 支撑按 (tenant_id, id) 顺序独立验链与分区内每租户末条锚点提取（不与 V1 idx_oper_log_tenant_id(tenant_id, is_deleted, id DESC) 重叠）
CREATE INDEX IF NOT EXISTS idx_oper_log_tenant_chain_id ON sys_oper_log (tenant_id, id);
