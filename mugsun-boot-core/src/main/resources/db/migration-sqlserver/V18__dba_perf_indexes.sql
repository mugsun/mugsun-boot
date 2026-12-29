-- pg2sqlserver: manual
-- V18__dba_perf_indexes.sql (SQL Server 2022)
-- DBA 深度体检补齐：Warm-Flow 6 表核心索引、开放鉴权/RBAC 筛选唯一索引、日志清理时间索引、AI/附件外键索引、回收 4 个严格冗余索引

-- ==================== 1. Warm-Flow 审批引擎（6 表 12 索引 + del_flag 空值归零） ====================
UPDATE flow_definition SET del_flag = '0' WHERE del_flag IS NULL;
UPDATE flow_node       SET del_flag = '0' WHERE del_flag IS NULL;
UPDATE flow_skip       SET del_flag = '0' WHERE del_flag IS NULL;
UPDATE flow_instance   SET del_flag = '0' WHERE del_flag IS NULL;
UPDATE flow_task       SET del_flag = '0' WHERE del_flag IS NULL;
UPDATE flow_his_task   SET del_flag = '0' WHERE del_flag IS NULL;
UPDATE flow_user       SET del_flag = '0' WHERE del_flag IS NULL;
GO

IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_flow_def_code_pub' AND object_id = OBJECT_ID(N'dbo.flow_definition'))
    CREATE INDEX idx_flow_def_code_pub ON flow_definition (flow_code, is_publish, id DESC) WHERE del_flag = '0';
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_flow_node_def_code' AND object_id = OBJECT_ID(N'dbo.flow_node'))
    CREATE INDEX idx_flow_node_def_code ON flow_node (definition_id, node_code) WHERE del_flag = '0';
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_flow_skip_def_now' AND object_id = OBJECT_ID(N'dbo.flow_skip'))
    CREATE INDEX idx_flow_skip_def_now ON flow_skip (definition_id, now_node_code) WHERE del_flag = '0';
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_flow_inst_creator' AND object_id = OBJECT_ID(N'dbo.flow_instance'))
    CREATE INDEX idx_flow_inst_creator ON flow_instance (create_by, id DESC) WHERE del_flag = '0';
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_flow_inst_def' AND object_id = OBJECT_ID(N'dbo.flow_instance'))
    CREATE INDEX idx_flow_inst_def ON flow_instance (definition_id) WHERE del_flag = '0';
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_flow_inst_tenant_st' AND object_id = OBJECT_ID(N'dbo.flow_instance'))
    CREATE INDEX idx_flow_inst_tenant_st ON flow_instance (tenant_id, flow_status, id DESC) WHERE del_flag = '0';
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_flow_inst_biz' AND object_id = OBJECT_ID(N'dbo.flow_instance'))
    CREATE INDEX idx_flow_inst_biz ON flow_instance (business_id) WHERE del_flag = '0';
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_flow_task_inst' AND object_id = OBJECT_ID(N'dbo.flow_task'))
    CREATE INDEX idx_flow_task_inst ON flow_task (instance_id) WHERE del_flag = '0';
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_flow_task_tenant_id' AND object_id = OBJECT_ID(N'dbo.flow_task'))
    CREATE INDEX idx_flow_task_tenant_id ON flow_task (tenant_id, id DESC) WHERE del_flag = '0';
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_flow_his_inst' AND object_id = OBJECT_ID(N'dbo.flow_his_task'))
    CREATE INDEX idx_flow_his_inst ON flow_his_task (instance_id, id) WHERE del_flag = '0';
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_flow_his_approver' AND object_id = OBJECT_ID(N'dbo.flow_his_task'))
    CREATE INDEX idx_flow_his_approver ON flow_his_task (approver, node_type, create_time DESC, id DESC) WHERE del_flag = '0';
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_flow_his_tenant_time' AND object_id = OBJECT_ID(N'dbo.flow_his_task'))
    CREATE INDEX idx_flow_his_tenant_time ON flow_his_task (tenant_id, create_time DESC) WHERE del_flag = '0';
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_flow_user_proc_type' AND object_id = OBJECT_ID(N'dbo.flow_user'))
    CREATE INDEX idx_flow_user_proc_type ON flow_user (processed_by, type, associated) WHERE del_flag = '0';
GO

