-- =============================================================================
-- scripts/pg-enable-log-partitions.sql (PostgreSQL 14+ / 16 生产 DBA 标准脚本)
--
-- 用途：在不修改已发布不可变 Flyway 基线 V1__baseline.sql 的前提下，将 5 张千万级高频
--       日志表在线切换为 PostgreSQL 原生按月声明式范围分区表（PARTITION BY RANGE）：
--         1. sys_api_log   (按 create_time 按月分区)
--         2. sys_error_log (按 create_time 按月分区)
--         3. sys_oper_log  (按 create_time 按月分区，保留 V19 按租户分链索引)
--         4. sys_login_log (按 login_time  按月分区)
--         5. sys_usual_log (按 create_time 按月分区)
--
-- 特性：
--   - 完全幂等：已为分区表（relkind = 'p'）时自动跳过；
--   - 零数据丢失：自动按当月前 3 个月 ~ 未来 3 个月建月分区 + *_default 兜底分区并迁移存量数据；
--   - 可快速回滚：旧表重命名为 <table>_legacy_backup（确认线上无误后再由 DBA 手工 DROP）；
--   - 与应用无缝协同：切换后 mugsun-boot 内置 LogPartitionManager 自动探测 relkind='p'，
--     启动及每月自动预建未来 3 个月分区，保留期清理直接毫秒级 DROP TABLE 过期整月分区
--     （对 sys_oper_log 删前自动先持久化每租户最新哈希锚点至 sys_oper_log_tenant_chain）。
--
-- 执行方式（建议维护窗口内执行）：
--   psql -U mugsun -d mugsun -v ON_ERROR_STOP=1 -f scripts/pg-enable-log-partitions.sql
-- =============================================================================

-- 工具函数：幂等为指定分区父表预建 [当月-3 .. 当月+3] 月度分区 + default 兜底分区
CREATE OR REPLACE PROCEDURE _mugsun_create_monthly_partitions(
	p_parent TEXT,
	p_months_back INT DEFAULT 3,
	p_months_ahead INT DEFAULT 3
)
LANGUAGE plpgsql
AS $$
DECLARE
	v_base   DATE := date_trunc('month', CURRENT_DATE)::DATE;
	v_offset INT;
	v_start  DATE;
	v_end    DATE;
	v_part   TEXT;
BEGIN
	FOR v_offset IN -p_months_back .. p_months_ahead LOOP
		v_start := (v_base + (v_offset || ' month')::INTERVAL)::DATE;
		v_end   := (v_start + INTERVAL '1 month')::DATE;
		v_part  := format('%s_%s', p_parent, to_char(v_start, 'YYYY_MM'));
		EXECUTE format(
			'CREATE TABLE IF NOT EXISTS %I PARTITION OF %I FOR VALUES FROM (%L) TO (%L)',
			v_part, p_parent,
			to_char(v_start, 'YYYY-MM-DD') || ' 00:00:00',
			to_char(v_end,   'YYYY-MM-DD') || ' 00:00:00'
		);
	END LOOP;
	EXECUTE format('CREATE TABLE IF NOT EXISTS %I PARTITION OF %I DEFAULT', p_parent || '_default', p_parent);
END;
$$;

-- 工具函数：将旧普通表及其索引重命名为 *_legacy_backup，避免与新分区表索引名冲突
CREATE OR REPLACE PROCEDURE _mugsun_archive_legacy_table(p_table TEXT)
LANGUAGE plpgsql
AS $$
DECLARE
	v_backup TEXT := p_table || '_legacy_backup';
	v_idx    RECORD;
BEGIN
	FOR v_idx IN
		SELECT c.relname AS idx_name
		FROM pg_index i
		JOIN pg_class t ON t.oid = i.indrelid
		JOIN pg_namespace n ON n.oid = t.relnamespace
		JOIN pg_class c ON c.oid = i.indexrelid
		WHERE n.nspname = current_schema()
		  AND t.relname = p_table
		  AND NOT i.indisprimary
	LOOP
		EXECUTE format('ALTER INDEX %I RENAME TO %I', v_idx.idx_name, v_idx.idx_name || '_legacy_bak');
	END LOOP;
	EXECUTE format('ALTER TABLE %I RENAME TO %I', p_table, v_backup);
END;
$$;

-- ==================== 1. sys_api_log ====================
DO $$
DECLARE
	v_relkind CHAR;
