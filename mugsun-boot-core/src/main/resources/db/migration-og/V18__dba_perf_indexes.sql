-- pg2og: manual
-- V18__dba_perf_indexes.sql (openGauss 6)
-- DBA 深度体检补齐：Warm-Flow 6 表核心索引、开放鉴权/RBAC 表达式软删唯一键、日志清理时间索引、AI/附件外键索引、回收 4 个严格冗余索引

-- ==================== 1. Warm-Flow 审批引擎（6 表 12 索引 + del_flag 空值归零） ====================
UPDATE flow_definition SET del_flag = '0' WHERE del_flag IS NULL;
UPDATE flow_node       SET del_flag = '0' WHERE del_flag IS NULL;
UPDATE flow_skip       SET del_flag = '0' WHERE del_flag IS NULL;
UPDATE flow_instance   SET del_flag = '0' WHERE del_flag IS NULL;
UPDATE flow_task       SET del_flag = '0' WHERE del_flag IS NULL;
UPDATE flow_his_task   SET del_flag = '0' WHERE del_flag IS NULL;
UPDATE flow_user       SET del_flag = '0' WHERE del_flag IS NULL;

CREATE INDEX IF NOT EXISTS idx_flow_def_code_pub     ON flow_definition (flow_code, del_flag, is_publish, id DESC);
CREATE INDEX IF NOT EXISTS idx_flow_node_def_code    ON flow_node (definition_id, del_flag, node_code);
CREATE INDEX IF NOT EXISTS idx_flow_skip_def_now     ON flow_skip (definition_id, del_flag, now_node_code);
CREATE INDEX IF NOT EXISTS idx_flow_inst_creator     ON flow_instance (create_by, del_flag, id DESC);
CREATE INDEX IF NOT EXISTS idx_flow_inst_def         ON flow_instance (definition_id, del_flag);
CREATE INDEX IF NOT EXISTS idx_flow_inst_tenant_st   ON flow_instance (tenant_id, del_flag, flow_status, id DESC);
CREATE INDEX IF NOT EXISTS idx_flow_inst_biz         ON flow_instance (business_id, del_flag);
CREATE INDEX IF NOT EXISTS idx_flow_task_inst        ON flow_task (instance_id, del_flag);
CREATE INDEX IF NOT EXISTS idx_flow_task_tenant_id   ON flow_task (tenant_id, del_flag, id DESC);
CREATE INDEX IF NOT EXISTS idx_flow_his_inst         ON flow_his_task (instance_id, del_flag, id);
CREATE INDEX IF NOT EXISTS idx_flow_his_approver     ON flow_his_task (approver, del_flag, node_type, create_time DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_flow_his_tenant_time  ON flow_his_task (tenant_id, del_flag, create_time DESC);
CREATE INDEX IF NOT EXISTS idx_flow_user_proc_type   ON flow_user (processed_by, type, del_flag, associated);

-- ==================== 2. 鉴权 / RBAC / 开放平台软删唯一与高频索引 ====================
CREATE UNIQUE INDEX IF NOT EXISTS uk_api_key_access_key      ON sys_api_key ((CASE WHEN is_deleted = 0 THEN access_key END));
CREATE INDEX        IF NOT EXISTS idx_api_key_tenant_id      ON sys_api_key (tenant_id, is_deleted, id DESC);
CREATE INDEX        IF NOT EXISTS idx_api_key_log_tenant_key ON sys_api_key_log (tenant_id, api_key_id, id DESC);
CREATE INDEX        IF NOT EXISTS idx_api_key_log_time       ON sys_api_key_log (create_time, id);
CREATE INDEX        IF NOT EXISTS idx_sms_code_phone_exp     ON sys_sms_code (phone, is_deleted, expire_time DESC);
CREATE UNIQUE INDEX IF NOT EXISTS uk_role_tenant_code        ON sys_role ((CASE WHEN is_deleted = 0 THEN tenant_id END), (CASE WHEN is_deleted = 0 THEN role_code END));
CREATE INDEX        IF NOT EXISTS idx_menu_parent_sort       ON sys_menu (parent_id, is_deleted, sort, id);
CREATE UNIQUE INDEX IF NOT EXISTS uk_role_api_scope          ON sys_role_api_scope ((CASE WHEN is_deleted = 0 THEN role_id END), (CASE WHEN is_deleted = 0 THEN api_scope_id END));
CREATE UNIQUE INDEX IF NOT EXISTS uk_top_menu_menu           ON sys_top_menu_menu ((CASE WHEN is_deleted = 0 THEN top_menu_id END), (CASE WHEN is_deleted = 0 THEN menu_id END));
CREATE UNIQUE INDEX IF NOT EXISTS uk_dict_biz_tenant_ck      ON sys_dict_biz ((CASE WHEN is_deleted = 0 THEN tenant_id END), (CASE WHEN is_deleted = 0 THEN code END), (CASE WHEN is_deleted = 0 THEN dict_key END));
CREATE INDEX        IF NOT EXISTS idx_user_oauth_user        ON sys_user_oauth (user_id, is_deleted);
CREATE INDEX        IF NOT EXISTS idx_dept_tenant_parent     ON sys_dept (tenant_id, is_deleted, parent_id);
CREATE INDEX        IF NOT EXISTS idx_oauth_log_t_cli_id     ON sys_oauth_log (tenant_id, client_id, id DESC);
CREATE INDEX        IF NOT EXISTS idx_oauth_log_time         ON sys_oauth_log (create_time, id);
CREATE INDEX        IF NOT EXISTS idx_rate_limit_log_t_id    ON sys_rate_limit_log (tenant_id, id DESC);
CREATE INDEX        IF NOT EXISTS idx_rate_limit_log_time    ON sys_rate_limit_log (create_time, id);

-- ==================== 3. 日志保留期分批清理时间索引 & 审计/附件/通知优化 ====================
CREATE INDEX IF NOT EXISTS idx_oper_log_create_time   ON sys_oper_log (create_time, id);
CREATE INDEX IF NOT EXISTS idx_error_log_create_time  ON sys_error_log (create_time, id);
CREATE INDEX IF NOT EXISTS idx_login_log_time         ON sys_login_log (login_time, id);
CREATE INDEX IF NOT EXISTS idx_usual_log_create_time  ON sys_usual_log (create_time, id);
CREATE INDEX IF NOT EXISTS idx_data_audit_biz         ON sys_data_audit (biz_table, is_deleted, biz_id, id DESC);
CREATE INDEX IF NOT EXISTS idx_data_audit_action_id   ON sys_data_audit (action, is_deleted, id DESC);
CREATE INDEX IF NOT EXISTS idx_data_audit_create_time ON sys_data_audit (create_time, id);
CREATE INDEX IF NOT EXISTS idx_attach_tenant_id       ON sys_attach (tenant_id, is_deleted, id DESC);
CREATE INDEX IF NOT EXISTS idx_feedback_user_id       ON sys_feedback (user_id, is_deleted, id DESC);
CREATE INDEX IF NOT EXISTS idx_feedback_attach        ON sys_feedback (attach_id, is_deleted);
CREATE INDEX IF NOT EXISTS idx_notice_scope_cover     ON sys_notice_scope (scope_id, is_deleted, scope_type, notice_id);
-- sys_notify_record (status, next_retry_time) 已由 V1 idx_notify_record_retry 覆盖；openGauss 复用 V1 索引避免同列冗余
CREATE INDEX IF NOT EXISTS idx_notify_record_time     ON sys_notify_record (create_time, id);

-- ==================== 4. AI 域高频外键与配额唯一约束 ====================
CREATE UNIQUE INDEX IF NOT EXISTS uk_ai_quota_tenant_period ON ai_quota ((CASE WHEN is_deleted = 0 THEN tenant_id END), (CASE WHEN is_deleted = 0 THEN period END));
CREATE INDEX        IF NOT EXISTS idx_ai_kb_seg_asset       ON ai_knowledge_segment (asset_id, is_deleted, seq);
CREATE INDEX        IF NOT EXISTS idx_ai_message_sess_id    ON ai_message (session_id, is_deleted, id DESC);
CREATE INDEX        IF NOT EXISTS idx_ai_app_run_t_app_id   ON ai_app_run (tenant_id, is_deleted, app_id, id DESC);
CREATE INDEX        IF NOT EXISTS idx_ai_app_tenant_id      ON ai_app (tenant_id, is_deleted, id DESC);
CREATE INDEX        IF NOT EXISTS idx_ai_kb_tenant_id       ON ai_knowledge (tenant_id, is_deleted, id DESC);
CREATE INDEX        IF NOT EXISTS idx_ai_ds_tenant_id       ON ai_datasource (tenant_id, is_deleted, id DESC);
CREATE INDEX        IF NOT EXISTS idx_ai_mcp_tenant_id      ON ai_mcp_tool (tenant_id, is_deleted, id DESC);
CREATE INDEX        IF NOT EXISTS idx_ai_dataset_tenant_id  ON ai_dataset (tenant_id, is_deleted, id DESC);

-- ==================== 5. 回收严格冗余与无效单值索引 ====================
DROP INDEX IF EXISTS idx_help_binding_route;
DROP INDEX IF EXISTS idx_role_dept_role;
DROP INDEX IF EXISTS idx_error_log_status;
DROP INDEX IF EXISTS idx_api_log_slow;