-- ==================== 2. 鉴权 / RBAC / 开放平台软删唯一与高频索引 ====================
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'uk_api_key_access_key' AND object_id = OBJECT_ID(N'dbo.sys_api_key'))
    CREATE UNIQUE INDEX uk_api_key_access_key ON sys_api_key (access_key) WHERE is_deleted = 0;
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_api_key_tenant_id' AND object_id = OBJECT_ID(N'dbo.sys_api_key'))
    CREATE INDEX idx_api_key_tenant_id ON sys_api_key (tenant_id, id DESC) WHERE is_deleted = 0;
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_api_key_log_tenant_key' AND object_id = OBJECT_ID(N'dbo.sys_api_key_log'))
    CREATE INDEX idx_api_key_log_tenant_key ON sys_api_key_log (tenant_id, api_key_id, id DESC);
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_api_key_log_time' AND object_id = OBJECT_ID(N'dbo.sys_api_key_log'))
    CREATE INDEX idx_api_key_log_time ON sys_api_key_log (create_time, id);
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_sms_code_phone_exp' AND object_id = OBJECT_ID(N'dbo.sys_sms_code'))
    CREATE INDEX idx_sms_code_phone_exp ON sys_sms_code (phone, expire_time DESC) WHERE is_deleted = 0;
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'uk_role_tenant_code' AND object_id = OBJECT_ID(N'dbo.sys_role'))
    CREATE UNIQUE INDEX uk_role_tenant_code ON sys_role (tenant_id, role_code) WHERE is_deleted = 0;
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_menu_parent_sort' AND object_id = OBJECT_ID(N'dbo.sys_menu'))
    CREATE INDEX idx_menu_parent_sort ON sys_menu (parent_id, sort, id) WHERE is_deleted = 0;
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'uk_role_api_scope' AND object_id = OBJECT_ID(N'dbo.sys_role_api_scope'))
    CREATE UNIQUE INDEX uk_role_api_scope ON sys_role_api_scope (role_id, api_scope_id) WHERE is_deleted = 0;
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'uk_top_menu_menu' AND object_id = OBJECT_ID(N'dbo.sys_top_menu_menu'))
    CREATE UNIQUE INDEX uk_top_menu_menu ON sys_top_menu_menu (top_menu_id, menu_id) WHERE is_deleted = 0;
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'uk_dict_biz_tenant_ck' AND object_id = OBJECT_ID(N'dbo.sys_dict_biz'))
    CREATE UNIQUE INDEX uk_dict_biz_tenant_ck ON sys_dict_biz (tenant_id, code, dict_key) WHERE is_deleted = 0;
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_user_oauth_user' AND object_id = OBJECT_ID(N'dbo.sys_user_oauth'))
    CREATE INDEX idx_user_oauth_user ON sys_user_oauth (user_id) WHERE is_deleted = 0;
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_dept_tenant_parent' AND object_id = OBJECT_ID(N'dbo.sys_dept'))
    CREATE INDEX idx_dept_tenant_parent ON sys_dept (tenant_id, parent_id) WHERE is_deleted = 0;
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_oauth_log_t_cli_id' AND object_id = OBJECT_ID(N'dbo.sys_oauth_log'))
    CREATE INDEX idx_oauth_log_t_cli_id ON sys_oauth_log (tenant_id, client_id, id DESC);
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_oauth_log_time' AND object_id = OBJECT_ID(N'dbo.sys_oauth_log'))
    CREATE INDEX idx_oauth_log_time ON sys_oauth_log (create_time, id);
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_rate_limit_log_t_id' AND object_id = OBJECT_ID(N'dbo.sys_rate_limit_log'))
    CREATE INDEX idx_rate_limit_log_t_id ON sys_rate_limit_log (tenant_id, id DESC);
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_rate_limit_log_time' AND object_id = OBJECT_ID(N'dbo.sys_rate_limit_log'))
    CREATE INDEX idx_rate_limit_log_time ON sys_rate_limit_log (create_time, id);
GO