BEGIN
	SELECT c.relkind INTO v_relkind
	FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
	WHERE n.nspname = current_schema() AND c.relname = 'sys_api_log';

	IF v_relkind = 'p' THEN
		RAISE NOTICE 'sys_api_log 已是原生分区表，跳过';
		RETURN;
	ELSIF v_relkind IS NULL THEN
		RAISE NOTICE 'sys_api_log 不存在，跳过';
		RETURN;
	END IF;

	CREATE TABLE sys_api_log_part (
		id             BIGINT       NOT NULL,
		trace_id       VARCHAR(64),
		title          VARCHAR(255),
		method         VARCHAR(255),
		request_method VARCHAR(8),
		request_uri    VARCHAR(512),
		ip             VARCHAR(64),
		user_agent     VARCHAR(512),
		operator       VARCHAR(64),
		tenant_id      VARCHAR(12),
		status         INT,
		duration       BIGINT,
		slow           INT          NOT NULL DEFAULT 0,
		params         TEXT,
		error_msg      VARCHAR(512),
		create_time    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
		update_time    TIMESTAMP,
		is_deleted     INT          NOT NULL DEFAULT 0,
		PRIMARY KEY (id, create_time)
	) PARTITION BY RANGE (create_time);

	CALL _mugsun_create_monthly_partitions('sys_api_log_part', 3, 3);

	INSERT INTO sys_api_log_part (
		id, trace_id, title, method, request_method, request_uri, ip, user_agent, operator,
		tenant_id, status, duration, slow, params, error_msg, create_time, update_time, is_deleted
	)
	SELECT
		id, trace_id, title, method, request_method, request_uri, ip, user_agent, operator,
		tenant_id, status, duration, slow, params, error_msg, COALESCE(create_time, CURRENT_TIMESTAMP),
		update_time, is_deleted
	FROM sys_api_log;

	CALL _mugsun_archive_legacy_table('sys_api_log');
	ALTER TABLE sys_api_log_part RENAME TO sys_api_log;

	-- 重命名子分区使其以正式父表名 sys_api_log_YYYY_MM / sys_api_log_default 开头
	DECLARE
		v_child RECORD;
	BEGIN
		FOR v_child IN
			SELECT c.relname AS child_name
			FROM pg_inherits i
			JOIN pg_class p ON p.oid = i.inhparent
			JOIN pg_namespace pn ON pn.oid = p.relnamespace
			JOIN pg_class c ON c.oid = i.inhrelid
			WHERE pn.nspname = current_schema() AND p.relname = 'sys_api_log'
		LOOP
			EXECUTE format('ALTER TABLE %I RENAME TO %I',
				v_child.child_name, replace(v_child.child_name, 'sys_api_log_part_', 'sys_api_log_'));
		END LOOP;
	END;

	CREATE INDEX idx_api_log_trace     ON sys_api_log (trace_id);
	CREATE INDEX idx_api_log_time      ON sys_api_log (create_time);
	CREATE INDEX idx_api_log_tenant_id ON sys_api_log (tenant_id, is_deleted, id DESC);
	RAISE NOTICE 'sys_api_log 已切换为按月范围分区表（旧表留存于 sys_api_log_legacy_backup）';
END;
$$;

-- ==================== 2. sys_error_log ====================
DO $$
DECLARE
	v_relkind CHAR;
BEGIN
	SELECT c.relkind INTO v_relkind
	FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
	WHERE n.nspname = current_schema() AND c.relname = 'sys_error_log';

	IF v_relkind = 'p' OR v_relkind IS NULL THEN
		RAISE NOTICE 'sys_error_log 跳过（relkind=%）', COALESCE(v_relkind::TEXT, 'NULL');
		RETURN;
	END IF;

	CREATE TABLE sys_error_log_part (
		id              BIGINT        NOT NULL,
		trace_id        VARCHAR(64),
		request_uri     VARCHAR(512),
		request_method  VARCHAR(8),
		operator        VARCHAR(64),
		tenant_id       VARCHAR(12),
		exception_class VARCHAR(512),
		message         VARCHAR(1024),
		location_class  VARCHAR(255),
		location_file   VARCHAR(255),
		location_method VARCHAR(255),
		location_line   INT,
		stacktrace      TEXT,
		status          INT           NOT NULL DEFAULT 0,
		handle_user     VARCHAR(64),
		handle_note     VARCHAR(512),
		handle_time     TIMESTAMP,
		create_time     TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
		update_time     TIMESTAMP,
		is_deleted      INT           NOT NULL DEFAULT 0,
		PRIMARY KEY (id, create_time)
	) PARTITION BY RANGE (create_time);

	CALL _mugsun_create_monthly_partitions('sys_error_log_part', 3, 3);

	INSERT INTO sys_error_log_part (
		id, trace_id, request_uri, request_method, operator, tenant_id, exception_class, message,
		location_class, location_file, location_method, location_line, stacktrace, status,
		handle_user, handle_note, handle_time, create_time, update_time, is_deleted
	)
	SELECT
		id, trace_id, request_uri, request_method, operator, tenant_id, exception_class, message,
		location_class, location_file, location_method, location_line, stacktrace, status,
		handle_user, handle_note, handle_time, COALESCE(create_time, CURRENT_TIMESTAMP), update_time, is_deleted
	FROM sys_error_log;

	CALL _mugsun_archive_legacy_table('sys_error_log');
	ALTER TABLE sys_error_log_part RENAME TO sys_error_log;

	DECLARE
		v_child RECORD;
	BEGIN
		FOR v_child IN
			SELECT c.relname AS child_name
			FROM pg_inherits i
			JOIN pg_class p ON p.oid = i.inhparent
			JOIN pg_namespace pn ON pn.oid = p.relnamespace
			JOIN pg_class c ON c.oid = i.inhrelid
			WHERE pn.nspname = current_schema() AND p.relname = 'sys_error_log'
		LOOP
			EXECUTE format('ALTER TABLE %I RENAME TO %I',
				v_child.child_name, replace(v_child.child_name, 'sys_error_log_part_', 'sys_error_log_'));
		END LOOP;
	END;

	CREATE INDEX idx_error_log_trace         ON sys_error_log (trace_id);
	CREATE INDEX idx_error_log_tenant_del_id ON sys_error_log (tenant_id, is_deleted, id DESC);
	CREATE INDEX idx_error_log_create_time   ON sys_error_log (create_time, id);
	RAISE NOTICE 'sys_error_log 已切换为按月范围分区表（旧表留存于 sys_error_log_legacy_backup）';
END;
$$;

-- ==================== 3. sys_oper_log ====================
DO $$
DECLARE
	v_relkind CHAR;
BEGIN
	SELECT c.relkind INTO v_relkind
	FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
	WHERE n.nspname = current_schema() AND c.relname = 'sys_oper_log';

	IF v_relkind = 'p' OR v_relkind IS NULL THEN
		RAISE NOTICE 'sys_oper_log 跳过（relkind=%）', COALESCE(v_relkind::TEXT, 'NULL');
		RETURN;
	END IF;

	CREATE TABLE sys_oper_log_part (
		id             BIGINT       NOT NULL,
		title          VARCHAR(128),
		method         VARCHAR(255),
		request_method VARCHAR(16),
		request_uri    VARCHAR(255),
		operator       VARCHAR(64),
		ip             VARCHAR(64),
		params         TEXT,
		duration       BIGINT,
		status         INT,
		error_msg      TEXT,
		create_time    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
		update_time    TIMESTAMP,
		is_deleted     INT          NOT NULL DEFAULT 0,
		tenant_id      VARCHAR(12),
		prev_hash      VARCHAR(64),
		record_hash    VARCHAR(64),
		sign           TEXT,
		chain_prev     VARCHAR(64),
		PRIMARY KEY (id, create_time)
	) PARTITION BY RANGE (create_time);

	CALL _mugsun_create_monthly_partitions('sys_oper_log_part', 6, 3);

	INSERT INTO sys_oper_log_part (
		id, title, method, request_method, request_uri, operator, ip, params, duration, status,
		error_msg, create_time, update_time, is_deleted, tenant_id, prev_hash, record_hash, sign, chain_prev
	)
	SELECT
		id, title, method, request_method, request_uri, operator, ip, params, duration, status,
		error_msg, COALESCE(create_time, CURRENT_TIMESTAMP), update_time, is_deleted,
		tenant_id, prev_hash, record_hash, sign, chain_prev
	FROM sys_oper_log;

	CALL _mugsun_archive_legacy_table('sys_oper_log');
	ALTER TABLE sys_oper_log_part RENAME TO sys_oper_log;

	DECLARE
		v_child RECORD;
	BEGIN
		FOR v_child IN
			SELECT c.relname AS child_name
			FROM pg_inherits i
			JOIN pg_class p ON p.oid = i.inhparent
			JOIN pg_namespace pn ON pn.oid = p.relnamespace
			JOIN pg_class c ON c.oid = i.inhrelid
			WHERE pn.nspname = current_schema() AND p.relname = 'sys_oper_log'
		LOOP
			EXECUTE format('ALTER TABLE %I RENAME TO %I',
				v_child.child_name, replace(v_child.child_name, 'sys_oper_log_part_', 'sys_oper_log_'));
		END LOOP;
	END;

	CREATE INDEX idx_oper_log_tenant_id         ON sys_oper_log (tenant_id, is_deleted, id DESC);
	CREATE INDEX idx_oper_log_tenant_time       ON sys_oper_log (tenant_id, is_deleted, create_time DESC);
	CREATE INDEX idx_oper_log_tenant_op_id      ON sys_oper_log (tenant_id, is_deleted, operator, id DESC);
	CREATE INDEX idx_oper_log_create_time       ON sys_oper_log (create_time, id);
	CREATE INDEX idx_oper_log_tenant_chain_id   ON sys_oper_log (tenant_id, id);
	-- PG 分区表唯一索引必须包含分区键；同租户并发写由 sys_oper_log_tenant_chain 行锁严格串行
	CREATE UNIQUE INDEX uk_oper_log_chain_prev  ON sys_oper_log (chain_prev, create_time);
	RAISE NOTICE 'sys_oper_log 已切换为按月范围分区表（旧表留存于 sys_oper_log_legacy_backup）';