-- ==================== 3. 日志保留期分批清理时间索引 & 审计/附件/通知优化 ====================
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_oper_log_create_time' AND object_id = OBJECT_ID(N'dbo.sys_oper_log'))
    CREATE INDEX idx_oper_log_create_time ON sys_oper_log (create_time, id);
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_error_log_create_time' AND object_id = OBJECT_ID(N'dbo.sys_error_log'))
    CREATE INDEX idx_error_log_create_time ON sys_error_log (create_time, id);
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_login_log_time' AND object_id = OBJECT_ID(N'dbo.sys_login_log'))
    CREATE INDEX idx_login_log_time ON sys_login_log (login_time, id);
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_usual_log_create_time' AND object_id = OBJECT_ID(N'dbo.sys_usual_log'))
    CREATE INDEX idx_usual_log_create_time ON sys_usual_log (create_time, id);
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_data_audit_biz' AND object_id = OBJECT_ID(N'dbo.sys_data_audit'))
    CREATE INDEX idx_data_audit_biz ON sys_data_audit (biz_table, biz_id, id DESC) WHERE is_deleted = 0;
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_data_audit_action_id' AND object_id = OBJECT_ID(N'dbo.sys_data_audit'))
    CREATE INDEX idx_data_audit_action_id ON sys_data_audit (action, id DESC) WHERE is_deleted = 0;
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_data_audit_create_time' AND object_id = OBJECT_ID(N'dbo.sys_data_audit'))
    CREATE INDEX idx_data_audit_create_time ON sys_data_audit (create_time, id);
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_attach_tenant_id' AND object_id = OBJECT_ID(N'dbo.sys_attach'))
    CREATE INDEX idx_attach_tenant_id ON sys_attach (tenant_id, id DESC) WHERE is_deleted = 0;
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_feedback_user_id' AND object_id = OBJECT_ID(N'dbo.sys_feedback'))
    CREATE INDEX idx_feedback_user_id ON sys_feedback (user_id, id DESC) WHERE is_deleted = 0;
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_feedback_attach' AND object_id = OBJECT_ID(N'dbo.sys_feedback'))
    CREATE INDEX idx_feedback_attach ON sys_feedback (attach_id) WHERE is_deleted = 0 AND attach_id IS NOT NULL;
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_notice_scope_cover' AND object_id = OBJECT_ID(N'dbo.sys_notice_scope'))
    CREATE INDEX idx_notice_scope_cover ON sys_notice_scope (scope_id, scope_type, notice_id) WHERE is_deleted = 0;
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_notify_retry_pending' AND object_id = OBJECT_ID(N'dbo.sys_notify_record'))
    CREATE INDEX idx_notify_retry_pending ON sys_notify_record (status, next_retry_time) WHERE status IN (N'INIT', N'FAILURE');
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_notify_record_time' AND object_id = OBJECT_ID(N'dbo.sys_notify_record'))
    CREATE INDEX idx_notify_record_time ON sys_notify_record (create_time, id);
GO

-- ==================== 4. AI 域高频外键与配额唯一约束 ====================
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'uk_ai_quota_tenant_period' AND object_id = OBJECT_ID(N'dbo.ai_quota'))
    CREATE UNIQUE INDEX uk_ai_quota_tenant_period ON ai_quota (tenant_id, period) WHERE is_deleted = 0;
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_ai_kb_seg_asset' AND object_id = OBJECT_ID(N'dbo.ai_knowledge_segment'))
    CREATE INDEX idx_ai_kb_seg_asset ON ai_knowledge_segment (asset_id, seq) WHERE is_deleted = 0;
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_ai_message_sess_id' AND object_id = OBJECT_ID(N'dbo.ai_message'))
    CREATE INDEX idx_ai_message_sess_id ON ai_message (session_id, id DESC) WHERE is_deleted = 0;
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_ai_app_run_t_app_id' AND object_id = OBJECT_ID(N'dbo.ai_app_run'))
    CREATE INDEX idx_ai_app_run_t_app_id ON ai_app_run (tenant_id, app_id, id DESC) WHERE is_deleted = 0;
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_ai_app_tenant_id' AND object_id = OBJECT_ID(N'dbo.ai_app'))
    CREATE INDEX idx_ai_app_tenant_id ON ai_app (tenant_id, id DESC) WHERE is_deleted = 0;
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_ai_kb_tenant_id' AND object_id = OBJECT_ID(N'dbo.ai_knowledge'))
    CREATE INDEX idx_ai_kb_tenant_id ON ai_knowledge (tenant_id, id DESC) WHERE is_deleted = 0;
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_ai_ds_tenant_id' AND object_id = OBJECT_ID(N'dbo.ai_datasource'))
    CREATE INDEX idx_ai_ds_tenant_id ON ai_datasource (tenant_id, id DESC) WHERE is_deleted = 0;
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_ai_mcp_tenant_id' AND object_id = OBJECT_ID(N'dbo.ai_mcp_tool'))
    CREATE INDEX idx_ai_mcp_tenant_id ON ai_mcp_tool (tenant_id, id DESC) WHERE is_deleted = 0;
GO
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'idx_ai_dataset_tenant_id' AND object_id = OBJECT_ID(N'dbo.ai_dataset'))
    CREATE INDEX idx_ai_dataset_tenant_id ON ai_dataset (tenant_id, id DESC) WHERE is_deleted = 0;
GO

-- ==================== 5. 回收严格冗余与无效单值索引 ====================
DROP INDEX IF EXISTS idx_help_binding_route ON help_page_binding;
GO
DROP INDEX IF EXISTS idx_role_dept_role ON sys_role_dept;
GO
DROP INDEX IF EXISTS idx_error_log_status ON sys_error_log;
GO
DROP INDEX IF EXISTS idx_api_log_slow ON sys_api_log;
GO
-- SQL Server 已有过滤索引 idx_notify_retry_pending (WHERE status IN (N'INIT', N'FAILURE'))，回收 V1 全表索引消除冗余写放大
DROP INDEX IF EXISTS idx_notify_record_retry ON sys_notify_record;
GO