END;
$$;

-- ==================== 4. sys_login_log ====================
DO $$
DECLARE
	v_relkind CHAR;
BEGIN
	SELECT c.relkind INTO v_relkind
	FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
	WHERE n.nspname = current_schema() AND c.relname = 'sys_login_log';

	IF v_relkind = 'p' OR v_relkind IS NULL THEN
		RAISE NOTICE 'sys_login_log 跳过（relkind=%）', COALESCE(v_relkind::TEXT, 'NULL');
		RETURN;
	END IF;

	CREATE TABLE sys_login_log_part (
		id             BIGINT       NOT NULL,
		tenant_id      VARCHAR(12),
		username       VARCHAR(64)  NOT NULL,
		ip             VARCHAR(64),
		status         INT          NOT NULL DEFAULT 1,
		msg            VARCHAR(255),
		login_time     TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
		create_time    TIMESTAMP,
		update_time    TIMESTAMP,
		is_deleted     INT          NOT NULL DEFAULT 0,
		user_agent     VARCHAR(512),
		device         VARCHAR(32),
		browser        VARCHAR(64),
		os             VARCHAR(64),
		login_location VARCHAR(128),
		grant_type     VARCHAR(32),
		PRIMARY KEY (id, login_time)
	) PARTITION BY RANGE (login_time);

	CALL _mugsun_create_monthly_partitions('sys_login_log_part', 6, 3);

	INSERT INTO sys_login_log_part (
		id, tenant_id, username, ip, status, msg, login_time, create_time, update_time, is_deleted,
		user_agent, device, browser, os, login_location, grant_type
	)
	SELECT
		id, tenant_id, username, ip, status, msg, COALESCE(login_time, create_time, CURRENT_TIMESTAMP),
		create_time, update_time, is_deleted, user_agent, device, browser, os, login_location, grant_type
	FROM sys_login_log;

	CALL _mugsun_archive_legacy_table('sys_login_log');
	ALTER TABLE sys_login_log_part RENAME TO sys_login_log;

	DECLARE
		v_child RECORD;
	BEGIN
		FOR v_child IN
			SELECT c.relname AS child_name
			FROM pg_inherits i
			JOIN pg_class p ON p.oid = i.inhparent
			JOIN pg_namespace pn ON pn.oid = p.relnamespace
			JOIN pg_class c ON c.oid = i.inhrelid
			WHERE pn.nspname = current_schema() AND p.relname = 'sys_login_log'
		LOOP
			EXECUTE format('ALTER TABLE %I RENAME TO %I',
				v_child.child_name, replace(v_child.child_name, 'sys_login_log_part_', 'sys_login_log_'));
		END LOOP;
	END;

	CREATE INDEX idx_login_log_id            ON sys_login_log (is_deleted, id DESC);
	CREATE INDEX idx_login_log_tenant_del_id ON sys_login_log (tenant_id, is_deleted, id DESC);
	CREATE INDEX idx_login_log_time          ON sys_login_log (login_time, id);
	RAISE NOTICE 'sys_login_log 已切换为按月范围分区表（旧表留存于 sys_login_log_legacy_backup）';
END;
$$;

-- ==================== 5. sys_usual_log ====================
DO $$
DECLARE
	v_relkind CHAR;
BEGIN
	SELECT c.relkind INTO v_relkind
	FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
	WHERE n.nspname = current_schema() AND c.relname = 'sys_usual_log';

	IF v_relkind = 'p' OR v_relkind IS NULL THEN
		RAISE NOTICE 'sys_usual_log 跳过（relkind=%）', COALESCE(v_relkind::TEXT, 'NULL');
		RETURN;
	END IF;

	CREATE TABLE sys_usual_log_part (
		id          BIGINT        NOT NULL,
		tenant_id   VARCHAR(12),
		log_level   VARCHAR(16)   NOT NULL,
		log_id      VARCHAR(64),
		log_data    VARCHAR(1000),
		request_uri VARCHAR(255),
		method      VARCHAR(16),
		remote_ip   VARCHAR(64),
		user_agent  VARCHAR(512),
		create_time TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
		update_time TIMESTAMP,
		is_deleted  INT           NOT NULL DEFAULT 0,
		PRIMARY KEY (id, create_time)
	) PARTITION BY RANGE (create_time);

	CALL _mugsun_create_monthly_partitions('sys_usual_log_part', 3, 3);

	INSERT INTO sys_usual_log_part (
		id, tenant_id, log_level, log_id, log_data, request_uri, method, remote_ip, user_agent,
		create_time, update_time, is_deleted
	)
	SELECT
		id, tenant_id, log_level, log_id, log_data, request_uri, method, remote_ip, user_agent,
		COALESCE(create_time, CURRENT_TIMESTAMP), update_time, is_deleted
	FROM sys_usual_log;

	CALL _mugsun_archive_legacy_table('sys_usual_log');
	ALTER TABLE sys_usual_log_part RENAME TO sys_usual_log;

	DECLARE
		v_child RECORD;
	BEGIN
		FOR v_child IN
			SELECT c.relname AS child_name
			FROM pg_inherits i
			JOIN pg_class p ON p.oid = i.inhparent
			JOIN pg_namespace pn ON pn.oid = p.relnamespace
			JOIN pg_class c ON c.oid = i.inhrelid
			WHERE pn.nspname = current_schema() AND p.relname = 'sys_usual_log'
		LOOP
			EXECUTE format('ALTER TABLE %I RENAME TO %I',
				v_child.child_name, replace(v_child.child_name, 'sys_usual_log_part_', 'sys_usual_log_'));
		END LOOP;
	END;

	CREATE INDEX idx_usual_log_tenant_del_id ON sys_usual_log (tenant_id, is_deleted, id DESC);
	CREATE INDEX idx_usual_log_create_time   ON sys_usual_log (create_time, id);
	RAISE NOTICE 'sys_usual_log 已切换为按月范围分区表（旧表留存于 sys_usual_log_legacy_backup）';
END;
$$;

-- 清理临时辅助存储过程
DROP PROCEDURE IF EXISTS _mugsun_create_monthly_partitions(TEXT, INT, INT);
DROP PROCEDURE IF EXISTS _mugsun_archive_legacy_table(TEXT);

-- 验证：确认 5 张日志表均已切换为 relkind='p'，确认业务稳定后可由 DBA 手工清理 *_legacy_backup
-- DROP TABLE IF EXISTS sys_api_log_legacy_backup, sys_error_log_legacy_backup, sys_oper_log_legacy_backup, sys_login_log_legacy_backup, sys_usual_log_legacy_backup;
SELECT c.relname, c.relkind, COUNT(i.inhrelid) AS partition_count
FROM pg_class c
JOIN pg_namespace n ON n.oid = c.relnamespace
LEFT JOIN pg_inherits i ON i.inhparent = c.oid
WHERE n.nspname = current_schema()
  AND c.relname IN ('sys_api_log', 'sys_error_log', 'sys_oper_log', 'sys_login_log', 'sys_usual_log')
GROUP BY c.relname, c.relkind
ORDER BY c.relname;
