-- Mugsun 主库 Flyway 基线（达梦）
-- 1.0.0 统一单基线：全新安装执行本文件，发布后不可修改，后续变更通过新增版本脚本演进。
-- 规则见 mugsun-boot-core/src/main/resources/db/migration/README.md；生成方式：scripts/squash_flyway_baseline.py。
-- pg2dm: manual（含手写的段，scripts/pg_to_dm.py 不会覆盖本文件；改 PostgreSQL 基线后这里手工同步）

-- ====================================================================
-- section: core-schema
-- ====================================================================
-- 由 scripts/pg_to_dm.py 从 db/migration 转换（达梦 Oracle 系）。
-- 不引用 pg_catalog / ON CONFLICT / 部分索引 / VALUES 行构造器。

-- Mugsun 主库 Flyway 基线（PostgreSQL / 金仓兼容）

-- ========== auth ==========
CREATE TABLE sys_user (
	id          BIGINT       PRIMARY KEY,
	username    VARCHAR(64)  NOT NULL,
	password    VARCHAR(255) NOT NULL,
	nickname    VARCHAR(64),
	status      SMALLINT     DEFAULT 1 NOT NULL,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT          DEFAULT 0 NOT NULL,
	id_card_hash VARCHAR(64),
	id_card_bidx VARCHAR(512),
	phone_hash   VARCHAR(64),
	phone_bidx   VARCHAR(512),
	CONSTRAINT sys_user_username_key UNIQUE (username)
);

COMMENT ON TABLE sys_user IS '系统用户';

COMMENT ON COLUMN sys_user.status IS '状态：1 启用 / 0 停用';

COMMENT ON COLUMN sys_user.is_deleted IS '逻辑删除：0 正常 / 1 删除';

-- ========== org ==========
CREATE TABLE sys_dept (
	id          BIGINT      PRIMARY KEY,
	parent_id   BIGINT      DEFAULT 0 NOT NULL,
	dept_name   VARCHAR(64) NOT NULL,
	sort        INT         DEFAULT 0 NOT NULL,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT         DEFAULT 0 NOT NULL
);

CREATE TABLE sys_post (
	id          BIGINT      PRIMARY KEY,
	post_code   VARCHAR(64) NOT NULL,
	post_name   VARCHAR(64) NOT NULL,
	sort        INT         DEFAULT 0 NOT NULL,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT         DEFAULT 0 NOT NULL
);

ALTER TABLE sys_user ADD dept_id BIGINT;

ALTER TABLE sys_user ADD post_id BIGINT;

COMMENT ON TABLE sys_dept IS '部门';

COMMENT ON TABLE sys_post IS '岗位';

-- ========== rbac ==========
CREATE TABLE sys_role (
	id          BIGINT      PRIMARY KEY,
	role_name   VARCHAR(64) NOT NULL,
	role_code   VARCHAR(64) NOT NULL,
	sort        INT         DEFAULT 0 NOT NULL,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT         DEFAULT 0 NOT NULL
);

CREATE TABLE sys_menu (
	id          BIGINT       PRIMARY KEY,
	parent_id   BIGINT       DEFAULT 0 NOT NULL,
	menu_name   VARCHAR(64)  NOT NULL,
	path        VARCHAR(128),
	component   VARCHAR(128),
	menu_type   VARCHAR(8),
	permission  VARCHAR(128),
	sort        INT          DEFAULT 0 NOT NULL,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT          DEFAULT 0 NOT NULL
);

CREATE TABLE sys_role_menu (
	id          BIGINT PRIMARY KEY,
	role_id     BIGINT NOT NULL,
	menu_id     BIGINT NOT NULL,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT    DEFAULT 0 NOT NULL
);

CREATE TABLE sys_user_role (
	id          BIGINT PRIMARY KEY,
	user_id     BIGINT NOT NULL,
	role_id     BIGINT NOT NULL,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT    DEFAULT 0 NOT NULL
);

COMMENT ON TABLE sys_role IS '角色';

COMMENT ON TABLE sys_menu IS '菜单/按钮权限';

COMMENT ON COLUMN sys_menu.menu_type IS 'M 菜单 / B 按钮';

COMMENT ON COLUMN sys_menu.permission IS '权限标识码';

-- ========== data_scope ==========
ALTER TABLE sys_role ADD data_scope INT DEFAULT 1 NOT NULL;

COMMENT ON COLUMN sys_role.data_scope IS '数据范围：1 全部 / 2 本部门 / 3 仅本人';

-- ========== dict_param ==========
CREATE TABLE sys_dict (
	id          BIGINT       PRIMARY KEY,
	parent_id   BIGINT       DEFAULT 0 NOT NULL,
	code        VARCHAR(64)  NOT NULL,
	dict_key    VARCHAR(64)  NOT NULL,
	dict_value  VARCHAR(128) NOT NULL,
	sort        INT          DEFAULT 0 NOT NULL,
	remark      VARCHAR(255),
	is_sealed   INT          DEFAULT 0 NOT NULL,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT          DEFAULT 0 NOT NULL
);

CREATE TABLE sys_dict_biz (
	id          BIGINT       PRIMARY KEY,
	tenant_id   VARCHAR(12),
	parent_id   BIGINT       DEFAULT 0 NOT NULL,
	code        VARCHAR(64)  NOT NULL,
	dict_key    VARCHAR(64)  NOT NULL,
	dict_value  VARCHAR(128) NOT NULL,
	sort        INT          DEFAULT 0 NOT NULL,
	remark      VARCHAR(255),
	is_sealed   INT          DEFAULT 0 NOT NULL,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT          DEFAULT 0 NOT NULL
);

CREATE TABLE sys_param (
	id          BIGINT       PRIMARY KEY,
	param_name  VARCHAR(128) NOT NULL,
	param_key   VARCHAR(128) NOT NULL,
	param_value VARCHAR(255) NOT NULL,
	remark      VARCHAR(255),
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT          DEFAULT 0 NOT NULL
);

COMMENT ON TABLE sys_dict IS '系统字典';

COMMENT ON TABLE sys_dict_biz IS '业务字典（租户隔离）';

COMMENT ON TABLE sys_param IS '系统参数';

COMMENT ON COLUMN sys_dict.code IS '字典编码（分类标识，如 sex）';

COMMENT ON COLUMN sys_dict.dict_key IS '字典键';

COMMENT ON COLUMN sys_dict.dict_value IS '字典值/名称';

COMMENT ON COLUMN sys_dict.is_sealed IS '是否封存 0 否 1 是';

COMMENT ON COLUMN sys_dict_biz.tenant_id IS '租户编号（多租户隔离）';

-- ========== tenant ==========
CREATE TABLE sys_tenant (
	id            BIGINT      PRIMARY KEY,
	tenant_code   VARCHAR(12) NOT NULL,
	tenant_name   VARCHAR(64) NOT NULL,
	contact_user  VARCHAR(32),
	contact_phone VARCHAR(20),
	expire_time   TIMESTAMP,
	create_time   TIMESTAMP,
	update_time   TIMESTAMP,
	is_deleted    INT         DEFAULT 0 NOT NULL
);

ALTER TABLE sys_user ADD tenant_id VARCHAR(12);

ALTER TABLE sys_user DROP CONSTRAINT  sys_user_username_key;

CREATE UNIQUE INDEX uk_user_tenant_username ON sys_user (tenant_id, username);

ALTER TABLE sys_dept ADD tenant_id VARCHAR(12);

ALTER TABLE sys_post ADD tenant_id VARCHAR(12);

ALTER TABLE sys_role ADD tenant_id VARCHAR(12);

COMMENT ON TABLE sys_tenant IS '租户';

COMMENT ON COLUMN sys_tenant.tenant_code IS '租户编号（业务表 tenant_id 隔离列取值来源）';

COMMENT ON COLUMN sys_user.tenant_id IS '租户编号（字段隔离）';

-- ========== attach_sms ==========
CREATE TABLE sys_attach (
	id           BIGINT       PRIMARY KEY,
	tenant_id    VARCHAR(12),
	name         VARCHAR(255),
	url          VARCHAR(512),
	path         VARCHAR(255),
	filename     VARCHAR(255),
	ext          VARCHAR(32),
	content_type VARCHAR(128),
	file_size         BIGINT,
	platform     VARCHAR(32),
	create_time  TIMESTAMP,
	update_time  TIMESTAMP,
	is_deleted   INT          DEFAULT 0 NOT NULL
);

CREATE TABLE sys_sms_code (
	id          BIGINT      PRIMARY KEY,
	phone       VARCHAR(20) NOT NULL,
	code        VARCHAR(8)  NOT NULL,
	expire_time TIMESTAMP   NOT NULL,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT         DEFAULT 0 NOT NULL
);

COMMENT ON TABLE sys_attach IS '附件登记';

COMMENT ON TABLE sys_sms_code IS '短信验证码';

COMMENT ON COLUMN sys_attach.name IS '原始文件名';

COMMENT ON COLUMN sys_attach.filename IS '存储文件名';

-- ========== notice ==========
CREATE TABLE sys_notice (
	id           BIGINT       PRIMARY KEY,
	tenant_id    VARCHAR(12),
	title        VARCHAR(255) NOT NULL,
	content      CLOB,
	category     VARCHAR(16),
	is_top       INT          DEFAULT 0 NOT NULL,
	release_time TIMESTAMP,
	create_time  TIMESTAMP,
	update_time  TIMESTAMP,
	is_deleted   INT          DEFAULT 0 NOT NULL
);

COMMENT ON TABLE sys_notice IS '通知公告';

COMMENT ON COLUMN sys_notice.category IS 'notice 通知 / announcement 公告';

COMMENT ON COLUMN sys_notice.is_top IS '是否置顶 0 否 1 是';

-- ========== log_audit ==========
CREATE TABLE sys_oper_log (
	id             BIGINT       PRIMARY KEY,
	title          VARCHAR(128),
	method         VARCHAR(255),
	request_method VARCHAR(16),
	request_uri    VARCHAR(255),
	operator       VARCHAR(64),
	ip             VARCHAR(64),
	params         CLOB,
	duration       BIGINT,
	status         INT,
	error_msg      CLOB,
	create_time    TIMESTAMP,
	update_time    TIMESTAMP,
	is_deleted     INT          DEFAULT 0 NOT NULL
);

CREATE TABLE sys_data_audit (
	id          BIGINT      PRIMARY KEY,
	biz_table   VARCHAR(64),
	biz_id      VARCHAR(64),
	before_data CLOB,
	after_data  CLOB,
	operator    VARCHAR(64),
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT         DEFAULT 0 NOT NULL
);

COMMENT ON TABLE sys_oper_log IS '操作日志';

COMMENT ON TABLE sys_data_audit IS '数据变更审计（前后镜像）';

COMMENT ON COLUMN sys_oper_log.duration IS '耗时（毫秒）';

COMMENT ON COLUMN sys_oper_log.status IS '状态 1 成功 0 失败';

-- ========== warm_flow ==========
CREATE TABLE flow_definition (
	id              BIGINT         NOT NULL,
	flow_code       VARCHAR(40)  NOT NULL,
	flow_name       VARCHAR(100) NOT NULL,
	model_value     VARCHAR(40)  DEFAULT 'CLASSICS' NOT NULL,
	category        VARCHAR(100),
	version         VARCHAR(20)  NOT NULL,
	is_publish      SMALLINT         DEFAULT 0 NOT NULL,
	form_custom     CHAR(1)    DEFAULT 'N',
	form_path       VARCHAR(100),
	activity_status SMALLINT         DEFAULT 1 NOT NULL,
	listener_type   VARCHAR(100),
	listener_path   VARCHAR(400),
	ext             VARCHAR(500),
	create_time     TIMESTAMP,
	create_by       VARCHAR(64)  DEFAULT '',
	update_time     TIMESTAMP,
	update_by       VARCHAR(64)  DEFAULT '',
	del_flag        CHAR(1)    DEFAULT '0',
	tenant_id       VARCHAR(40),
	CONSTRAINT flow_definition_pkey PRIMARY KEY (id)
);

CREATE TABLE flow_node (
	id              BIGINT         NOT NULL,
	node_type       SMALLINT         NOT NULL,
	definition_id   BIGINT         NOT NULL,
	node_code       VARCHAR(100) NOT NULL,
	node_name       VARCHAR(100),
	permission_flag VARCHAR(200),
	node_ratio      VARCHAR(200),
	coordinate      VARCHAR(100),
	any_node_skip   VARCHAR(100),
	listener_type   VARCHAR(100),
	listener_path   VARCHAR(400),
	form_custom     CHAR(1)    DEFAULT 'N',
	form_path       VARCHAR(100),
	version         VARCHAR(20)  NOT NULL,
	create_time     TIMESTAMP,
	create_by       VARCHAR(64)  DEFAULT '',
	update_time     TIMESTAMP,
	update_by       VARCHAR(64)  DEFAULT '',
	ext             CLOB,
	del_flag        CHAR(1)    DEFAULT '0',
	tenant_id       VARCHAR(40),
	CONSTRAINT flow_node_pkey PRIMARY KEY (id)
);

CREATE TABLE flow_skip (
	id             BIGINT         NOT NULL,
	definition_id  BIGINT         NOT NULL,
	now_node_code  VARCHAR(100) NOT NULL,
	now_node_type  SMALLINT,
	next_node_code VARCHAR(100) NOT NULL,
	next_node_type SMALLINT,
	skip_name      VARCHAR(100),
	skip_type      VARCHAR(40),
	skip_condition VARCHAR(200),
	coordinate     VARCHAR(100),
	create_time    TIMESTAMP,
	create_by      VARCHAR(64)  DEFAULT '',
	update_time    TIMESTAMP,
	update_by      VARCHAR(64)  DEFAULT '',
	del_flag       CHAR(1)    DEFAULT '0',
	tenant_id      VARCHAR(40),
	CONSTRAINT flow_skip_pkey PRIMARY KEY (id)
);

CREATE TABLE flow_instance (
	id              BIGINT         NOT NULL,
	definition_id   BIGINT         NOT NULL,
	business_id     VARCHAR(40)  NOT NULL,
	node_type       SMALLINT         NOT NULL,
	node_code       VARCHAR(40)  NOT NULL,
	node_name       VARCHAR(100),
	variable        CLOB,
	flow_status     VARCHAR(20)  NOT NULL,
	activity_status SMALLINT         DEFAULT 1 NOT NULL,
	def_json        CLOB,
	create_time     TIMESTAMP,
	create_by       VARCHAR(64)  DEFAULT '',
	update_time     TIMESTAMP,
	update_by       VARCHAR(64)  DEFAULT '',
	ext             VARCHAR(500),
	del_flag        CHAR(1)    DEFAULT '0',
	tenant_id       VARCHAR(40),
	CONSTRAINT flow_instance_pkey PRIMARY KEY (id)
);

CREATE TABLE flow_task (
	id            BIGINT         NOT NULL,
	definition_id BIGINT         NOT NULL,
	instance_id   BIGINT         NOT NULL,
	node_code     VARCHAR(100) NOT NULL,
	node_name     VARCHAR(100),
	node_type     SMALLINT         NOT NULL,
	flow_status   VARCHAR(20)  NOT NULL,
	form_custom   CHAR(1)    DEFAULT 'N',
	form_path     VARCHAR(100),
	create_time   TIMESTAMP,
	create_by     VARCHAR(64)  DEFAULT '',
	update_time   TIMESTAMP,
	update_by     VARCHAR(64)  DEFAULT '',
	del_flag      CHAR(1)    DEFAULT '0',
	tenant_id     VARCHAR(40),
	CONSTRAINT flow_task_pkey PRIMARY KEY (id)
);

CREATE TABLE flow_his_task (
	id               BIGINT         NOT NULL,
	definition_id    BIGINT         NOT NULL,
	instance_id      BIGINT         NOT NULL,
	task_id          BIGINT         NOT NULL,
	node_code        VARCHAR(100),
	node_name        VARCHAR(100),
	node_type        SMALLINT,
	target_node_code VARCHAR(200),
	target_node_name VARCHAR(200),
	approver         VARCHAR(40),
	cooperate_type   SMALLINT         DEFAULT 0 NOT NULL,
	collaborator     VARCHAR(500),
	skip_type        VARCHAR(10),
	flow_status      VARCHAR(20)  NOT NULL,
	form_custom      CHAR(1)    DEFAULT 'N',
	form_path        VARCHAR(100),
	ext              CLOB,
	message          VARCHAR(500),
	variable         CLOB,
	create_time      TIMESTAMP,
	update_time      TIMESTAMP,
	del_flag         CHAR(1)    DEFAULT '0',
	tenant_id        VARCHAR(40),
	CONSTRAINT flow_his_task_pkey PRIMARY KEY (id)
);

CREATE TABLE flow_user (
	id           BIGINT        NOT NULL,
	"TYPE"         CHAR(1)   NOT NULL,
	processed_by VARCHAR(80),
	associated   BIGINT        NOT NULL,
	create_time  TIMESTAMP,
	create_by    VARCHAR(64) DEFAULT '',
	update_time  TIMESTAMP,
	update_by    VARCHAR(64) DEFAULT '',
	del_flag     CHAR(1)   DEFAULT '0',
	tenant_id    VARCHAR(40),
	CONSTRAINT flow_user_pk PRIMARY KEY (id)
);

CREATE INDEX user_processed_type ON flow_user (processed_by, "TYPE");

CREATE INDEX user_associated_idx ON flow_user (associated);

COMMENT ON TABLE flow_definition IS '流程定义';

COMMENT ON TABLE flow_node IS '流程节点';

COMMENT ON TABLE flow_skip IS '节点跳转';

COMMENT ON TABLE flow_instance IS '流程实例';

COMMENT ON TABLE flow_task IS '待办任务';

COMMENT ON TABLE flow_his_task IS '历史任务';

COMMENT ON TABLE flow_user IS '流程用户';

-- ========== gen_demo ==========
CREATE TABLE gen_product (
	id           BIGINT        PRIMARY KEY,
	product_name VARCHAR(128)  NOT NULL,
	price        NUMERIC(10,2),
	stock        INT           DEFAULT 0,
	create_time  TIMESTAMP,
	update_time  TIMESTAMP,
	is_deleted   INT           DEFAULT 0 NOT NULL
);

COMMENT ON TABLE gen_product IS '代码生成演示表-商品';

-- ========== report ==========
CREATE TABLE sys_report (
	id          BIGINT       PRIMARY KEY,
	report_name VARCHAR(128) NOT NULL,
	report_key  VARCHAR(64)  NOT NULL,
	chart_type  VARCHAR(16),
	remark      VARCHAR(255),
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT          DEFAULT 0 NOT NULL
);

COMMENT ON TABLE sys_report IS '报表定义';

COMMENT ON COLUMN sys_report.report_key IS '内置数据集标识（user_status/dept_user 等）';

COMMENT ON COLUMN sys_report.chart_type IS '展示类型 table/bar/pie/line';

-- ========== oss_sms ==========
CREATE TABLE sys_oss (
	id           BIGINT       PRIMARY KEY,
	tenant_id    VARCHAR(12),
	name         VARCHAR(64)  NOT NULL,
	oss_code     VARCHAR(32)  NOT NULL,
	category     VARCHAR(32)  DEFAULT 'local' NOT NULL,
	endpoint     VARCHAR(255),
	access_key   VARCHAR(255),
	secret_key   VARCHAR(255),
	bucket_name  VARCHAR(128),
	oss_domain       VARCHAR(255),
	storage_path VARCHAR(255),
	region       VARCHAR(64),
	path_style   SMALLINT,
	status       INT          DEFAULT 0 NOT NULL,
	remark       VARCHAR(255),
	create_time  TIMESTAMP,
	update_time  TIMESTAMP,
	is_deleted   INT          DEFAULT 0 NOT NULL
);

CREATE TABLE sys_sms (
	id          BIGINT       PRIMARY KEY,
	tenant_id   VARCHAR(12),
	name        VARCHAR(64)  NOT NULL,
	sms_code    VARCHAR(32)  NOT NULL,
	category    VARCHAR(32)  DEFAULT 'alibaba' NOT NULL,
	access_key  VARCHAR(512),
	secret_key  VARCHAR(512),
	signature   VARCHAR(64),
	template_id VARCHAR(64),
	endpoint    VARCHAR(255),
	sender      VARCHAR(64),
	template_var VARCHAR(64),
	status      INT          DEFAULT 0 NOT NULL,
	remark      VARCHAR(255),
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT          DEFAULT 0 NOT NULL
);

COMMENT ON TABLE sys_oss IS '对象存储配置';

COMMENT ON TABLE sys_sms IS '短信平台配置';

COMMENT ON COLUMN sys_oss.oss_code IS '存储平台唯一标识';

COMMENT ON COLUMN sys_oss.category IS '存储类型：local/minio/aliyun 等';

COMMENT ON COLUMN sys_oss.storage_path IS '本地存储绝对路径（local 类型用）';

COMMENT ON COLUMN sys_oss.status IS '状态：1启用 0禁用（同租户仅一个启用）';

COMMENT ON COLUMN sys_sms.sms_code IS '短信配置唯一标识';

COMMENT ON COLUMN sys_sms.category IS '供应商：alibaba/tencent 等';

COMMENT ON COLUMN sys_sms.status IS '状态：1启用 0禁用（同租户仅一个启用）';

-- ========== auth_security ==========
CREATE TABLE sys_login_log (
	id          BIGINT       PRIMARY KEY,
	tenant_id   VARCHAR(12),
	username    VARCHAR(64)  NOT NULL,
	ip          VARCHAR(64),
	status      INT          DEFAULT 1 NOT NULL,
	msg         VARCHAR(255),
	login_time  TIMESTAMP,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT          DEFAULT 0 NOT NULL
);

CREATE TABLE sys_api_key (
	id          BIGINT       PRIMARY KEY,
	tenant_id   VARCHAR(12),
	name        VARCHAR(64)  NOT NULL,
	access_key  VARCHAR(64)  NOT NULL,
	secret_key  VARCHAR(255) NOT NULL,
	scope       VARCHAR(255),
	status      INT          DEFAULT 1 NOT NULL,
	remark      VARCHAR(255),
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT          DEFAULT 0 NOT NULL
);

COMMENT ON TABLE sys_login_log IS '登录日志';

COMMENT ON TABLE sys_api_key IS 'API 密钥';

COMMENT ON COLUMN sys_login_log.status IS '状态：1成功 0失败';

COMMENT ON COLUMN sys_api_key.access_key IS '访问标识 AK';

COMMENT ON COLUMN sys_api_key.secret_key IS '密钥 SK';

COMMENT ON COLUMN sys_api_key.scope IS '作用域（逗号分隔的授权范围）';

COMMENT ON COLUMN sys_api_key.status IS '状态：1启用 0停用';

-- ========== region ==========
CREATE TABLE sys_region (
	id          BIGINT       PRIMARY KEY,
	code        VARCHAR(20)  NOT NULL,
	parent_code VARCHAR(20)  DEFAULT '0' NOT NULL,
	name        VARCHAR(64)  NOT NULL,
	region_level       INT          DEFAULT 1 NOT NULL,
	sort        INT          DEFAULT 0 NOT NULL,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT          DEFAULT 0 NOT NULL
);

COMMENT ON TABLE sys_region IS '行政区划';

COMMENT ON COLUMN sys_region.code IS '区划编码';

COMMENT ON COLUMN sys_region.parent_code IS '父级编码，0 为顶级';

COMMENT ON COLUMN sys_region.region_level IS '层级：1省 2市 3区县';

-- 种子数据：省 / 市 / 区县 三级，用于懒加载树演示
INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_region(id)) */ INTO sys_region(id, code, parent_code, name, region_level, sort, is_deleted) VALUES
	(1500000000000000001, '110000', '0',      '北京市',   1, 1, 0),
	(1500000000000000002, '110100', '110000', '市辖区',   2, 1, 0),
	(1500000000000000003, '110101', '110100', '东城区',   3, 1, 0),
	(1500000000000000004, '110102', '110100', '西城区',   3, 2, 0),
	(1500000000000000010, '440000', '0',      '广东省',   1, 2, 0),
	(1500000000000000011, '440100', '440000', '广州市',   2, 1, 0),
	(1500000000000000012, '440103', '440100', '荔湾区',   3, 1, 0),
	(1500000000000000013, '440104', '440100', '越秀区',   3, 2, 0),
	(1500000000000000014, '440300', '440000', '深圳市',   2, 2, 0),
	(1500000000000000015, '440303', '440300', '罗湖区',   3, 1, 0),
	(1500000000000000020, '330000', '0',      '浙江省',   1, 3, 0),
	(1500000000000000021, '330100', '330000', '杭州市',   2, 1, 0),
	(1500000000000000022, '330102', '330100', '上城区',   3, 1, 0);

-- ========== user_sensitive ==========
-- G36 数据脱敏 + 字段加密：sys_user 增敏感字段
-- phone 明文存储、展示脱敏（@ColumnMask）；id_card 存 SM4 密文（TypeHandler），查询自动解密
ALTER TABLE sys_user ADD phone   VARCHAR(32);

ALTER TABLE sys_user ADD id_card VARCHAR(255);

COMMENT ON COLUMN sys_user.phone   IS '手机号（展示脱敏）';

COMMENT ON COLUMN sys_user.id_card IS '身份证号（SM4 加密存储）';

-- ========== password_security ==========
-- G38 等保密码与登录安全：历史密码表 + 策略参数（存 sys_param，可后台即时改）
CREATE TABLE sys_password_log (
	id          BIGINT       PRIMARY KEY,
	user_id     BIGINT       NOT NULL,
	password    VARCHAR(255) NOT NULL,
	create_time TIMESTAMP
);

CREATE INDEX idx_pwd_log_user ON sys_password_log (user_id, create_time DESC);

COMMENT ON TABLE sys_password_log IS '历史密码（防重复使用）';

-- 密码/登录安全策略参数（后台参数管理可改，即时生效）
INSERT INTO sys_param (id, param_name, param_key, param_value, remark, create_time, is_deleted) VALUES
 (900001, '密码最小长度',       'security.password.min-length',    '8',  '密码最小位数',                   SYSDATE, 0),
 (900002, '密码复杂度校验',     'security.password.complexity',    'true','开启后要求大写/小写/数字/特殊字符至少3类', SYSDATE, 0),
 (900003, '历史密码防重个数',   'security.password.history-count', '3',  '新密码不可与最近N次重复',        SYSDATE, 0),
 (900004, '密码有效期(天)',     'security.password.expire-days',   '0',  '0=永不过期，>0 到期强制改密',    SYSDATE, 0),
 (900005, '登录失败锁定阈值',   'security.login.fail-max',         '5',  '连续失败达此次数锁定',           SYSDATE, 0),
 (900006, '登录锁定时长(分钟)', 'security.login.lock-minutes',     '10', '锁定持续时长',                   SYSDATE, 0);

-- ========== mail_two_factor ==========
-- G39 双因子登录 + 邮件模板
CREATE TABLE sys_mail_template (
	id          BIGINT       PRIMARY KEY,
	code        VARCHAR(64)  NOT NULL,
	name        VARCHAR(128) NOT NULL,
	subject     VARCHAR(255) NOT NULL,
	content     CLOB         NOT NULL,
	status      INT          DEFAULT 1 NOT NULL,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT          DEFAULT 0 NOT NULL
);

COMMENT ON TABLE sys_mail_template IS '邮件模板（${key} 占位）';

-- 内置登录双因子验证码邮件模板
INSERT INTO sys_mail_template (id, code, name, subject, content, status, create_time, is_deleted) VALUES
 (910001, 'login_2fa', '登录双因子验证码', '【Mugsun】登录验证码', '您的登录验证码是 ${code}，5 分钟内有效，请勿泄露。', 1, SYSDATE, 0);

-- 双因子登录策略参数（默认关闭，不影响现有登录）
INSERT INTO sys_param (id, param_name, param_key, param_value, remark, create_time, is_deleted) VALUES
 (900007, '双因子登录开关',   'security.login.two-factor',         'false', '开启后登录需二次验证码',        SYSDATE, 0),
 (900008, '双因子验证渠道',   'security.login.two-factor-channel', 'email', 'email=邮箱 / sms=短信',          SYSDATE, 0);

-- ========== watermark_file_access ==========
-- G41 全局水印 + 文件公私目录
-- 水印策略开关（后台可改，即时生效）
INSERT INTO sys_param (id, param_name, param_key, param_value, remark, create_time, is_deleted) VALUES
 (900009, '全局水印开关', 'security.watermark.enabled', 'false', '开启后前端满屏水印(用户名+日期)', SYSDATE, 0);

-- 附件公私访问：public 直取 / private 需授权下载
ALTER TABLE sys_attach ADD access_level VARCHAR(16) DEFAULT 'private' NOT NULL;

COMMENT ON COLUMN sys_attach.access_level IS '访问级别：public 公开直取 / private 私有授权下载';

-- ========== audit_change_content ==========
-- G42 数据变更记录·字段级 diff：审计表增字段级变更内容
ALTER TABLE sys_data_audit ADD change_content CLOB;

COMMENT ON COLUMN sys_data_audit.change_content IS '字段级变更内容 CLOB：[{label,old,new}]';

-- ========== user_status_dict ==========
-- 用户状态字典：供数据变更审计将 status 值翻译为中文标签
INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_dict(id)) */ INTO sys_dict (id, parent_id, code, dict_key, dict_value, sort, is_sealed, create_time, is_deleted) VALUES
(1050000000000000001, 0,                   'user_status', 'user_status', '用户状态', 0, 1, SYSDATE, 0),
(1050000000000000002, 1050000000000000001, 'user_status', '1',           '正常',     1, 0, SYSDATE, 0),
(1050000000000000003, 1050000000000000001, 'user_status', '0',           '停用',     2, 0, SYSDATE, 0);

-- ========== serial_number ==========
-- 单号生成器：规则定义表 + 生成记录表
CREATE TABLE sys_serial_number (
	id                BIGINT       PRIMARY KEY,
	code              VARCHAR(64)  NOT NULL,
	business_name     VARCHAR(64)  NOT NULL,
	format            VARCHAR(64)  NOT NULL,
	rule_type         VARCHAR(16)  NOT NULL,
	init_number       BIGINT       DEFAULT 0 NOT NULL,
	step_random_range INT          DEFAULT 1 NOT NULL,
	last_number       BIGINT,
	last_time         TIMESTAMP,
	remark            VARCHAR(255),
	create_time       TIMESTAMP,
	update_time       TIMESTAMP,
	is_deleted        INT          DEFAULT 0 NOT NULL
);

CREATE UNIQUE INDEX uk_serial_code ON sys_serial_number (code);

COMMENT ON TABLE sys_serial_number IS '单号生成规则';

COMMENT ON COLUMN sys_serial_number.format IS '格式：[yyyy]年 [mm]月 [dd]日 [n..n]数字位';

COMMENT ON COLUMN sys_serial_number.rule_type IS '周期：none/year/month/day';

COMMENT ON COLUMN sys_serial_number.step_random_range IS '步长随机上限，1 为固定步长 1';

CREATE TABLE sys_serial_number_record (
	id          BIGINT    PRIMARY KEY,
	serial_code VARCHAR(64) NOT NULL,
	record_date DATE      NOT NULL,
	last_number BIGINT    DEFAULT 0 NOT NULL,
	last_time   TIMESTAMP NOT NULL,
	gen_count   BIGINT    DEFAULT 0 NOT NULL,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT       DEFAULT 0 NOT NULL
);

CREATE UNIQUE INDEX uk_serial_record ON sys_serial_number_record (serial_code, record_date);

COMMENT ON TABLE sys_serial_number_record IS '单号生成记录（每业务每天一条）';

INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_serial_number(id)) */ INTO sys_serial_number (id, code, business_name, format, rule_type, init_number, step_random_range, remark, create_time) VALUES
(1060000000000000001, 'ORDER',    '订单编号', 'DK[yyyy][mm][dd]NO[nnnnn]', 'day',  1000, 1, '按日重置', SYSDATE),
(1060000000000000002, 'CONTRACT', '合同编号', 'HT[yyyy][nnnnnn]',          'year', 0,    1, '按年重置', SYSDATE);

-- ========== table_column ==========
-- 表格自定义列持久化：每用户 + 每表格一条列配置（顺序/显隐/列宽 CLOB）
CREATE TABLE sys_table_column (
	id          BIGINT       PRIMARY KEY,
	user_id     BIGINT       NOT NULL,
	table_key   VARCHAR(128) NOT NULL,
	config_json CLOB,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT          DEFAULT 0 NOT NULL
);

CREATE UNIQUE INDEX uk_table_column_user ON sys_table_column (user_id, table_key);

COMMENT ON TABLE sys_table_column IS '表格自定义列配置（每用户每表一条）';

COMMENT ON COLUMN sys_table_column.table_key IS '表格标识：前端页面唯一 key';

COMMENT ON COLUMN sys_table_column.config_json IS '列配置 CLOB：[{key,visible,width}] 顺序即数组序';

-- ========== help_doc ==========
-- 在线帮助文档：目录树 + 文档(富文本+浏览量) + 页面绑定(按路由关联)
CREATE TABLE help_catalog (
	id          BIGINT       PRIMARY KEY,
	parent_id   BIGINT       DEFAULT 0 NOT NULL,
	name        VARCHAR(128) NOT NULL,
	sort        INT          DEFAULT 0 NOT NULL,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT          DEFAULT 0 NOT NULL
);

COMMENT ON TABLE help_catalog IS '帮助文档目录（树形，parent_id=0 为根）';

CREATE TABLE help_doc (
	id          BIGINT        PRIMARY KEY,
	catalog_id  BIGINT        NOT NULL,
	title       VARCHAR(255)  NOT NULL,
	content     CLOB,
	view_count  BIGINT        DEFAULT 0 NOT NULL,
	sort        INT           DEFAULT 0 NOT NULL,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT           DEFAULT 0 NOT NULL
);

CREATE INDEX idx_help_doc_catalog ON help_doc (catalog_id);

COMMENT ON TABLE help_doc IS '帮助文档（富文本内容，view_count 累计浏览量）';

CREATE TABLE help_page_binding (
	id          BIGINT        PRIMARY KEY,
	route_path  VARCHAR(255)  NOT NULL,
	doc_id      BIGINT        NOT NULL,
	sort        INT           DEFAULT 0 NOT NULL,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT           DEFAULT 0 NOT NULL
);

CREATE INDEX idx_help_binding_route ON help_page_binding (route_path);

CREATE UNIQUE INDEX uk_help_binding ON help_page_binding (route_path, doc_id);

COMMENT ON TABLE help_page_binding IS '帮助文档与前端路由的绑定（一页可绑多文档）';

-- 示例种子：系统管理帮助 → 如何新增用户，绑定 /system/user
INSERT INTO help_catalog (id, parent_id, name, sort, create_time) VALUES
(1070000000000000001, 0, '系统管理帮助', 1, SYSDATE);

INSERT INTO help_doc (id, catalog_id, title, content, view_count, sort, create_time) VALUES
(1070000000000000101, 1070000000000000001, '如何新增用户',
 '<h3>新增用户步骤</h3><p>1. 进入「用户管理」页面；</p><p>2. 点击左上角<strong>新增用户</strong>按钮；</p><p>3. 填写用户名、昵称、手机号后保存即可。</p>', 0, 1, SYSDATE);

INSERT INTO help_page_binding (id, route_path, doc_id, sort, create_time) VALUES
(1070000000000000201, '/system/user', 1070000000000000101, 1, SYSDATE);

-- ========== feedback_changelog ==========
-- 意见反馈（含附件引用）+ 版本更新记录（类型分类富文本）
CREATE TABLE sys_feedback (
	id          BIGINT       PRIMARY KEY,
	content     CLOB         NOT NULL,
	contact     VARCHAR(64),
	attach_id   BIGINT,
	attach_name VARCHAR(255),
	attach_url  VARCHAR(512),
	user_id     BIGINT,
	status      INT          DEFAULT 0 NOT NULL,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT          DEFAULT 0 NOT NULL
);

COMMENT ON TABLE sys_feedback IS '意见反馈';

COMMENT ON COLUMN sys_feedback.status IS '处理状态：0未处理/1已处理';

CREATE TABLE sys_changelog (
	id           BIGINT       PRIMARY KEY,
	version      VARCHAR(32)  NOT NULL,
	change_type         VARCHAR(16)  NOT NULL,
	title        VARCHAR(255) NOT NULL,
	content      CLOB,
	publish_time TIMESTAMP,
	sort         INT          DEFAULT 0 NOT NULL,
	create_time  TIMESTAMP,
	update_time  TIMESTAMP,
	is_deleted   INT          DEFAULT 0 NOT NULL
);

COMMENT ON TABLE sys_changelog IS '版本更新记录';

COMMENT ON COLUMN sys_changelog.change_type IS '类型：feature新增/optimize优化/fix修复';

-- 更新日志种子（首页卡即时展示）
INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_changelog(id)) */ INTO sys_changelog (id, version, change_type, title, content, publish_time, sort, create_time) VALUES
(1080000000000000010, '1.0.0', 'feature', 'Mugsun Boot 1.0.0 首个开源正式版',
 '<p>Mugsun Boot 1.0.0 首个开源正式版：提供多租户、RBAC 权限、数据权限、工作流、代码生成、低代码表单、开放平台、审计哈希链、国密安全以及可选 GIS / 埋点分析 / AI 模块，支持六套主流与国产数据库方言。</p>',
 SYSDATE, 1, SYSDATE);

-- ========== message ==========
-- 消息中心/站内信：消息主体 + 收件人未读态 + 占位模板
CREATE TABLE sys_message (
	id          BIGINT       PRIMARY KEY,
	title       VARCHAR(255) NOT NULL,
	content     CLOB,
	msg_type        VARCHAR(16)  DEFAULT 'system' NOT NULL,
	sender_id   BIGINT,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT          DEFAULT 0 NOT NULL
);

COMMENT ON TABLE sys_message IS '站内信消息主体';

COMMENT ON COLUMN sys_message.msg_type IS '类型：system系统/notice通知/todo待办';

CREATE TABLE sys_message_user (
	id          BIGINT    PRIMARY KEY,
	message_id  BIGINT    NOT NULL,
	user_id     BIGINT    NOT NULL,
	is_read     INT       DEFAULT 0 NOT NULL,
	read_time   TIMESTAMP,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT       DEFAULT 0 NOT NULL
);

CREATE INDEX idx_message_user_unread ON sys_message_user (user_id, is_read);

CREATE UNIQUE INDEX uk_message_user ON sys_message_user (message_id, user_id);

COMMENT ON TABLE sys_message_user IS '站内信收件人（每收件人一条读未读状态）';

CREATE TABLE sys_message_template (
	id          BIGINT       PRIMARY KEY,
	code        VARCHAR(64)  NOT NULL,
	title       VARCHAR(255) NOT NULL,
	content     CLOB,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT          DEFAULT 0 NOT NULL
);

CREATE UNIQUE INDEX uk_message_template_code ON sys_message_template (code);

COMMENT ON TABLE sys_message_template IS '站内信模板（title/content 含 ${key} 占位）';

-- 模板种子（${} 占位）
INSERT INTO sys_message_template (id, code, title, content, create_time) VALUES
(1090000000000000001, 'welcome', '欢迎 ${name}',
 '<p>你好 ${name}，欢迎加入 Mugsun 平台！你的角色是 ${role}，如有疑问可查看右侧帮助文档。</p>', SYSDATE);

-- ========== dict_color_gen_config ==========
-- G48 补漏：字典项标签颜色 + 代码生成配置持久化
ALTER TABLE sys_dict ADD color VARCHAR(32);

ALTER TABLE sys_dict_biz ADD color VARCHAR(32);

COMMENT ON COLUMN sys_dict.color IS '标签颜色（十六进制，前端着色）';

CREATE TABLE gen_config (
	id           BIGINT       PRIMARY KEY,
	table_name   VARCHAR(128) NOT NULL,
	base_package VARCHAR(255),
	table_prefix VARCHAR(64),
	create_time  TIMESTAMP,
	update_time  TIMESTAMP,
	is_deleted   INT          DEFAULT 0 NOT NULL
);

CREATE UNIQUE INDEX uk_gen_config_table ON gen_config (table_name);

COMMENT ON TABLE gen_config IS '代码生成表配置（按表名持久化）';

-- ========== notice_enhance ==========
-- G49 通知公告增强：可见范围 + 阅读记录/UV
ALTER TABLE sys_notice ADD all_visible INT DEFAULT 1 NOT NULL;

ALTER TABLE sys_notice ADD view_uv     INT DEFAULT 0 NOT NULL;

ALTER TABLE sys_notice ADD view_pv     INT DEFAULT 0 NOT NULL;

COMMENT ON COLUMN sys_notice.all_visible IS '1全部可见/0按范围';

COMMENT ON COLUMN sys_notice.view_uv IS '浏览用户数(去重)';

COMMENT ON COLUMN sys_notice.view_pv IS '浏览次数(累计)';

-- 可见范围（主体+关联，对齐 sys_message_user 风格）
CREATE TABLE sys_notice_scope (
	id          BIGINT PRIMARY KEY,
	notice_id   BIGINT NOT NULL,
	scope_type  INT    NOT NULL,
	scope_id    BIGINT NOT NULL,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT    DEFAULT 0 NOT NULL
);

CREATE UNIQUE INDEX uk_notice_scope ON sys_notice_scope (notice_id, scope_type, scope_id);

CREATE INDEX idx_notice_scope_lookup ON sys_notice_scope (scope_type, scope_id);

COMMENT ON TABLE sys_notice_scope IS '通知可见范围（scope_type 1员工/2部门）';

-- 阅读记录（每用户一行，read_count 累加）
CREATE TABLE sys_notice_read (
	id          BIGINT PRIMARY KEY,
	notice_id   BIGINT NOT NULL,
	user_id     BIGINT NOT NULL,
	read_count  INT    DEFAULT 1 NOT NULL,
	first_time  TIMESTAMP,
	last_time   TIMESTAMP,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT    DEFAULT 0 NOT NULL
);

CREATE UNIQUE INDEX uk_notice_read ON sys_notice_read (notice_id, user_id);

COMMENT ON TABLE sys_notice_read IS '通知阅读记录（每用户一行，read_count 累加）';

-- ========== workbench_shortcut ==========
-- G50 首页工作台：每用户快捷入口持久化
CREATE TABLE sys_workbench_shortcut (
	id          BIGINT PRIMARY KEY,
	user_id     BIGINT NOT NULL,
	config_json CLOB,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT    DEFAULT 0 NOT NULL
);

CREATE UNIQUE INDEX uk_workbench_shortcut_user ON sys_workbench_shortcut (user_id);

COMMENT ON TABLE sys_workbench_shortcut IS '工作台快捷入口（每用户一行，config_json 存 [{name,path}]）';

-- ========== role_dept ==========
-- G52 数据权限注解化：角色-自定义部门关联（data_scope=5 时生效）
CREATE TABLE sys_role_dept (
	id          BIGINT PRIMARY KEY,
	role_id     BIGINT NOT NULL,
	dept_id     BIGINT NOT NULL,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT    DEFAULT 0 NOT NULL
);

CREATE INDEX idx_role_dept_role ON sys_role_dept (role_id);

COMMENT ON TABLE sys_role_dept IS '角色自定义数据部门（角色 data_scope=5 时的可见部门集合）';

-- ========== user_oauth ==========
-- G53 社交登录：用户第三方账号绑定（微信/支付宝/QQ 等，回调后按 source+open_id 绑定/登录）
CREATE TABLE sys_user_oauth (
	id          BIGINT PRIMARY KEY,
	user_id     BIGINT NOT NULL,
	source      VARCHAR(32) NOT NULL,
	open_id     VARCHAR(128) NOT NULL,
	union_id    VARCHAR(128),
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT DEFAULT 0 NOT NULL
);

CREATE UNIQUE INDEX uk_user_oauth_source_openid ON sys_user_oauth (source, open_id);

COMMENT ON TABLE sys_user_oauth IS '用户第三方账号绑定（社交登录 source+open_id 唯一）';

-- ========== oauth_client ==========
CREATE TABLE sys_oauth_client (
	id                    BIGINT       PRIMARY KEY,
	tenant_id             VARCHAR(12),
	name                  VARCHAR(64)  NOT NULL,
	client_id             VARCHAR(64)  NOT NULL,
	client_secret         VARCHAR(255) NOT NULL,
	grant_types           VARCHAR(128) DEFAULT 'client_credentials' NOT NULL,
	scopes                VARCHAR(255),
	redirect_uri          VARCHAR(255),
	access_token_validity INT          DEFAULT 7200 NOT NULL,
	status                INT          DEFAULT 1 NOT NULL,
	remark                VARCHAR(255),
	create_time           TIMESTAMP,
	update_time           TIMESTAMP,
	is_deleted            INT          DEFAULT 0 NOT NULL
);

CREATE UNIQUE INDEX uk_oauth_client_id ON sys_oauth_client (client_id);

CREATE TABLE sys_oauth_log (
	id          BIGINT       PRIMARY KEY,
	tenant_id   VARCHAR(12),
	client_id   VARCHAR(64)  NOT NULL,
	api_path    VARCHAR(255),
	scope       VARCHAR(128),
	status      INT          DEFAULT 1 NOT NULL,
	ip          VARCHAR(64),
	msg         VARCHAR(255),
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT          DEFAULT 0 NOT NULL
);

CREATE INDEX idx_oauth_log_client ON sys_oauth_log (client_id);

COMMENT ON TABLE sys_oauth_client IS 'OAuth2 客户端（开放平台）';

COMMENT ON COLUMN sys_oauth_client.client_id IS '客户端标识';

COMMENT ON COLUMN sys_oauth_client.client_secret IS '客户端密钥';

COMMENT ON COLUMN sys_oauth_client.grant_types IS '授权类型（逗号分隔：client_credentials,authorization_code）';

COMMENT ON COLUMN sys_oauth_client.scopes IS '可授权的接口范围（逗号分隔）';

COMMENT ON COLUMN sys_oauth_client.redirect_uri IS '授权码回调地址';

COMMENT ON COLUMN sys_oauth_client.access_token_validity IS '令牌有效期（秒）';

COMMENT ON COLUMN sys_oauth_client.status IS '状态：1启用 0停用';

COMMENT ON TABLE sys_oauth_log IS '开放接口调用日志';

COMMENT ON COLUMN sys_oauth_log.status IS '状态：1放行 0拒绝';

-- ========== tenant_package ==========
CREATE TABLE sys_tenant_package (
	id          BIGINT       PRIMARY KEY,
	name        VARCHAR(64)  NOT NULL,
	menu_keys   CLOB,
	status      INT          DEFAULT 1 NOT NULL,
	remark      VARCHAR(255),
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT          DEFAULT 0 NOT NULL
);

ALTER TABLE sys_tenant ADD package_id BIGINT;

COMMENT ON TABLE sys_tenant_package IS '租户套餐（限定可用功能菜单）';

COMMENT ON COLUMN sys_tenant_package.menu_keys IS '套餐内可用菜单标识（前端路由 name，逗号分隔）';

COMMENT ON COLUMN sys_tenant_package.status IS '状态：1启用 0停用';

COMMENT ON COLUMN sys_tenant.package_id IS '所属套餐（NULL 表示不限功能）';

-- ========== tenant_datasource ==========
CREATE TABLE sys_tenant_datasource (
	id          BIGINT       PRIMARY KEY,
	tenant_code VARCHAR(12)  NOT NULL,
	ds_url      VARCHAR(255) NOT NULL,
	ds_username VARCHAR(64)  NOT NULL,
	ds_password VARCHAR(128) NOT NULL,
	status      INT          DEFAULT 1 NOT NULL,
	remark      VARCHAR(255),
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT          DEFAULT 0 NOT NULL
);

CREATE UNIQUE INDEX uk_tenant_ds_code ON sys_tenant_datasource (tenant_code);

CREATE TABLE biz_customer (
	id          BIGINT       PRIMARY KEY,
	tenant_id   VARCHAR(12),
	name        VARCHAR(64)  NOT NULL,
	phone       VARCHAR(32),
	remark      VARCHAR(255),
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT          DEFAULT 0 NOT NULL
);

COMMENT ON TABLE sys_tenant_datasource IS '租户独立数据源配置（动态多源隔离）';

COMMENT ON COLUMN sys_tenant_datasource.tenant_code IS '租户编号';

COMMENT ON COLUMN sys_tenant_datasource.ds_url IS '独立库 JDBC URL';

COMMENT ON COLUMN sys_tenant_datasource.status IS '状态：1启用 0停用';

COMMENT ON TABLE biz_customer IS '演示业务实体（客户）——按租户独立数据源路由';

-- ========== form ==========
CREATE TABLE sys_form (
	id          BIGINT       PRIMARY KEY,
	name        VARCHAR(64)  NOT NULL,
	form_key    VARCHAR(64)  NOT NULL,
	form_schema CLOB,
	form_option CLOB,
	status      INT          DEFAULT 1 NOT NULL,
	remark      VARCHAR(255),
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT          DEFAULT 0 NOT NULL
);

CREATE UNIQUE INDEX uk_form_key ON sys_form (form_key);

CREATE TABLE sys_form_data (
	id          BIGINT       PRIMARY KEY,
	form_key    VARCHAR(64)  NOT NULL,
	form_data   CLOB,
	submitter   BIGINT,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT          DEFAULT 0 NOT NULL
);

CREATE INDEX idx_form_data_key ON sys_form_data (form_key);

COMMENT ON TABLE sys_form IS '低代码表单定义（form-create schema）';

COMMENT ON COLUMN sys_form.form_schema IS '表单规则 CLOB（form-create rule）';

COMMENT ON COLUMN sys_form.form_option IS '表单配置 CLOB（form-create option）';

COMMENT ON TABLE sys_form_data IS '低代码表单填报数据';

COMMENT ON COLUMN sys_form_data.form_data IS '填报数据 CLOB';

-- ========== report_charts ==========
ALTER TABLE sys_report ADD charts CLOB;

COMMENT ON COLUMN sys_report.charts IS '多图表仪表盘配置 CLOB：[{dataset,chartType,title}]';

-- ========== attach_base_path ==========
ALTER TABLE sys_attach ADD base_path VARCHAR(255);

COMMENT ON COLUMN sys_attach.base_path IS '存储平台基础路径（授权流式下载定位文件用）';

-- ========== dict_status_color ==========
-- G59 字典运行时体系：为状态类字典项补标签颜色 + 新增登录结果字典
-- 用户状态标签着色（正常绿 / 停用红），供前端 ArtDictTag 纯字典驱动着色
UPDATE sys_dict SET color = '#67C23A' WHERE code = 'user_status' AND dict_key = '1';

UPDATE sys_dict SET color = '#F56C6C' WHERE code = 'user_status' AND dict_key = '0';

-- 登录结果字典（1 成功 / 0 失败），供登录日志页 ArtStatusTag 使用
INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_dict(id)) */ INTO sys_dict (id, parent_id, code, dict_key, dict_value, sort, is_sealed, color, create_time, is_deleted) VALUES
(1050000000000000010, 0,                   'login_result', 'login_result', '登录结果', 0, 1, NULL,      SYSDATE, 0),
(1050000000000000011, 1050000000000000010, 'login_result', '1',            '成功',     1, 0, '#67C23A', SYSDATE, 0),
(1050000000000000012, 1050000000000000010, 'login_result', '0',            '失败',     2, 0, '#F56C6C', SYSDATE, 0);

-- ========== user_button_perms ==========
-- G61 权限双通道：用户管理下按钮权限（menu_type=F）+ 授予 datatest 角色部分按钮，供非超管按钮门控实测
-- 按钮权限挂在「用户管理」菜单（id=102821679786000104）下，StpInterface 由角色→菜单派生 permission 进 buttons
INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_menu(id)) */ INTO sys_menu (id, parent_id, menu_name, menu_type, permission, sort, create_time, is_deleted) VALUES
(1061000000000000001, 102821679786000104, '新增用户', 'F', 'sys:user:add',    1, SYSDATE, 0),
(1061000000000000002, 102821679786000104, '编辑用户', 'F', 'sys:user:edit',   2, SYSDATE, 0),
(1061000000000000003, 102821679786000104, '删除用户', 'F', 'sys:user:remove', 3, SYSDATE, 0),
(1061000000000000004, 102821679786000104, '用户授权', 'F', 'sys:user:grant',  4, SYSDATE, 0),
(1061000000000000005, 102821679786000104, '重置密码', 'F', 'sys:user:reset',  5, SYSDATE, 0);

-- datatest 角色（id=102852046756000121）仅授予「新增用户」，演示非超管按真实权限码显隐按钮
INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_role_menu(id)) */ INTO sys_role_menu (id, role_id, menu_id, create_time, is_deleted) VALUES
(1061000000000000101, 102852046756000121, 1061000000000000001, SYSDATE, 0);

-- ========== client_policy_login_log ==========
-- G67 登录客户端差异化策略 + 登录日志增强
-- 登录客户端：平台级配置（无 tenant_id，规避 Flex 租户隔离，登录前无租户上下文即可加载）
CREATE TABLE sys_client (
	id              BIGINT PRIMARY KEY,
	client_id       VARCHAR(64) NOT NULL,
	client_name     VARCHAR(64) NOT NULL,
	captcha_enabled INT DEFAULT 1 NOT NULL,       -- 图形验证码开关（1 开 / 0 关）
	max_online      INT DEFAULT 0 NOT NULL,        -- 单账号最大在线终端数（0 = 不限）
	token_timeout   INT DEFAULT 2592000 NOT NULL,  -- 令牌有效期（秒）
	status          INT DEFAULT 1 NOT NULL,
	remark          VARCHAR(255),
	create_time     TIMESTAMP,
	update_time     TIMESTAMP,
	is_deleted      INT DEFAULT 0 NOT NULL
);

CREATE UNIQUE INDEX uk_sys_client_id ON sys_client (client_id);

COMMENT ON TABLE sys_client IS '登录客户端差异化策略（验证码开关/并发在线数/令牌有效期，一 client 一套）';

-- 内置客户端：web 管理后台（验证码开、不限在线、30 天）
INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_client(id)) */ INTO sys_client (id, client_id, client_name, captcha_enabled, max_online, token_timeout, status, create_time, is_deleted)
VALUES (6700000000000001, 'web', '管理后台', 1, 0, 2592000, 1, SYSDATE, 0);

-- 登录日志增强：User-Agent / 设备（tenant_id 列已存在，实体直接映射记录）
ALTER TABLE sys_login_log ADD user_agent VARCHAR(512);

ALTER TABLE sys_login_log ADD device     VARCHAR(32);

-- ========== oper_log_tenant ==========
-- G68 操作日志租户化：@Async 落库经 TenantTaskDecorator 透传租户，验证异步不丢隔离
ALTER TABLE sys_oper_log ADD tenant_id VARCHAR(12);

-- 存量日志回填默认租户，避免租户过滤后管理端视图为空
UPDATE sys_oper_log SET tenant_id = '000000' WHERE tenant_id IS NULL;

-- ========== tenant_lifecycle ==========
-- G70 租户生命周期：停用开关 + 账号数上限（expire_time 已由 V6 提供）
ALTER TABLE sys_tenant ADD status        INT DEFAULT 1 NOT NULL;

ALTER TABLE sys_tenant ADD account_count INT DEFAULT -1 NOT NULL;

COMMENT ON COLUMN sys_tenant.status IS '状态：1正常 0停用（停用后该租户禁止登录与访问）';

COMMENT ON COLUMN sys_tenant.account_count IS '账号数上限（-1 不限制）';

-- ========== tenant_datasource_isolation ==========
-- G71 数据源隔离系统化：隔离策略 + schema 模式 + 密码密文列宽
ALTER TABLE sys_tenant_datasource ADD isolation_type SMALLINT DEFAULT 1 NOT NULL;

ALTER TABLE sys_tenant_datasource ADD schema_name    VARCHAR(64);

ALTER TABLE sys_tenant_datasource MODIFY ds_password VARCHAR(255);

COMMENT ON COLUMN sys_tenant_datasource.isolation_type IS '隔离策略：1独立库(DATASOURCE) 2独立schema(同库search_path)';

COMMENT ON COLUMN sys_tenant_datasource.schema_name IS 'schema 隔离模式的目标 schema（PostgreSQL search_path）';

COMMENT ON COLUMN sys_tenant_datasource.ds_password IS '独立库密码（SM4 密文存储）';

-- ========== role_custom_sql ==========
-- G73 数据权限：角色自定义 SQL 规则（data_scope=6 时按此 SQL 片段过滤）
ALTER TABLE sys_role ADD custom_sql VARCHAR(512);

COMMENT ON COLUMN sys_role.custom_sql IS '自定义数据权限 SQL 片段（data_scope=6 生效，平台管理员配置）';

-- ========== user_field_perms ==========
-- G74 列级/字段级权限：用户管理下敏感字段的查看/明文按钮权限（menu_type=F），供角色按字段授权
-- 挂在「用户管理」菜单（id=102821679786000104）下，StpInterface 由角色→菜单派生 permission 进 buttons，
-- RoleAwareMaskProcessor 按这些权限码裁决 明文/脱敏/不可见。
INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_menu(id)) */ INTO sys_menu (id, parent_id, menu_name, menu_type, permission, sort, create_time, is_deleted) VALUES
(1074000000000000001, 102821679786000104, '查看手机号', 'F', 'sys:user:phone',        10, SYSDATE, 0),
(1074000000000000002, 102821679786000104, '手机号明文', 'F', 'sys:user:phone:plain',  11, SYSDATE, 0),
(1074000000000000003, 102821679786000104, '查看身份证', 'F', 'sys:user:idcard',       12, SYSDATE, 0),
(1074000000000000004, 102821679786000104, '身份证明文', 'F', 'sys:user:idcard:plain', 13, SYSDATE, 0);

-- datatest 角色（id=102852046756000121）仅授予「查看手机号（脱敏）」：演示非超管按字段权限
-- 手机号见脱敏、身份证不可见（无 idcard 权），与超管全明文形成对照
INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_role_menu(id)) */ INTO sys_role_menu (id, role_id, menu_id, create_time, is_deleted) VALUES
(1074000000000000101, 102852046756000121, 1074000000000000001, SYSDATE, 0);

-- ========== gen_metadata ==========
-- G75 代码生成器企业级重写：双表元数据（gen_table 表级 + gen_column 字段级在线配置）
-- 替代原单表 gen_config（仅 3 字段），支撑字段级控件/字典/查询项配置与表结构增量同步保留已编辑配置。
CREATE TABLE gen_table (
	id              BIGINT       PRIMARY KEY,
	table_name      VARCHAR(128) NOT NULL,
	table_comment   VARCHAR(255),
	entity_name     VARCHAR(128),
	module_name     VARCHAR(64),
	business_name   VARCHAR(64),
	function_name   VARCHAR(64),
	function_author VARCHAR(64),
	base_package    VARCHAR(128),
	table_prefix    VARCHAR(64),
	gen_type        VARCHAR(8)   DEFAULT 'zip' NOT NULL,
	parent_menu_id  BIGINT,
	options         VARCHAR(512),
	create_time     TIMESTAMP,
	update_time     TIMESTAMP,
	is_deleted      INT          DEFAULT 0 NOT NULL
);

CREATE UNIQUE INDEX uk_gen_table_name ON gen_table (table_name);

CREATE TABLE gen_column (
	id             BIGINT       PRIMARY KEY,
	table_id       BIGINT       NOT NULL,
	column_name    VARCHAR(128) NOT NULL,
	column_comment VARCHAR(255),
	column_type    VARCHAR(64),
	java_type      VARCHAR(64),
	java_field     VARCHAR(128),
	is_pk          INT          DEFAULT 0 NOT NULL,
	is_increment   INT          DEFAULT 0 NOT NULL,
	is_required    INT          DEFAULT 0 NOT NULL,
	is_insert      INT          DEFAULT 1 NOT NULL,
	is_edit        INT          DEFAULT 1 NOT NULL,
	is_list        INT          DEFAULT 1 NOT NULL,
	is_query       INT          DEFAULT 0 NOT NULL,
	query_type     VARCHAR(16)  DEFAULT 'EQ' NOT NULL,
	html_type      VARCHAR(32)  DEFAULT 'input' NOT NULL,
	dict_type      VARCHAR(64),
	sort           INT          DEFAULT 0 NOT NULL,
	create_time    TIMESTAMP,
	update_time    TIMESTAMP,
	is_deleted     INT          DEFAULT 0 NOT NULL
);

CREATE INDEX idx_gen_column_table ON gen_column (table_id);

-- 代码生成菜单权限码（配 GenController 写端点 @SaCheckPermission，挂系统管理下；admin 通配天然放行）
INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_menu(id)) */ INTO sys_menu (id, parent_id, menu_name, menu_type, permission, sort, create_time, is_deleted) VALUES
(1075000000000000001, 102821679785000176, '代码生成', 'C', 'sys:gen:list',   90, SYSDATE, 0),
(1075000000000000002, 1075000000000000001, '导入表',  'F', 'sys:gen:import', 1,  SYSDATE, 0),
(1075000000000000003, 1075000000000000001, '配置',    'F', 'sys:gen:edit',   2,  SYSDATE, 0),
(1075000000000000004, 1075000000000000001, '预览生成','F', 'sys:gen:preview',3,  SYSDATE, 0);

-- ========== drop_gen_config ==========
-- G75 代码生成器重写：移除旧生成器的单表配置 gen_config（已由 gen_table + gen_column 双表元数据取代）
DROP TABLE  gen_config;

-- ========== gen_tpl_category ==========
-- G76 主子表 + 树表生成：gen_table 扩展模板类别与关联配置
-- tpl_category：crud（单表，默认）/ tree（树表）/ master（主子表一对多）
ALTER TABLE gen_table ADD tpl_category      VARCHAR(16)  DEFAULT 'crud' NOT NULL;

-- 树表：父级字段列名（如 parent_id），导入时自动识别
ALTER TABLE gen_table ADD tree_parent_field VARCHAR(64);

-- 主子表：子表名 + 子表中指向主表的外键列 + 子表功能名
ALTER TABLE gen_table ADD sub_table_name    VARCHAR(128);

ALTER TABLE gen_table ADD sub_join_field    VARCHAR(64);

-- ========== gen_demo_tree_master ==========
-- G76 代码生成器 树表 / 主子表 生成演示目标表（供导入→配置→生成→drop-in 验收）
-- 树表：分类（parent_id 自关联）
CREATE TABLE gen_category (
	id            BIGINT       PRIMARY KEY,
	parent_id     BIGINT       DEFAULT 0 NOT NULL,
	category_name VARCHAR(64),
	sort          INT          DEFAULT 0 NOT NULL,
	create_time   TIMESTAMP,
	update_time   TIMESTAMP,
	is_deleted    INT          DEFAULT 0 NOT NULL
);

-- 主子表：订单（主）+ 订单明细（子，order_id 外键）
CREATE TABLE gen_order (
	id          BIGINT         PRIMARY KEY,
	order_no    VARCHAR(64),
	amount      NUMERIC(12, 2),
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT            DEFAULT 0 NOT NULL
);

CREATE TABLE gen_order_item (
	id           BIGINT       PRIMARY KEY,
	order_id     BIGINT,
	product_name VARCHAR(128),
	qty          INT,
	create_time  TIMESTAMP,
	update_time  TIMESTAMP,
	is_deleted   INT          DEFAULT 0 NOT NULL
);

-- ========== gen_ddl_rename ==========
-- G78 动态建表：字段改名追踪列 + DDL 执行权限码。
-- column_name_old 记录列的旧名，增量同步据此走 RENAME 而非 DROP+ADD，保数据不丢。
ALTER TABLE gen_column ADD column_name_old VARCHAR(128);

INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_menu(id)) */ INTO sys_menu (id, parent_id, menu_name, menu_type, permission, sort, create_time, is_deleted) VALUES
(1075000000000000005, 1075000000000000001, '动态建表', 'F', 'sys:gen:ddl', 4, SYSDATE, 0);

-- ========== dept_leader ==========
-- G80 多候选人：部门负责人字段，供"发起人部门负责人"候选人解析（assignment 监听器读取）。
ALTER TABLE sys_dept ADD leader_id BIGINT;

-- ========== oper_log_tamper_proof ==========
-- G85 操作日志防篡改：哈希链 + SM2 签名（等保三级审计完整性）
ALTER TABLE sys_oper_log ADD prev_hash   VARCHAR(64);

ALTER TABLE sys_oper_log ADD record_hash VARCHAR(64);

ALTER TABLE sys_oper_log ADD sign        CLOB;

COMMENT ON COLUMN sys_oper_log.prev_hash   IS '前一条记录哈希（链式防篡改，首条为创世 0）';

COMMENT ON COLUMN sys_oper_log.record_hash IS '本条记录 SM3 哈希（含 prev_hash，任一字段改动即失配）';

COMMENT ON COLUMN sys_oper_log.sign        IS '本条记录哈希的 SM2 签名（验签防伪造）';

-- ========== notify ==========
-- G88 多渠道消息统一调度：统一通知模板 + 渠道配置 + 发送流水；sys_user 补邮箱列（邮件渠道联系方式）

-- 统一通知模板（渠道无关）：subject/content 含 ${key} 占位，required_params 保存期由渲染器抽取落库，
-- channels 为该模板默认投递渠道（逗号分隔渠道编码），发送方未显式指定渠道时按此 fan-out
CREATE TABLE sys_notify_template (
	id              BIGINT       PRIMARY KEY,
	code            VARCHAR(64)  NOT NULL,
	name            VARCHAR(128) NOT NULL,
	subject         VARCHAR(255) NOT NULL,
	content         CLOB         NOT NULL,
	required_params VARCHAR(255),
	channels        VARCHAR(128) DEFAULT 'in_app' NOT NULL,
	status          INT          DEFAULT 1 NOT NULL,
	remark          VARCHAR(255),
	create_time     TIMESTAMP,
	update_time     TIMESTAMP,
	is_deleted      INT          DEFAULT 0 NOT NULL
);

CREATE UNIQUE INDEX uk_notify_template_code ON sys_notify_template (code);

COMMENT ON TABLE sys_notify_template IS '统一通知模板（渠道无关，${key} 占位，缺参发送期 fail-fast）';

COMMENT ON COLUMN sys_notify_template.required_params IS '必传占位参数（保存期正则从 subject/content 抽取，逗号分隔）';

COMMENT ON COLUMN sys_notify_template.channels IS '默认投递渠道（逗号分隔：in_app/mail/sms，wechat_mp 预留）';

-- 渠道配置（平台级基础设施，与 sys_sms 平台级通道先例一致；config CLOB 禁类名，按渠道编码映射 Java 配置类）
CREATE TABLE sys_notify_channel (
	id          BIGINT       PRIMARY KEY,
	channel     VARCHAR(16)  NOT NULL,
	name        VARCHAR(64)  NOT NULL,
	status      INT          DEFAULT 0 NOT NULL,
	config      CLOB,
	secret      VARCHAR(255),
	remark      VARCHAR(255),
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT          DEFAULT 0 NOT NULL
);

CREATE UNIQUE INDEX uk_notify_channel ON sys_notify_channel (channel);

COMMENT ON TABLE sys_notify_channel IS '通知渠道配置（库表驱动热更新；secret 列 SM4 加密存凭据，如 SMTP 密码）';

COMMENT ON COLUMN sys_notify_channel.config IS '渠道非敏感配置 CLOB（mail: host/port/username/from；in_app/sms 为空）';

-- 发送流水：一次 fan-out 按（渠道 × 接收人）一行，batch_id 关联同一次业务事件——
-- 重试/回执粒度须精确到单渠道单接收人（邮件 A 成功 B 失败可独立重试），故不采用"一单到底"。
-- append-only 流水不带 is_deleted（无逻辑删除语义，清理走归档/物理删除）
CREATE TABLE sys_notify_record (
	id               BIGINT      PRIMARY KEY,
	batch_id         BIGINT      NOT NULL,
	tenant_id        VARCHAR(12),
	template_code    VARCHAR(64)  NOT NULL,
	channel          VARCHAR(16)  NOT NULL,
	receiver_id      BIGINT,
	receiver_contact VARCHAR(255),
	subject          VARCHAR(255),
	content          CLOB,
	content_summary  VARCHAR(512),
	status           VARCHAR(16)  DEFAULT 'INIT' NOT NULL,
	error_msg        VARCHAR(512),
	cost_ms          BIGINT,
	retry_count      INT          DEFAULT 0 NOT NULL,
	next_retry_time  TIMESTAMP,
	create_time      TIMESTAMP,
	update_time      TIMESTAMP
);

CREATE INDEX idx_notify_record_batch ON sys_notify_record (batch_id);

CREATE INDEX idx_notify_record_retry ON sys_notify_record (status, next_retry_time);

COMMENT ON TABLE sys_notify_record IS '通知发送流水（租户隔离；状态 INIT/IGNORE/SUCCESS/FAILURE/DEAD，回执异步回填）';

COMMENT ON COLUMN sys_notify_record.receiver_contact IS '发送时联系方式快照（站内信=用户id，邮件=邮箱，短信=手机号）';

COMMENT ON COLUMN sys_notify_record.content_summary IS '渲染后内容摘要（截断 500 字符，列表展示用；重试取 content 全量）';

-- 邮件渠道联系方式：sys_user 补邮箱列（可空，管理端/API 录入，邮件渠道缺邮箱时该接收人记 IGNORE）
ALTER TABLE sys_user ADD email VARCHAR(128);

COMMENT ON COLUMN sys_user.email IS '邮箱（通知邮件渠道联系方式）';

-- 种子：welcome 统一模板（自 V26 站内信模板迁移，去掉建用户时未知的 ${role}，仅保留 ${name}；默认仅站内信渠道）
INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_notify_template(id)) */ INTO sys_notify_template (id, code, name, subject, content, required_params, channels, status, remark, create_time, is_deleted) VALUES
(1090000000000000010, 'welcome', '新用户欢迎通知', '欢迎 ${name}',
 '<p>你好 ${name}，欢迎加入 Mugsun 平台！如有疑问可查看右侧帮助文档。</p>',
 'name', 'in_app', 1, '新建用户成功后多渠道触达（V26 sys_message_template welcome 的统一模板化）', SYSDATE, 0);

-- 种子：渠道配置——站内信/短信默认启用（短信委托 sys_sms 平台级通道），邮件停用占位（配真实 SMTP 后启用）
INSERT INTO sys_notify_channel (id, channel, name, status, config, remark, create_time, is_deleted) VALUES
(1090000000000000021, 'in_app', '站内信', 1, '{}', '委托消息中心 MessageService（保留实时推送）', SYSDATE, 0),
(1090000000000000022, 'mail', '邮件', 0, '{"host":"smtp.example.com","port":465,"username":"","from":"noreply@mugsun.com"}', 'SMTP 凭据密码存 secret 列（SM4 加密）', SYSDATE, 0),
(1090000000000000023, 'sms', '短信', 1, '{}', '委托 SmsService（复用 sys_sms 库表热配置，不手写厂商签名）', SYSDATE, 0);

-- 种子：失败重试参数（代码常量兜底默认，此处落库支持运行时调整）
INSERT INTO sys_param (id, param_name, param_key, param_value, remark, create_time, is_deleted) VALUES
(900012, '通知重试扫描间隔(毫秒)', 'notify.retry.scan-interval-ms', '60000', '调度按此间隔扫描 FAILURE 且到期的发送流水', SYSDATE, 0),
(900013, '通知重试最大次数', 'notify.retry.max-times', '3', '单条流水最大重试次数，达到后转 DEAD 死信', SYSDATE, 0),
(900014, '通知重试退避基数(毫秒)', 'notify.retry.backoff-ms', '300000', '线性退避：下次重试时间 = 当前 + 基数 × 已重试次数', SYSDATE, 0);

-- ========== oss_cloud ==========
-- G89 对象存储多云：分片登记（FileRecorder.saveFilePart 落库，支撑分片上传/断点续传的分片追踪与清理）
-- + 私有附件预签名下载 URL 有效期参数种子

-- 分片上传的分片登记：x-file-storage FileRecorder 语义对齐 FilePartInfo 字段，
-- upload_id 关联一次分片上传会话，完成/中止时按 upload_id 级联清理（deleteFilePartByUploadId）
CREATE TABLE sys_attach_part (
	id            BIGINT       PRIMARY KEY,
	tenant_id     VARCHAR(12),
	platform      VARCHAR(64)  NOT NULL,
	upload_id     VARCHAR(128) NOT NULL,
	e_tag         VARCHAR(255),
	part_number   INT,
	part_size     BIGINT,
	hash_info     VARCHAR(512),
	last_modified TIMESTAMP,
	create_time   TIMESTAMP,
	update_time   TIMESTAMP,
	is_deleted    INT          DEFAULT 0 NOT NULL
);

CREATE INDEX idx_attach_part_upload ON sys_attach_part (upload_id);

COMMENT ON TABLE sys_attach_part IS '附件分片登记（x-file-storage 分片上传会话的分片追踪，upload_id 级联清理）';

COMMENT ON COLUMN sys_attach_part.upload_id IS '分片上传会话标识（平台侧 multipart uploadId）';

COMMENT ON COLUMN sys_attach_part.e_tag IS '分片 ETag（completeMultipartUpload 合并凭证）';

COMMENT ON COLUMN sys_attach_part.hash_info IS '分片摘要 CLOB（x-file-storage HashInfo 序列化，可空）';

-- 私有附件预签名下载 URL 有效期（秒）：云平台私有附件 download/{id} 签发限时 URL 用
INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_param(id)) */ INTO sys_param (id, param_name, param_key, param_value, remark, create_time, is_deleted) VALUES
(1091000000000000001, '私有下载签名URL有效期', 'oss.presigned-url-expire-seconds', '300',
 '云平台私有附件 download/{id} 签发的预签名 URL 有效期（秒），过期须重新授权获取', SYSDATE, 0);

-- ========== monitor_observability ==========
-- G90 全局可观测：访问日志（轻表无哈希链）+ 错误日志处理闭环 + 监控参数种子 + 权限锚点

-- 访问日志：全量请求流量（含 GET，采样仅对 GET 生效），轻表无哈希链——
-- 刻意不复用 sys_oper_log 落库路径（其 SM3 哈希链 synchronized 串行点无法承受全量 GET 流量）
CREATE TABLE sys_api_log (
	id            BIGINT PRIMARY KEY,
	trace_id      VARCHAR(64),
	title         VARCHAR(255),
	method        VARCHAR(255),
	request_method VARCHAR(8),
	request_uri   VARCHAR(512),
	ip            VARCHAR(64),
	user_agent    VARCHAR(512),
	operator      VARCHAR(64),
	tenant_id     VARCHAR(12),
	status        INT,
	duration      BIGINT,
	slow          INT          DEFAULT 0 NOT NULL,
	params        CLOB,
	error_msg     VARCHAR(512),
	create_time   TIMESTAMP,
	update_time   TIMESTAMP,
	is_deleted    INT          DEFAULT 0 NOT NULL
);

CREATE INDEX idx_api_log_trace ON sys_api_log (trace_id);

CREATE INDEX idx_api_log_time ON sys_api_log (create_time);

CREATE INDEX idx_api_log_slow ON sys_api_log (slow);

COMMENT ON TABLE sys_api_log IS '访问日志（全量请求流水；慢接口 slow=1 必记不受采样影响；params 结构化递归脱敏截断）';

COMMENT ON COLUMN sys_api_log.trace_id IS '全站链路追踪号（与响应头 X-Trace-Id 一致）';

COMMENT ON COLUMN sys_api_log.title IS '接口标题（@OperationLog ＞ @Operation ＞ @Tag ＞ uri 回退链）';

COMMENT ON COLUMN sys_api_log.status IS 'HTTP 响应状态码';

COMMENT ON COLUMN sys_api_log.slow IS '慢接口标记：1 超 monitor.access-log.slow-ms';

-- 错误日志：全局未捕获异常落库，栈顶四元组精确定位 + 处理闭环（0 未处理/1 已处理/2 已忽略认领）
CREATE TABLE sys_error_log (
	id              BIGINT PRIMARY KEY,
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
	stacktrace      CLOB,
	status          INT          DEFAULT 0 NOT NULL,
	handle_user     VARCHAR(64),
	handle_note     VARCHAR(512),
	handle_time     TIMESTAMP,
	create_time     TIMESTAMP,
	update_time     TIMESTAMP,
	is_deleted      INT          DEFAULT 0 NOT NULL
);

CREATE INDEX idx_error_log_trace ON sys_error_log (trace_id);

CREATE INDEX idx_error_log_status ON sys_error_log (status);

COMMENT ON TABLE sys_error_log IS '错误日志（未捕获异常；栈顶四元组定位；处理闭环 0 未处理/1 已处理/2 已忽略）';

COMMENT ON COLUMN sys_error_log.location_class IS '栈顶定位：首个 com.mugsun 业务栈帧类名（无则首帧）';

COMMENT ON COLUMN sys_error_log.stacktrace IS '完整堆栈（截断 8000）';

-- 监控参数种子（代码常量兜底默认，此处落库支持运行时调整）
INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_param(id)) */ INTO sys_param (id, param_name, param_key, param_value, remark, create_time, is_deleted) VALUES
(900015, '访问日志采样率(%)', 'monitor.access-log.sample-rate', '100', '仅对 GET 生效（写操作有 oper_log 留痕）；慢接口必记不受采样影响', SYSDATE, 0),
(900016, '慢接口阈值(毫秒)', 'monitor.access-log.slow-ms', '1000', '超过必记且 slow=1 标记', SYSDATE, 0),
(900017, '日志保留天数', 'monitor.log.retention-days', '30', 'api_log/error_log/oper_log 超期物理清理', SYSDATE, 0);

-- 监控权限锚点：页面菜单为前端静态路由驱动（不走 DB），此处仅作权限码载体供角色→菜单派生 buttons
INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_menu(id)) */ INTO sys_menu (id, parent_id, menu_name, menu_type, permission, sort, create_time, is_deleted) VALUES
(1092000000000000001, 0, '访问日志', 'C', 'sys:api-log:list', 90, SYSDATE, 0),
(1092000000000000002, 0, '错误日志', 'C', 'sys:error-log:list', 91, SYSDATE, 0),
(1092000000000000003, 1092000000000000002, '处理错误', 'F', 'sys:error-log:handle', 1, SYSDATE, 0),
(1092000000000000004, 1092000000000000002, '删除错误', 'F', 'sys:error-log:remove', 2, SYSDATE, 0),
(1092000000000000005, 0, '服务监控', 'C', 'sys:monitor:list', 92, SYSDATE, 0),
(1092000000000000006, 1092000000000000005, '数据库文档', 'F', 'sys:monitor:db-doc', 1, SYSDATE, 0);

-- ========== production_hardening ==========
-- V56 生产就绪加固：存量数据回填 + 唯一约束补齐 + 查询索引 + 脏数据清洗
-- 数据层安全与一致性加固（幂等执行）。

-- ① sys_oauth_client 存量行 tenant_id 回填：G66 加列后存量为 NULL 形成「UI 不可见但仍可用」的鬼影凭据
UPDATE sys_oauth_client SET tenant_id = '000000' WHERE tenant_id IS NULL;

-- ② OAuth 客户端 redirect_uri 回填：fail-closed 改造后未登记 redirect_uri 的客户端禁止授权码模式，
--    存量两个 dev 客户端补登记前端调试回调（生产环境应改登真实客户端地址）
UPDATE sys_oauth_client SET redirect_uri = 'http://localhost:3006/#/oauth-debug'
WHERE (redirect_uri IS NULL OR redirect_uri = '') AND is_deleted = 0;

-- ③ 核心唯一约束（部分索引 WHERE is_deleted=0，与平台逻辑删除规约一致）
CREATE UNIQUE INDEX  uk_tenant_code ON sys_tenant (tenant_code);

CREATE UNIQUE INDEX  uk_param_key ON sys_param (param_key);

CREATE UNIQUE INDEX  uk_dict_code_key ON sys_dict (code, dict_key);

CREATE UNIQUE INDEX  uk_user_role ON sys_user_role (user_id, role_id);

CREATE UNIQUE INDEX  uk_role_menu ON sys_role_menu (role_id, menu_id);

CREATE UNIQUE INDEX  uk_role_dept ON sys_role_dept (role_id, dept_id);

CREATE INDEX  uk_user_tenant_phone ON sys_user (tenant_id, phone);

-- ④ uk_serial_record 改部分唯一：原全量唯一使逻辑删除的旧记录永久阻塞同 code+date 新记录
DROP INDEX  uk_serial_record;

CREATE UNIQUE INDEX uk_serial_record ON sys_serial_number_record (serial_code, record_date);

-- ⑤ 高频大表查询覆盖索引（租户/用户 + 逻辑删除 + id 倒序分页，达梦无 IF NOT EXISTS）
CREATE INDEX  idx_user_tenant_del_id ON sys_user (tenant_id, is_deleted, id DESC);

CREATE INDEX  idx_user_tenant_dept_id ON sys_user (tenant_id, is_deleted, dept_id, id DESC);

CREATE INDEX  idx_oper_log_tenant_id ON sys_oper_log (tenant_id, is_deleted, id DESC);

CREATE INDEX  idx_login_log_id ON sys_login_log (is_deleted, id DESC);

CREATE INDEX  idx_login_log_tenant_del_id ON sys_login_log (tenant_id, is_deleted, id DESC);

CREATE INDEX  idx_api_log_tenant_id ON sys_api_log (tenant_id, is_deleted, id DESC);

CREATE INDEX  idx_error_log_tenant_del_id ON sys_error_log (tenant_id, is_deleted, id DESC);

CREATE INDEX  idx_data_audit_del_id ON sys_data_audit (is_deleted, id DESC);

CREATE INDEX  idx_message_user_del_id ON sys_message_user (user_id, is_deleted, id DESC);

CREATE INDEX  idx_notify_record_tenant_id ON sys_notify_record (tenant_id, id DESC);

-- ⑥ 脱敏值污染清洗：sensitive1 的手机号曾被脱敏串写回（写门控已堵路径，存量置 NULL）
UPDATE sys_user SET phone = NULL WHERE phone LIKE '%*%';

-- ⑦ G85 篡改样本复原：验收期被改 IP 的操作日志记录恢复原值（record_hash 系按原值计算，复原后链验签通过）
UPDATE sys_oper_log SET ip = '0:0:0:0:0:0:0:1' WHERE id = 103432781770000138 AND ip = '9.9.9.9';

-- ⑧ 已逻辑删除租户级联清理：其下用户/角色/部门同步逻辑删除（防「租户恢复」场景旧账号静默复活）
UPDATE sys_user SET is_deleted = 1, update_time = SYSDATE
  WHERE is_deleted = 0 AND tenant_id IN (SELECT tenant_code FROM sys_tenant WHERE is_deleted = 1);

UPDATE sys_role SET is_deleted = 1, update_time = SYSDATE
  WHERE is_deleted = 0 AND tenant_id IN (SELECT tenant_code FROM sys_tenant WHERE is_deleted = 1);

UPDATE sys_dept SET is_deleted = 1, update_time = SYSDATE
  WHERE is_deleted = 0 AND tenant_id IN (SELECT tenant_code FROM sys_tenant WHERE is_deleted = 1);

-- ⑨ V39/V45/V46 硬编码雪花 ID 说明：种子菜单/授权的父级/角色锚定需待 DataInitializer 播种后按业务键修正
--    （迁移期锚点菜单尚不存在，由 DataInitializer 启动时按 permission/role_code 幂等重锚）

-- ⑩ 孤儿历史密码清理：user_id 在 sys_user（含逻辑删除）完全不存在的审计残留
DELETE FROM sys_password_log WHERE user_id NOT IN (SELECT id FROM sys_user);

-- ========== gen_table_tenant ==========
-- V57 存量低代码表租户隔离补齐：gen 托管物理表统一补 tenant_id 列并回填平台租户
-- 背景：对抗审查发现低代码建表（V57 前）无 tenant_id 列，多租户共享读写违反隔离铁律；
--       DdlService.buildCreate 已改为新建默认携带，本迁移补齐存量。幂等（存在即跳过）。

-- skipped PostgreSQL DO block (达梦用 Java/应用层回填)

-- ========== menu_enhance ==========
-- V58 菜单管理字段补齐：图标 / 隐藏 / 页面缓存(keep-alive) / 外链新窗口
-- 全部幂等（ADD COLUMN ）；存量行由 DEFAULT 回填：默认显示、缓存、非外链

ALTER TABLE sys_menu ADD icon          VARCHAR(64);

ALTER TABLE sys_menu ADD is_hide       INT DEFAULT 0 NOT NULL;

ALTER TABLE sys_menu ADD is_keep_alive INT DEFAULT 1 NOT NULL;

ALTER TABLE sys_menu ADD is_external   INT DEFAULT 0 NOT NULL;

COMMENT ON COLUMN sys_menu.icon IS '图标（Iconify 名，如 ri:user-line，与前端路由 meta.icon 同体系）';

COMMENT ON COLUMN sys_menu.is_hide IS '是否隐藏（0 显示 / 1 隐藏，隐藏后不出现在侧边栏）';

COMMENT ON COLUMN sys_menu.is_keep_alive IS '是否缓存页面（0 不缓存 / 1 缓存，对应路由 keepAlive）';

COMMENT ON COLUMN sys_menu.is_external IS '是否外链（0 否 / 1 是，外链新窗口打开）';

-- ========== login_log_ua_location ==========
-- W2 登录日志增强：UA 解析（浏览器/操作系统）+ IP 归属地
-- browser/os 由登录写入时 Hutool UserAgentUtil 解析 user_agent 落列；login_location 由 ip2region 离线库解析
-- （开关 mugsun.ip2region.enabled 缺省关闭、xdb 外置，未开启/历史行一律为 NULL，列表直接展示空值）

ALTER TABLE sys_login_log ADD browser        VARCHAR(64);

ALTER TABLE sys_login_log ADD os             VARCHAR(64);

ALTER TABLE sys_login_log ADD login_location VARCHAR(128);

COMMENT ON COLUMN sys_login_log.browser IS '浏览器（登录时 UA 解析落列）';

COMMENT ON COLUMN sys_login_log.os IS '操作系统（登录时 UA 解析落列）';

COMMENT ON COLUMN sys_login_log.login_location IS 'IP 归属地（ip2region 离线解析，开关关闭/内网/未命中为 NULL）';

ALTER TABLE sys_menu ADD is_public INT DEFAULT 0 NOT NULL;

COMMENT ON COLUMN sys_menu.component IS '前端视图路径（如 /system/user → views/system/user/index.vue；目录为 /index/index）';

COMMENT ON COLUMN sys_menu.is_public IS '是否公共菜单（0 按角色授权 / 1 任意登录可见）';

-- 清理历史 E2E 遗留垃圾菜单
DELETE FROM sys_role_menu WHERE menu_id IN (SELECT id FROM sys_menu WHERE menu_name LIKE 'e2e_menu_%');

DELETE FROM sys_menu WHERE menu_name LIKE 'e2e_menu_%';

-- 系统管理目录自播种（全新库 Flyway 先于 DataInitializer 运行，须自给自足；幂等。
-- 必须先于下方 UPDATE/子菜单插入：否则全新库父级不存在，日志三件套滞留根级）
INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_menu(id)) */ INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, sort, icon, is_public, create_time, is_deleted)
SELECT 1200000000000000001, 0, '系统管理', '/system', '/index/index', 'M', 2, 'ri:settings-2-line', 0, SYSDATE, 0
WHERE NOT EXISTS (SELECT 1 FROM sys_menu WHERE path = '/system' AND is_deleted = 0);

-- 用户管理自播种（按钮行（F）按业务键重锚依赖此节点存在）
INSERT INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, permission, sort, icon, is_public, create_time, is_deleted)
SELECT 1200000000000000101, (SELECT id FROM sys_menu WHERE path = '/system' AND is_deleted = 0 LIMIT 1),
	'用户管理', '/system/user', '/system/user', 'C', 'sys:user:list', 1, 'ri:user-line', 0, SYSDATE, 0
WHERE NOT EXISTS (SELECT 1 FROM sys_menu WHERE path = '/system/user' AND is_deleted = 0);

-- 既有节点归位（图标/组件/父级/排序），不动主键（角色授权引用不失效）
UPDATE sys_menu SET icon = 'ri:settings-2-line', component = '/index/index', sort = 2 WHERE path = '/system' AND is_deleted = 0;

UPDATE sys_menu SET icon = 'ri:user-line', component = '/system/user', menu_type = 'C', sort = 1, permission = 'sys:user:list' WHERE path = '/system/user' AND is_deleted = 0;

UPDATE sys_menu SET path = '/system/gen', component = '/system/gen', icon = 'ri:code-box-line', sort = 15
	WHERE permission = 'sys:gen:list' AND is_deleted = 0 AND (path IS NULL OR path = '');

UPDATE sys_menu SET path = '/system/api-log', component = '/system/api-log', icon = 'ri:global-line', sort = 32,
	parent_id = (SELECT id FROM sys_menu WHERE path = '/system' AND is_deleted = 0 LIMIT 1)
	WHERE permission = 'sys:api-log:list' AND is_deleted = 0 AND (path IS NULL OR path = '');

UPDATE sys_menu SET path = '/system/error-log', component = '/system/error-log', icon = 'ri:error-warning-line', sort = 33,
	parent_id = (SELECT id FROM sys_menu WHERE path = '/system' AND is_deleted = 0 LIMIT 1)
	WHERE permission = 'sys:error-log:list' AND is_deleted = 0 AND (path IS NULL OR path = '');

UPDATE sys_menu SET path = '/system/monitor', component = '/system/monitor', icon = 'ri:line-chart-line', sort = 34,
	parent_id = (SELECT id FROM sys_menu WHERE path = '/system' AND is_deleted = 0 LIMIT 1)
	WHERE permission = 'sys:monitor:list' AND is_deleted = 0 AND (path IS NULL OR path = '');

-- 工作台分组（console 公共：任何登录用户落点）
INSERT INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, sort, icon, is_public, create_time, is_deleted)
SELECT v.id, v.pid, v.name, v.path, v.component, v.mtype, v.sort, v.icon, v.pub, SYSDATE, 0
FROM (
	SELECT 1200000000000000010 AS id, 0 AS pid, '工作台' AS name, '/dashboard' AS path, '/index/index' AS component, 'M' AS mtype, 1 AS sort, 'ri:dashboard-line' AS icon, 0 AS pub FROM DUAL
	UNION ALL
	SELECT 1200000000000000011, 1200000000000000010, '工作台', '/dashboard/console', '/dashboard/console', 'C', 1, 'ri:dashboard-line', 1 FROM DUAL
) v
WHERE NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.path = v.path AND x.is_deleted = 0);

-- 系统管理子菜单（parent 按 /system 解析；user/gen/api-log/error-log/monitor 已存在不重复插）
INSERT INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, sort, icon, is_public, create_time, is_deleted)
SELECT v.id, p.id, v.name, v.path, v.component, 'C', v.sort, v.icon, v.pub, SYSDATE, 0
FROM (
	SELECT 1200000000000000102 AS id, '角色管理' AS name, '/system/role' AS path, '/system/role' AS component, 2 AS sort, 'ri:user-settings-line' AS icon, 0 AS pub FROM DUAL
	UNION ALL
	SELECT 1200000000000000103, '部门管理', '/system/dept', '/system/dept', 3, 'ri:organization-chart', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000104, '岗位管理', '/system/post', '/system/post', 4, 'ri:contacts-book-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000105, '参数管理', '/system/param', '/system/param', 5, 'ri:settings-3-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000106, '接口加解密', '/system/crypto', '/system/crypto', 6, 'ri:shield-keyhole-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000107, '邮件模板', '/system/mail-template', '/system/mail-template', 7, 'ri:mail-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000108, '字典管理', '/system/dict', '/system/dict', 8, 'ri:book-2-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000109, '业务字典', '/system/dict-biz', '/system/dict-biz', 9, 'ri:book-marked-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000110, '通知公告', '/system/notice', '/system/notice', 10, 'ri:notification-2-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000111, '我的通知', '/system/my-notice', '/system/my-notice', 11, 'ri:mail-open-line', 1 FROM DUAL
	UNION ALL
	SELECT 1200000000000000112, '附件管理', '/system/attach', '/system/attach', 12, 'ri:folder-2-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000113, '存储配置', '/system/oss', '/system/oss', 13, 'ri:cloud-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000114, '短信配置', '/system/sms', '/system/sms', 14, 'ri:message-2-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000116, '在线表单', '/system/online-form', '/system/online-form', 16, 'ri:table-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000117, '动态建表', '/system/gen-modeling', '/system/gen-modeling', 17, 'ri:database-2-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000118, '表单设计', '/system/form-designer', '/system/form-designer', 18, 'ri:file-edit-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000119, '流程定义', '/system/flow-def', '/system/flow-def', 19, 'ri:git-branch-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000120, '待办工作台', '/system/flow-todo', '/system/flow-todo', 20, 'ri:task-line', 1 FROM DUAL
	UNION ALL
	SELECT 1200000000000000121, '审批中心', '/system/flow-center', '/system/flow-center', 21, 'ri:inbox-archive-line', 1 FROM DUAL
	UNION ALL
	SELECT 1200000000000000122, '流程设计', '/system/flow-graph', '/system/flow-graph', 22, 'ri:node-tree', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000123, '定时任务', '/system/job', '/system/job', 23, 'ri:timer-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000124, '报表管理', '/system/report', '/system/report', 24, 'ri:bar-chart-2-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000125, '登录日志', '/system/login-log', '/system/login-log', 25, 'ri:shield-keyhole-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000126, '在线会话', '/system/online', '/system/online', 26, 'ri:computer-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000127, '登录客户端', '/system/client', '/system/client', 27, 'ri:device-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000128, '行政区划', '/system/region', '/system/region', 28, 'ri:map-pin-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000129, '操作日志', '/system/log', '/system/log', 29, 'ri:file-list-3-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000130, '变更记录', '/system/data-audit', '/system/data-audit', 30, 'ri:history-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000131, '帮助文档', '/system/help-doc', '/system/help-doc', 31, 'ri:question-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000135, '更新日志', '/system/changelog', '/system/changelog', 35, 'ri:git-branch-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000136, '意见反馈', '/system/feedback', '/system/feedback', 36, 'ri:feedback-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000137, '我的消息', '/system/message', '/system/message', 37, 'ri:notification-2-line', 1 FROM DUAL
	UNION ALL
	SELECT 1200000000000000138, '发送站内信', '/system/message-send', '/system/message-send', 38, 'ri:send-plane-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000139, '消息模板', '/system/message-template', '/system/message-template', 39, 'ri:mail-settings-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000140, '缓存管理', '/system/cache', '/system/cache', 40, 'ri:database-2-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000141, '个人中心', '/system/user-center', '/system/user-center', 41, 'ri:user-line', 1 FROM DUAL
	UNION ALL
	SELECT 1200000000000000142, '菜单管理', '/system/menu', '/system/menu', 42, 'ri:menu-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000171, '单号规则', '/system/serial-number', '/system/serial-number', 43, 'ri:hashtag', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000175, '通知渠道', '/system/notify-channel', '/system/notify-channel', 44, 'ri:router-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000178, '通知模板', '/system/notify-template', '/system/notify-template', 45, 'ri:draft-line', 0 FROM DUAL
) v
JOIN sys_menu p ON p.path = '/system' AND p.is_deleted = 0
WHERE NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.path = v.path AND x.is_deleted = 0);

-- 个人中心默认隐藏（经头像菜单进入，不占侧边栏）
UPDATE sys_menu SET is_hide = 1 WHERE path = '/system/user-center' AND is_deleted = 0;

-- 租户运营分组
INSERT INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, sort, icon, is_public, create_time, is_deleted)
SELECT v.id, v.pid, v.name, v.path, v.component, v.mtype, v.sort, v.icon, v.pub, SYSDATE, 0
FROM (
	SELECT 1200000000000000020 AS id, 0 AS pid, '租户运营' AS name, '/saas' AS path, '/index/index' AS component, 'M' AS mtype, 3 AS sort, 'ri:community-line' AS icon, 0 AS pub FROM DUAL
	UNION ALL
	SELECT 1200000000000000201, 1200000000000000020, '租户管理', '/saas/tenant', '/system/tenant', 'C', 1, 'ri:building-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000202, 1200000000000000020, '租户套餐', '/saas/tenant-package', '/system/tenant-package', 'C', 2, 'ri:price-tag-3-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000203, 1200000000000000020, '租户数据源', '/saas/tenant-datasource', '/system/tenant-datasource', 'C', 3, 'ri:database-2-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000204, 1200000000000000020, '客户管理', '/saas/customer', '/system/customer', 'C', 4, 'ri:contacts-book-line', 0 FROM DUAL
) v
WHERE NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.path = v.path AND x.is_deleted = 0);

-- 开放平台分组
INSERT INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, sort, icon, is_public, create_time, is_deleted)
SELECT v.id, v.pid, v.name, v.path, v.component, v.mtype, v.sort, v.icon, v.pub, SYSDATE, 0
FROM (
	SELECT 1200000000000000030 AS id, 0 AS pid, '开放平台' AS name, '/open-platform' AS path, '/index/index' AS component, 'M' AS mtype, 4 AS sort, 'ri:apps-2-line' AS icon, 0 AS pub FROM DUAL
	UNION ALL
	SELECT 1200000000000000031, 1200000000000000030, 'API密钥', '/open-platform/api-key', '/system/api-key', 'C', 1, 'ri:key-2-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000032, 1200000000000000030, '客户端管理', '/open-platform/oauth-client', '/system/oauth-client', 'C', 2, 'ri:apps-2-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000033, 1200000000000000030, '接口调试', '/open-platform/oauth-debug', '/system/oauth-debug', 'C', 3, 'ri:terminal-box-line', 0 FROM DUAL
	UNION ALL
	SELECT 1200000000000000034, 1200000000000000030, '调用日志', '/open-platform/oauth-log', '/system/oauth-log', 'C', 4, 'ri:file-list-3-line', 0 FROM DUAL
) v
WHERE NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.path = v.path AND x.is_deleted = 0);

-- ========== user_avatar_forget_password ==========
-- W5 登录体验增强：sys_user 补头像列 + 忘记密码邮件模板种子
-- avatar：个人中心头像（附件体系公开区 URL，实体未建模——SysUser 冻结，读写走 Db 行级 SQL）
-- forget_password 模板：忘记密码链路（/auth/forget-code）按 ${code} 渲染下发 6 位重置验证码

ALTER TABLE sys_user ADD avatar VARCHAR(255);

COMMENT ON COLUMN sys_user.avatar IS '头像 URL（个人中心上传，/system/file/upload 公开区产物）';

-- 忘记密码验证码邮件模板（与 login_2fa 同格式；id 段沿用 91xxxx 邮件模板序列）
INSERT INTO sys_mail_template (id, code, name, subject, content, status, create_time, is_deleted) VALUES
 (910002, 'forget_password', '忘记密码重置验证码', '【Mugsun】密码重置验证码', '您的密码重置验证码是 ${code}，5 分钟内有效，请勿泄露。如非本人操作请忽略。', 1, SYSDATE, 0);

-- ========== status_dict_seed ==========
-- W5-H6 字典标签铺开：notice 分类 / feedback 状态 / 流程实例状态 / 错误日志处理状态 字典种子，
-- 供前端 ArtDictTag 纯字典驱动着色，替代各页手写文案 map（颜色沿用 Element 色系）
INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_dict(id)) */ INTO sys_dict (id, parent_id, code, dict_key, dict_value, sort, is_sealed, color, create_time, is_deleted) VALUES
-- 通知公告分类（views/system/notice 分类列）
(1050000000000000101, 0,                   'notice_category', 'notice_category', '通知公告分类', 0, 1, NULL,      SYSDATE, 0),
(1050000000000000102, 1050000000000000101, 'notice_category', 'notice',          '通知',        1, 0, '#409EFF', SYSDATE, 0),
(1050000000000000103, 1050000000000000101, 'notice_category', 'announcement',    '公告',        2, 0, '#67C23A', SYSDATE, 0),
(1050000000000000104, 1050000000000000101, 'notice_category', 'warning',         '预警',        3, 0, '#E6A23C', SYSDATE, 0),
-- 反馈处理状态（views/system/feedback 状态列：0 未处理 / 1 已处理）
(1050000000000000111, 0,                   'feedback_status', 'feedback_status', '反馈处理状态', 0, 1, NULL,      SYSDATE, 0),
(1050000000000000112, 1050000000000000111, 'feedback_status', '0',               '未处理',      1, 0, '#909399', SYSDATE, 0),
(1050000000000000113, 1050000000000000111, 'feedback_status', '1',               '已处理',      2, 0, '#67C23A', SYSDATE, 0),
-- 流程实例状态（views/system/flow-todo 抄送状态列/时间线，对应 warm-flow FlowStatus）
(1050000000000000121, 0,                   'flow_status', 'flow_status', '流程实例状态', 0,  1, NULL,      SYSDATE, 0),
(1050000000000000122, 1050000000000000121, 'flow_status', '0',           '待提交',       1,  0, '#909399', SYSDATE, 0),
(1050000000000000123, 1050000000000000121, 'flow_status', '1',           '审批中',       2,  0, '#409EFF', SYSDATE, 0),
(1050000000000000124, 1050000000000000121, 'flow_status', '2',           '已通过',       3,  0, '#67C23A', SYSDATE, 0),
(1050000000000000125, 1050000000000000121, 'flow_status', '3',           '自动完成',     4,  0, '#67C23A', SYSDATE, 0),
(1050000000000000126, 1050000000000000121, 'flow_status', '4',           '已终止',       5,  0, '#F56C6C', SYSDATE, 0),
(1050000000000000127, 1050000000000000121, 'flow_status', '5',           '已作废',       6,  0, '#F56C6C', SYSDATE, 0),
(1050000000000000128, 1050000000000000121, 'flow_status', '6',           '已撤销',       7,  0, '#909399', SYSDATE, 0),
(1050000000000000129, 1050000000000000121, 'flow_status', '7',           '已取回',       8,  0, '#909399', SYSDATE, 0),
(1050000000000000130, 1050000000000000121, 'flow_status', '8',           '已完成',       9,  0, '#67C23A', SYSDATE, 0),
(1050000000000000131, 1050000000000000121, 'flow_status', '9',           '已退回',       10, 0, '#E6A23C', SYSDATE, 0),
(1050000000000000132, 1050000000000000121, 'flow_status', '10',          '已失效',       11, 0, '#909399', SYSDATE, 0),
(1050000000000000133, 1050000000000000121, 'flow_status', '11',          '已拿回',       12, 0, '#E6A23C', SYSDATE, 0),
(1050000000000000134, 1050000000000000121, 'flow_status', '12',          '已重启',       13, 0, '#409EFF', SYSDATE, 0),
(1050000000000000135, 1050000000000000121, 'flow_status', '13',          '暂存',         14, 0, '#909399', SYSDATE, 0),
-- 错误日志处理状态（views/system/error-log 状态列：0 未处理 / 1 已处理 / 2 已忽略）
(1050000000000000141, 0,                   'error_log_status', 'error_log_status', '错误日志处理状态', 0, 1, NULL,      SYSDATE, 0),
(1050000000000000142, 1050000000000000141, 'error_log_status', '0',               '未处理',        1, 0, '#E6A23C', SYSDATE, 0),
(1050000000000000143, 1050000000000000141, 'error_log_status', '1',               '已处理',        2, 0, '#67C23A', SYSDATE, 0),
(1050000000000000144, 1050000000000000141, 'error_log_status', '2',               '已忽略',        3, 0, '#909399', SYSDATE, 0);

-- ========== track ==========
-- G99 埋点：业务库权限锚点与参数种子（埋点业务表在独立 track 库，见 db/track/migration/T1 起）
-- 菜单按 V60 全量路由风格（path/component/icon 驱动前端动态路由），挂 /system 目录下，sort 接续既有子菜单（已用至 42）

-- 埋点分析五页（C）：概览/事件/性能/错误/接入
INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_menu(id)) */ INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, permission, sort, icon, is_public, create_time, is_deleted)
SELECT v.id, p.id, v.name, v.path, v.component, 'C', v.perm, v.sort, v.icon, 0, SYSDATE, 0
FROM (
	SELECT 1093000000000000001 AS id, '埋点概览' AS name, '/system/track-overview' AS path, '/system/track-overview' AS component, 'sys:track-overview:list' AS perm, 43 AS sort, 'ri:bar-chart-box-line' AS icon FROM DUAL
	UNION ALL
	SELECT 1093000000000000002, '事件分析', '/system/track-event', '/system/track-event', 'sys:track-event:list', 44, 'ri:cursor-line' FROM DUAL
	UNION ALL
	SELECT 1093000000000000003, '性能分析', '/system/track-perf', '/system/track-perf', 'sys:track-perf:list', 45, 'ri:speed-line' FROM DUAL
	UNION ALL
	SELECT 1093000000000000004, '错误监控', '/system/track-error', '/system/track-error', 'sys:track-error:list', 46, 'ri:bug-line' FROM DUAL
	UNION ALL
	SELECT 1093000000000000005, '埋点接入', '/system/track-app', '/system/track-app', 'sys:track-app:list', 47, 'ri:plug-line' FROM DUAL
) v
JOIN sys_menu p ON p.path = '/system' AND p.is_deleted = 0
WHERE NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.path = v.path AND x.is_deleted = 0);

-- 埋点接入按钮权限（F，挂「埋点接入」页下；回放查看为 G100 预留）
INSERT INTO sys_menu (id, parent_id, menu_name, menu_type, permission, sort, create_time, is_deleted)
SELECT v.id, 1093000000000000005, v.name, 'F', v.perm, v.sort, SYSDATE, 0
FROM (
	SELECT 1093000000000000006 AS id, '新增应用' AS name, 'sys:track-app:add' AS perm, 1 AS sort FROM DUAL
	UNION ALL
	SELECT 1093000000000000007, '编辑应用', 'sys:track-app:edit', 2 FROM DUAL
	UNION ALL
	SELECT 1093000000000000008, '回放查看', 'sys:track-replay:view', 3 FROM DUAL
) v
WHERE NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.permission = v.perm AND x.is_deleted = 0);

-- 埋点参数种子（代码常量兜底默认见 TrackConstants，此处落库支持运行时调整）
INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_param(id)) */ INTO sys_param (id, param_name, param_key, param_value, remark, create_time, is_deleted) VALUES
(900018, '埋点摄入限流(次/分/IP)', 'track.collect.rate-limit', '600', 'collect 端点单 IP 滑窗限流', SYSDATE, 0),
(900019, '埋点单批最大事件数', 'track.collect.batch-max', '100', '超过截断并计数', SYSDATE, 0),
(900020, '埋点明细保留天数(默认)', 'track.retention-days', '90', '新应用默认值；分区清理依据', SYSDATE, 0);

-- ========== track_menu_top ==========
-- 埋点看板菜单升级：「埋点分析」从系统管理子菜单提升为顶级菜单（与工作台/系统管理同级，幂等）
-- 新结构：埋点分析(M /track) ├ 数据概览 /track/overview ├ 事件分析 /track/event
--         ├ 性能分析 /track/perf ├ 错误监控 /track/error └ 接入管理 /track/app
-- 会话回放页（/track/replay）为后续波次预留：页面未建不播菜单，避免菜单指向 404

-- 埋点分析顶级目录自播种（全新库 Flyway 先于 DataInitializer 运行，须自给自足；幂等。
-- 必须先于下方子菜单 UPDATE：否则全新库父级不存在，看板页滞留原目录）
INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_menu(id)) */ INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, sort, icon, is_public, create_time, is_deleted)
SELECT 1093100000000000001, 0, '埋点分析', '/track', '/index/index', 'M', 2, 'ri:line-chart-line', 0, SYSDATE, 0
WHERE NOT EXISTS (SELECT 1 FROM sys_menu WHERE path = '/track' AND is_deleted = 0);

-- 根级排序归位：埋点分析紧跟工作台(1)之后，系统管理/租户运营/开放平台顺移一位（只动 sort，不动主键）
UPDATE sys_menu SET menu_name = '埋点分析', component = '/index/index', menu_type = 'M', parent_id = 0, sort = 2, icon = 'ri:line-chart-line'
	WHERE path = '/track' AND is_deleted = 0;

UPDATE sys_menu SET sort = 3 WHERE path = '/system' AND is_deleted = 0;

UPDATE sys_menu SET sort = 4 WHERE path = '/saas' AND is_deleted = 0;

UPDATE sys_menu SET sort = 5 WHERE path = '/open-platform' AND is_deleted = 0;

-- 看板五页（C）迁入埋点分析目录：path/component/parent/sort/名称归位，按权限业务键锚定，主键不动（角色授权不失效）
UPDATE sys_menu SET menu_name = '数据概览', path = '/track/overview', component = '/track/overview', sort = 1,
	parent_id = (SELECT id FROM sys_menu WHERE path = '/track' AND is_deleted = 0 LIMIT 1)
	WHERE permission = 'sys:track-overview:list' AND is_deleted = 0;

UPDATE sys_menu SET menu_name = '事件分析', path = '/track/event', component = '/track/event', sort = 2,
	parent_id = (SELECT id FROM sys_menu WHERE path = '/track' AND is_deleted = 0 LIMIT 1)
	WHERE permission = 'sys:track-event:list' AND is_deleted = 0;

UPDATE sys_menu SET menu_name = '性能分析', path = '/track/perf', component = '/track/perf', sort = 3,
	parent_id = (SELECT id FROM sys_menu WHERE path = '/track' AND is_deleted = 0 LIMIT 1)
	WHERE permission = 'sys:track-perf:list' AND is_deleted = 0;

UPDATE sys_menu SET menu_name = '错误监控', path = '/track/error', component = '/track/error', sort = 4,
	parent_id = (SELECT id FROM sys_menu WHERE path = '/track' AND is_deleted = 0 LIMIT 1)
	WHERE permission = 'sys:track-error:list' AND is_deleted = 0;

UPDATE sys_menu SET menu_name = '接入管理', path = '/track/app', component = '/track/app', sort = 5,
	parent_id = (SELECT id FROM sys_menu WHERE path = '/track' AND is_deleted = 0 LIMIT 1)
	WHERE permission = 'sys:track-app:list' AND is_deleted = 0;

-- 接入管理页按钮（F：sys:track-app:add/edit、sys:track-replay:view）parent 仍锚接入管理页主键（未变），无需调整

-- ========== track_replay ==========
-- G100 会话回放：业务库权限锚点与参数种子（回放元数据/本体在 track 库与对象存储，见 T3 起）
-- 「会话回放」页挂 V64 提升后的顶级「埋点分析」目录（/track）下，sort 接续接入管理(5)；
-- V63 预留的「回放查看」按钮（F，sys:track-replay:view）改挂该页下，权限码不变（角色授权不失效）

INSERT INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, permission, sort, icon, is_public, create_time, is_deleted)
SELECT 1093000000000000009, p.id, '会话回放', '/track/replay', '/track/replay', 'C', 'sys:track-replay:list', 6, 'ri:play-circle-line', 0, SYSDATE, 0
FROM sys_menu p
WHERE p.path = '/track' AND p.is_deleted = 0
  AND NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.path = '/track/replay' AND x.is_deleted = 0);

UPDATE sys_menu SET parent_id = 1093000000000000009
WHERE id = 1093000000000000008 AND permission = 'sys:track-replay:view' AND is_deleted = 0;

-- 回放参数种子（代码常量兜底默认见 TrackConstants，此处落库支持运行时调整）
INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_param(id)) */ INTO sys_param (id, param_name, param_key, param_value, remark, create_time, is_deleted) VALUES
(900021, '回放单会话累计上限(字节)', 'track.replay.session-max-bytes', '20971520', '解压后口径；超限 413 并封禁该会话后续块', SYSDATE, 0);

-- ========== track_user_api ==========
-- G102 用户细查：业务库权限锚点与参数种子（时间线索引/应用开关列在 track 库，见 T7）
-- 「用户细查」页挂顶级「埋点分析」目录（/track）下，sort 接续会话回放(6)；
-- 「查看接口响应体」按钮（F，sys:track-user:view-body）挂该页下（最高敏感，读取必留痕审计）

INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_menu(id)) */ INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, permission, sort, icon, is_public, create_time, is_deleted)
SELECT 1093000000000000010, p.id, '用户细查', '/track/user', '/track/user', 'C', 'sys:track-user:list', 7, 'ri:user-search-line', 0, SYSDATE, 0
FROM sys_menu p
WHERE p.path = '/track' AND p.is_deleted = 0
  AND NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.path = '/track/user' AND x.is_deleted = 0);

INSERT INTO sys_menu (id, parent_id, menu_name, menu_type, permission, sort, create_time, is_deleted)
SELECT 1093000000000000011, 1093000000000000010, '查看接口响应体', 'F', 'sys:track-user:view-body', 1, SYSDATE, 0
WHERE NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.permission = 'sys:track-user:view-body' AND x.is_deleted = 0);

-- 响应体参数种子（代码常量兜底默认见 TrackConstants，此处落库支持运行时调整）
INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_param(id)) */ INTO sys_param (id, param_name, param_key, param_value, remark, create_time, is_deleted) VALUES
(900022, '接口响应体上限(字节)', 'track.api-body.max-bytes', '1048576', '单个接口响应体采集上限（安全阀，防大导出响应打爆存储）；解压后口径，超限 413 不采', SYSDATE, 0);

-- ========== track_funnel_retention ==========
-- G103 漏斗分析 + 留存分析：业务库权限锚点（两能力走埋点库明细限窗即席查询，无新表）
-- 「漏斗分析」「留存分析」页挂顶级「埋点分析」目录（/track）下，sort 接续用户细查(7)

INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_menu(id)) */ INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, permission, sort, icon, is_public, create_time, is_deleted)
SELECT 1093000000000000012, p.id, '漏斗分析', '/track/funnel', '/track/funnel', 'C', 'sys:track-funnel:list', 8, 'ri:filter-3-line', 0, SYSDATE, 0
FROM sys_menu p
WHERE p.path = '/track' AND p.is_deleted = 0
  AND NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.path = '/track/funnel' AND x.is_deleted = 0);

INSERT INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, permission, sort, icon, is_public, create_time, is_deleted)
SELECT 1093000000000000013, p.id, '留存分析', '/track/retention', '/track/retention', 'C', 'sys:track-retention:list', 9, 'ri:user-heart-line', 0, SYSDATE, 0
FROM sys_menu p
WHERE p.path = '/track' AND p.is_deleted = 0
  AND NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.path = '/track/retention' AND x.is_deleted = 0);

-- ========== track_visual ==========
-- G104 圈选式可视化埋点：业务库权限锚点（规则表 track_visual_rule 在埋点库，见 T8）
-- 「圈选规则」以 tab 形态挂在「接入管理」页内，不产生新 C 级菜单；此处仅落两个 F 级按钮权限码，
-- parent 锚定接入管理页（path=/track/app），幂等按 permission 查重（同既有 F 种子风格）

INSERT INTO sys_menu (id, parent_id, menu_name, menu_type, permission, sort, create_time, is_deleted)
SELECT 1093000000000000014, p.id, '圈选规则查看', 'F', 'sys:track-visual:list', 10, SYSDATE, 0
FROM sys_menu p
WHERE p.path = '/track/app' AND p.is_deleted = 0
  AND NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.permission = 'sys:track-visual:list' AND x.is_deleted = 0);

INSERT INTO sys_menu (id, parent_id, menu_name, menu_type, permission, sort, create_time, is_deleted)
SELECT 1093000000000000015, p.id, '圈选规则管理', 'F', 'sys:track-visual:edit', 11, SYSDATE, 0
FROM sys_menu p
WHERE p.path = '/track/app' AND p.is_deleted = 0
  AND NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.permission = 'sys:track-visual:edit' AND x.is_deleted = 0);

-- ========== gis ==========
-- GIS 可选模块（默认开启）：底图供应商表 + 场景表 + 顶级菜单 + 参数开关
-- 无密钥也可登录；工作台空态引导去配置底图。关闭 gis.module.enabled 后菜单隐藏、接口拒绝。

CREATE TABLE gis_map_provider (
	id          BIGINT       PRIMARY KEY,
	tenant_id   VARCHAR(12),
	provider    VARCHAR(32)  NOT NULL,
	enabled     INT          DEFAULT 1 NOT NULL,
	api_key     VARCHAR(512),
	secret      VARCHAR(512),
	extra_json  CLOB,
	remark      VARCHAR(255),
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT          DEFAULT 0 NOT NULL
);

CREATE UNIQUE INDEX uk_gis_map_provider ON gis_map_provider (tenant_id, provider);

CREATE TABLE gis_scene (
	id          BIGINT       PRIMARY KEY,
	tenant_id   VARCHAR(12),
	name        VARCHAR(128) NOT NULL,
	scene_json  CLOB,
	status      INT          DEFAULT 1 NOT NULL,
	remark      VARCHAR(255),
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT          DEFAULT 0 NOT NULL
);

CREATE INDEX idx_gis_scene_tenant ON gis_scene (tenant_id);

COMMENT ON TABLE gis_map_provider IS 'GIS 底图供应商密钥（租户隔离，密钥密文）';

COMMENT ON COLUMN gis_map_provider.provider IS 'tianditu/amap/baidu/google';

COMMENT ON TABLE gis_scene IS 'GIS 场景（相机、底图、图层 CLOB）';

INSERT INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, sort, icon, is_public, create_time, is_deleted)
SELECT 1094000000000000001, 0, '地理信息', '/gis', '/index/index', 'M', 6, 'ri:earth-line', 0, SYSDATE, 0
WHERE NOT EXISTS (SELECT 1 FROM sys_menu WHERE path = '/gis' AND is_deleted = 0);

INSERT INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, permission, sort, icon, is_public, create_time, is_deleted)
SELECT v.id, p.id, v.name, v.path, v.component, 'C', v.perm, v.sort, v.icon, 0, SYSDATE, 0
FROM (
	SELECT 1094000000000000002 AS id, '地图工作台' AS name, '/gis/workspace' AS path, '/gis/workspace' AS component, 'gis:workspace:list' AS perm, 1 AS sort, 'ri:map-2-line' AS icon FROM DUAL
	UNION ALL
	SELECT 1094000000000000003, '底图配置', '/gis/provider', '/gis/provider', 'gis:provider:list', 2, 'ri:key-2-line' FROM DUAL
) v
JOIN sys_menu p ON p.path = '/gis' AND p.is_deleted = 0
WHERE NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.path = v.path AND x.is_deleted = 0);

INSERT INTO sys_menu (id, parent_id, menu_name, menu_type, permission, sort, create_time, is_deleted)
SELECT v.id, v.parent, v.name, 'F', v.perm, v.sort, SYSDATE, 0
FROM (
	SELECT 1094000000000000004 AS id, 1094000000000000003 AS parent, '保存底图' AS name, 'gis:provider:save' AS perm, 1 AS sort FROM DUAL
	UNION ALL
	SELECT 1094000000000000005, 1094000000000000003, '删除底图', 'gis:provider:remove', 2 FROM DUAL
	UNION ALL
	SELECT 1094000000000000006, 1094000000000000002, '保存场景', 'gis:scene:save', 1 FROM DUAL
	UNION ALL
	SELECT 1094000000000000007, 1094000000000000002, '删除场景', 'gis:scene:remove', 2 FROM DUAL
) v
WHERE NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.permission = v.perm AND x.is_deleted = 0);

INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_param(id)) */ INTO sys_param (id, param_name, param_key, param_value, remark, create_time, is_deleted) VALUES
(900030, '地理信息模块开关', 'gis.module.enabled', 'true', 'false 时隐藏 GIS 菜单并拒绝 /system/gis 接口；无需任何底图 Key 即可关', SYSDATE, 0);

-- ========== gis_layer ==========
-- GIS 图层库 + 独立模块菜单（与埋点同级：工作台 / 图层 / 场景 / 底图）
CREATE TABLE gis_layer (
	id             BIGINT        PRIMARY KEY,
	tenant_id      VARCHAR(12),
	name           VARCHAR(128)  NOT NULL,
	kind           VARCHAR(32)   DEFAULT 'vector' NOT NULL,
	crs            VARCHAR(32)   DEFAULT 'EPSG:4326' NOT NULL,
	data_json      CLOB          NOT NULL,
	style_json     CLOB,
	feature_count  INT           DEFAULT 0 NOT NULL,
	bbox           VARCHAR(128),
	status         INT           DEFAULT 1 NOT NULL,
	remark         VARCHAR(255),
	create_time    TIMESTAMP,
	update_time    TIMESTAMP,
	is_deleted     INT           DEFAULT 0 NOT NULL
);

CREATE INDEX idx_gis_layer_tenant ON gis_layer (tenant_id);

COMMENT ON TABLE gis_layer IS '通用 GIS 图层（WGS84 GeoJSON，跨模块叠加）';

COMMENT ON COLUMN gis_layer.kind IS 'vector/heatmap';

COMMENT ON COLUMN gis_layer.crs IS '规范化后固定 EPSG:4326';

UPDATE sys_menu SET sort = 3, menu_name = '地理信息', icon = 'ri:earth-line', parent_id = 0, menu_type = 'M'
	WHERE path = '/gis' AND is_deleted = 0;

UPDATE sys_menu SET sort = 4 WHERE path = '/system' AND is_deleted = 0;

UPDATE sys_menu SET sort = 5 WHERE path = '/saas' AND is_deleted = 0;

UPDATE sys_menu SET sort = 6 WHERE path = '/open-platform' AND is_deleted = 0;

UPDATE sys_menu SET sort = 1, menu_name = '地图工作台'
	WHERE path = '/gis/workspace' AND is_deleted = 0;

UPDATE sys_menu SET sort = 4, menu_name = '底图配置'
	WHERE path = '/gis/provider' AND is_deleted = 0;

INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_menu(id)) */ INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, permission, sort, icon, is_public, create_time, is_deleted)
SELECT v.id, p.id, v.name, v.path, v.component, 'C', v.perm, v.sort, v.icon, 0, SYSDATE, 0
FROM (
	SELECT 1094000000000000008 AS id, '图层' AS name, '/gis/layer' AS path, '/gis/layer' AS component, 'gis:layer:list' AS perm, 2 AS sort, 'ri:stack-line' AS icon FROM DUAL
	UNION ALL
	SELECT 1094000000000000009, '场景', '/gis/scene', '/gis/scene', 'gis:scene:list', 3, 'ri:landscape-line' FROM DUAL
) v
JOIN sys_menu p ON p.path = '/gis' AND p.is_deleted = 0
WHERE NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.path = v.path AND x.is_deleted = 0);

INSERT INTO sys_menu (id, parent_id, menu_name, menu_type, permission, sort, create_time, is_deleted)
SELECT v.id, v.parent, v.name, 'F', v.perm, v.sort, SYSDATE, 0
FROM (
	SELECT 1094000000000000010 AS id, 1094000000000000008 AS parent, '保存图层' AS name, 'gis:layer:save' AS perm, 1 AS sort FROM DUAL
	UNION ALL
	SELECT 1094000000000000011, 1094000000000000008, '删除图层', 'gis:layer:remove', 2 FROM DUAL
) v
WHERE NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.permission = v.perm AND x.is_deleted = 0);

-- ========== gis_analyze ==========
-- GIS 空间分析菜单 + 底图排序后移；图层 kind 注释扩至 xyz/wms
COMMENT ON COLUMN gis_layer.kind IS 'vector/heatmap/xyz/wms';

UPDATE sys_menu SET sort = 5, menu_name = '底图配置'
	WHERE path = '/gis/provider' AND is_deleted = 0;

INSERT INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, permission, sort, icon, is_public, create_time, is_deleted)
SELECT v.id, p.id, v.name, v.path, v.component, 'C', v.perm, v.sort, v.icon, 0, SYSDATE, 0
FROM (
	SELECT 1094000000000000012 AS id, '空间分析' AS name, '/gis/analyze' AS path, '/gis/analyze' AS component, 'gis:analyze:run' AS perm, 4 AS sort, 'ri:shape-line' AS icon FROM DUAL
) v
JOIN sys_menu p ON p.path = '/gis' AND p.is_deleted = 0
WHERE NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.path = v.path AND x.is_deleted = 0);

INSERT INTO sys_menu (id, parent_id, menu_name, menu_type, permission, sort, create_time, is_deleted)
SELECT v.id, v.parent, v.name, 'F', v.perm, v.sort, SYSDATE, 0
FROM (
	SELECT 1094000000000000013 AS id, 1094000000000000012 AS parent, '执行空间运算' AS name, 'gis:analyze:run' AS perm, 1 AS sort FROM DUAL
) v
WHERE NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.permission = v.perm AND x.id = v.id AND x.is_deleted = 0);

-- ========== gis_lab ==========
-- GIS 示例中心（独立页，不挤工作台）；工作台仍为业务编辑入口
UPDATE sys_menu SET sort = 3 WHERE path = '/gis/layer' AND is_deleted = 0;

UPDATE sys_menu SET sort = 4 WHERE path = '/gis/scene' AND is_deleted = 0;

UPDATE sys_menu SET sort = 5 WHERE path = '/gis/analyze' AND is_deleted = 0;

UPDATE sys_menu SET sort = 6, menu_name = '底图配置' WHERE path = '/gis/provider' AND is_deleted = 0;

INSERT INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, permission, sort, icon, is_public, create_time, is_deleted)
SELECT v.id, p.id, v.name, v.path, v.component, 'C', v.perm, v.sort, v.icon, 0, SYSDATE, 0
FROM (
	SELECT 1094000000000000014 AS id, '示例中心' AS name, '/gis/lab' AS path, '/gis/lab' AS component, 'gis:demo:list' AS perm, 2 AS sort, 'ri:play-circle-line' AS icon FROM DUAL
) v
JOIN sys_menu p ON p.path = '/gis' AND p.is_deleted = 0
WHERE NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.path = v.path AND x.is_deleted = 0);

-- ========== gis_ia ==========
-- GIS 信息架构收口：侧栏只留「地图 / 示例 / 图层 / 底图」。
-- 场景 = 工作台里的文件切换；空间分析 = 工作台「更多」入口。路由保留，仅隐藏菜单。

UPDATE sys_menu SET menu_name = '地图', sort = 1
	WHERE path = '/gis/workspace' AND is_deleted = 0;

UPDATE sys_menu SET menu_name = '示例', sort = 2
	WHERE path = '/gis/lab' AND is_deleted = 0;

UPDATE sys_menu SET menu_name = '图层', sort = 3
	WHERE path = '/gis/layer' AND is_deleted = 0;

UPDATE sys_menu SET menu_name = '底图', sort = 4
	WHERE path = '/gis/provider' AND is_deleted = 0;

UPDATE sys_menu SET is_hide = 1, sort = 8
	WHERE path IN ('/gis/scene', '/gis/analyze') AND is_deleted = 0;

-- ========== gis_no_keepalive ==========
-- GIS 页面全部关闭 keep-alive：地图实例不宜缓存，避免切页后空白 / 路由监听互抢。
UPDATE sys_menu SET is_keep_alive = 0
	WHERE path LIKE '/gis/%' AND is_deleted = 0;

-- ========== app_client ==========
-- App 登录客户端：图形验证码仍开，避免 /auth/login + clientId=app 绕过 PC 图形码。
-- 移动端登录走 /app/auth/login + 滑块一次性 ticket。
INSERT INTO sys_client (id, client_id, client_name, captcha_enabled, max_online, token_timeout, status, create_time, is_deleted)
VALUES (7500000000000001, 'app', '移动工作台', 1, 0, 2592000, 1, SYSDATE, 0);

-- ========== user_profile_leader ==========
-- 用户档案对齐：真实姓名/性别/生日/工号/直属主管/是否主管（头像列已在 V61）
ALTER TABLE sys_user ADD real_name VARCHAR(64);

ALTER TABLE sys_user ADD sex SMALLINT;

ALTER TABLE sys_user ADD birthday DATE;

ALTER TABLE sys_user ADD code VARCHAR(64);

ALTER TABLE sys_user ADD leader_id BIGINT;

ALTER TABLE sys_user ADD is_leader SMALLINT DEFAULT 0 NOT NULL;

COMMENT ON COLUMN sys_user.real_name IS '真实姓名';

COMMENT ON COLUMN sys_user.sex IS '性别：0 未知 / 1 男 / 2 女';

COMMENT ON COLUMN sys_user.birthday IS '生日';

COMMENT ON COLUMN sys_user.code IS '工号/用户编号';

COMMENT ON COLUMN sys_user.leader_id IS '直属主管用户 id';

COMMENT ON COLUMN sys_user.is_leader IS '是否主管：1 是 / 0 否（可供流程 deptLeader 等选用）';

-- 性别字典（id 与 notice_category 冲突时跳过；正式补种见 V77）
INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_dict(id)) */ INTO sys_dict (id, parent_id, code, dict_key, dict_value, sort, is_sealed, create_time, is_deleted) VALUES
(1050000000000000101, 0,                   'user_sex', 'user_sex', '用户性别', 0, 1, SYSDATE, 0),
(1050000000000000102, 1050000000000000101, 'user_sex', '0',        '未知',     1, 0, SYSDATE, 0),
(1050000000000000103, 1050000000000000101, 'user_sex', '1',        '男',       2, 0, SYSDATE, 0),
(1050000000000000104, 1050000000000000101, 'user_sex', '2',        '女',       3, 0, SYSDATE, 0);

-- ========== user_sex_dict ==========
-- 用户性别字典（V76 误用 id 与 notice_category 冲突，ON CONFLICT 跳过；此处用空闲 id 补种）
INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_dict(id)) */ INTO sys_dict (id, parent_id, code, dict_key, dict_value, sort, is_sealed, create_time, is_deleted) VALUES
(1050000000000000151, 0,                   'user_sex', 'user_sex', '用户性别', 0, 1, SYSDATE, 0),
(1050000000000000152, 1050000000000000151, 'user_sex', '0',        '未知',     1, 0, SYSDATE, 0),
(1050000000000000153, 1050000000000000151, 'user_sex', '1',        '男',       2, 0, SYSDATE, 0),
(1050000000000000154, 1050000000000000151, 'user_sex', '2',        '女',       3, 0, SYSDATE, 0);

-- ========== gis_3dtiles ==========
-- 三维切片图层：kind 增加 3dtiles（倾斜摄影 / 实景模型），data_json 存 tileset 入口与渲染参数。
COMMENT ON COLUMN gis_layer.kind IS 'vector/heatmap/xyz/wms/3dtiles';

-- ========== gis_feature_postgis ==========
-- 要素行表：把整层 GeoJSON（gis_layer.data_json）拆成一要素一行，落真实 geometry 列 + GiST 索引，
-- 让「视野范围内 / 半径内 / 与某面相交 / 最近邻」四类高频查询能下沉数据库，不再全量捞回 Java 遍历。
--
-- 两点刻意设计：
-- 1) 全部包在 DO 块里。没装 PostGIS 的库（含达梦，转换器会把 DO 块整段跳过）不建表也不报错，
--    应用层按 gis_feature 是否存在决定走下沉查询还是回落 data_json 的 Java 路径。
-- 2) gis_layer.data_json 保持不动。要素行是「加速副本」而非唯一真相，回填失败不影响既有读写。

-- skipped PostgreSQL DO block (达梦用 Java/应用层回填)

-- skipped PostgreSQL DO block (达梦用 Java/应用层回填);

-- ========== ai_module ==========
-- Mugsun AI 可选模块（达梦简化版）
-- 跳过 vector 扩展；类型尽量兼容；菜单写法对齐 PG


-- ========== AI 模块业务表 ==========

CREATE TABLE ai_model (
	id              BIGINT PRIMARY KEY,
	tenant_id       VARCHAR(12),
	model_name      VARCHAR(64) NOT NULL,
	model_type      VARCHAR(16) NOT NULL,
	provider        VARCHAR(32),
	icon            VARCHAR(255),
	base_url        VARCHAR(255),
	model_code      VARCHAR(64),
	api_key         VARCHAR(512),
	secret_key      VARCHAR(512),
	dimensions      INT,
	price_input     NUMERIC(10,6),
	price_output    NUMERIC(10,6),
	params_json     TEXT,
	vision_flag     INT NOT NULL DEFAULT 0,
	activate_flag   INT NOT NULL DEFAULT 0,
	default_flag    INT NOT NULL DEFAULT 0,
	builtin_flag    INT NOT NULL DEFAULT 0,
	remark          VARCHAR(255),
	create_time     TIMESTAMP,
	update_time     TIMESTAMP,
	is_deleted      INT NOT NULL DEFAULT 0
);
CREATE INDEX idx_ai_model_tenant ON ai_model (tenant_id);

CREATE TABLE ai_prompt (
	id              BIGINT PRIMARY KEY,
	tenant_id       VARCHAR(12),
	name            VARCHAR(64) NOT NULL,
	category        VARCHAR(32),
	scene           VARCHAR(64),
	content         TEXT,
	variables_json  TEXT,
	version         INT NOT NULL DEFAULT 1,
	status          INT NOT NULL DEFAULT 1,
	remark          VARCHAR(255),
	create_time     TIMESTAMP,
	update_time     TIMESTAMP,
	is_deleted      INT NOT NULL DEFAULT 0
);
CREATE INDEX idx_ai_prompt_tenant ON ai_prompt (tenant_id);

CREATE TABLE ai_mcp_tool (
	id              BIGINT PRIMARY KEY,
	tenant_id       VARCHAR(12),
	name            VARCHAR(64) NOT NULL,
	description     VARCHAR(255),
	category        VARCHAR(32),
	transport       VARCHAR(16),
	sse_url         VARCHAR(512),
	headers_json    TEXT,
	command         TEXT,
	env_json        TEXT,
	tools_json      TEXT,
	api_key         VARCHAR(512),
	role_whitelist  VARCHAR(512),
	lock_flag       INT NOT NULL DEFAULT 0,
	default_flag    INT NOT NULL DEFAULT 0,
	status          INT NOT NULL DEFAULT 1,
	create_time     TIMESTAMP,
	update_time     TIMESTAMP,
	is_deleted      INT NOT NULL DEFAULT 0
);

CREATE TABLE ai_vector_store (
	id              BIGINT PRIMARY KEY,
	tenant_id       VARCHAR(12),
	name            VARCHAR(64) NOT NULL,
	store_type      VARCHAR(16) NOT NULL,
	host            VARCHAR(128),
	port            INT,
	database_name   VARCHAR(64),
	table_name      VARCHAR(64),
	collection      VARCHAR(64),
	db_index        INT,
	username        VARCHAR(64),
	password        VARCHAR(512),
	dimensions      INT,
	metric          VARCHAR(16),
	index_type      VARCHAR(16),
	builtin_flag    INT NOT NULL DEFAULT 0,
	remark          VARCHAR(255),
	create_time     TIMESTAMP,
	update_time     TIMESTAMP,
	is_deleted      INT NOT NULL DEFAULT 0
);

CREATE TABLE ai_datasource (
	id                      BIGINT PRIMARY KEY,
	tenant_id               VARCHAR(12),
	name                    VARCHAR(64) NOT NULL,
	db_type                 VARCHAR(16) NOT NULL,
	driver_class            VARCHAR(128),
	jdbc_url                VARCHAR(512),
	username                VARCHAR(64),
	password                VARCHAR(512),
	read_only_flag          INT NOT NULL DEFAULT 1,
	table_whitelist         TEXT,
	pool_initial_size       INT DEFAULT 5,
	pool_max_active         INT DEFAULT 20,
	pool_max_wait           INT DEFAULT 60000,
	pool_validation_query   VARCHAR(64) DEFAULT 'SELECT 1',
	remark                  VARCHAR(255),
	create_time             TIMESTAMP,
	update_time             TIMESTAMP,
	is_deleted              INT NOT NULL DEFAULT 0
);

CREATE TABLE ai_channel_bind (
	id              BIGINT PRIMARY KEY,
	tenant_id       VARCHAR(12),
	channel_code    VARCHAR(32) NOT NULL,
	template_code   VARCHAR(64),
	alias           VARCHAR(64),
	params_sample   TEXT,
	status          INT NOT NULL DEFAULT 1,
	create_time     TIMESTAMP,
	update_time     TIMESTAMP,
	is_deleted      INT NOT NULL DEFAULT 0
);

CREATE TABLE ai_app (
	id                  BIGINT PRIMARY KEY,
	tenant_id           VARCHAR(12),
	icon                VARCHAR(255),
	name                VARCHAR(64) NOT NULL,
	description         VARCHAR(200),
	app_type            VARCHAR(16) NOT NULL,
	dsl                 TEXT,
	model_id            BIGINT,
	params_json         TEXT,
	system_prompt       TEXT,
	opening_remark      TEXT,
	preset_questions    TEXT,
	share_token         VARCHAR(64),
	share_status        INT DEFAULT 0,
	status              INT NOT NULL DEFAULT 1,
	version             INT NOT NULL DEFAULT 1,
	create_time         TIMESTAMP,
	update_time         TIMESTAMP,
	is_deleted          INT NOT NULL DEFAULT 0
);

CREATE TABLE ai_app_run (
	id              BIGINT PRIMARY KEY,
	app_id          BIGINT NOT NULL,
	tenant_id       VARCHAR(12),
	user_id         BIGINT,
	trace_id        VARCHAR(64),
	input_json      TEXT,
	output_json     TEXT,
	status          VARCHAR(16),
	error_code      VARCHAR(32),
	error_msg       VARCHAR(512),
	duration_ms     BIGINT,
	total_tokens    INT,
	create_time     TIMESTAMP,
	update_time     TIMESTAMP,
	is_deleted      INT NOT NULL DEFAULT 0
);
CREATE INDEX idx_ai_app_run_app ON ai_app_run (app_id);

CREATE TABLE ai_app_node_run (
	id                  BIGINT PRIMARY KEY,
	run_id              BIGINT NOT NULL,
	node_id             VARCHAR(64),
	node_type           VARCHAR(24),
	node_name           VARCHAR(64),
	input_json          TEXT,
	output_json         TEXT,
	status              VARCHAR(16),
	error_msg           VARCHAR(512),
	duration_ms         BIGINT,
	prompt_tokens       INT,
	completion_tokens   INT,
	retry_count         INT DEFAULT 0,
	create_time         TIMESTAMP,
	update_time         TIMESTAMP,
	is_deleted          INT NOT NULL DEFAULT 0
);
CREATE INDEX idx_ai_app_node_run_run ON ai_app_node_run (run_id);

CREATE TABLE ai_session (
	id              BIGINT PRIMARY KEY,
	tenant_id       VARCHAR(12),
	user_id         BIGINT,
	title           VARCHAR(128),
	source          VARCHAR(16),
	biz_id          BIGINT,
	model_id        BIGINT,
	message_count   INT DEFAULT 0,
	total_tokens    INT DEFAULT 0,
	last_time       TIMESTAMP,
	create_time     TIMESTAMP,
	update_time     TIMESTAMP,
	is_deleted      INT NOT NULL DEFAULT 0
);
CREATE INDEX idx_ai_session_user ON ai_session (tenant_id, user_id);

CREATE TABLE ai_message (
	id                  BIGINT PRIMARY KEY,
	session_id          BIGINT NOT NULL,
	tenant_id           VARCHAR(12),
	user_id             BIGINT,
	role                VARCHAR(16) NOT NULL,
	content             TEXT,
	think_content       TEXT,
	attachments_json    TEXT,
	model_id            BIGINT,
	prompt_tokens       INT,
	completion_tokens   INT,
	total_tokens        INT,
	amount              NUMERIC(12,6),
	ip                  VARCHAR(64),
	request_id          VARCHAR(64),
	rag_refs_json       TEXT,
	status              VARCHAR(16),
	create_time         TIMESTAMP,
	update_time         TIMESTAMP,
	is_deleted          INT NOT NULL DEFAULT 0
);
CREATE INDEX idx_ai_message_session ON ai_message (session_id);

CREATE TABLE ai_knowledge (
	id                  BIGINT PRIMARY KEY,
	tenant_id           VARCHAR(12),
	icon                VARCHAR(255),
	name                VARCHAR(64) NOT NULL,
	description         VARCHAR(200),
	vector_store_id     BIGINT,
	embedding_model_id  BIGINT,
	dimensions          INT,
	retrieval_mode      VARCHAR(16) DEFAULT 'hybrid',
	top_k               INT DEFAULT 6,
	min_score           NUMERIC(3,2) DEFAULT 0.70,
	rerank_flag         INT DEFAULT 0,
	rerank_model_id     BIGINT,
	status              INT NOT NULL DEFAULT 1,
	create_time         TIMESTAMP,
	update_time         TIMESTAMP,
	is_deleted          INT NOT NULL DEFAULT 0
);

CREATE TABLE ai_knowledge_asset (
	id                  BIGINT PRIMARY KEY,
	knowledge_id        BIGINT NOT NULL,
	tenant_id           VARCHAR(12),
	file_name           VARCHAR(255),
	file_url            VARCHAR(512),
	file_size           BIGINT,
	file_type           VARCHAR(16),
	segment_type        VARCHAR(24),
	segment_length      INT,
	segment_overlap     INT,
	segment_symbol      VARCHAR(16),
	keep_format_flag    INT DEFAULT 0,
	extract_meta_flag   INT DEFAULT 0,
	clean_rule          VARCHAR(32) DEFAULT 'strip_control',
	segment_count       INT DEFAULT 0,
	vector_status       VARCHAR(16) DEFAULT 'pending',
	progress            INT DEFAULT 0,
	fail_reason         VARCHAR(512),
	vector_strategy     VARCHAR(16),
	vector_priority     VARCHAR(8),
	batch_size          INT DEFAULT 32,
	concurrency         INT DEFAULT 4,
	create_time         TIMESTAMP,
	update_time         TIMESTAMP,
	is_deleted          INT NOT NULL DEFAULT 0
);
CREATE INDEX idx_ai_kb_asset_kb ON ai_knowledge_asset (knowledge_id);

CREATE TABLE ai_knowledge_segment (
	id              BIGINT PRIMARY KEY,
	knowledge_id    BIGINT NOT NULL,
	asset_id        BIGINT,
	tenant_id       VARCHAR(12),
	seq             INT,
	content         TEXT,
	aux_content     TEXT,
	meta_json       TEXT,
	token_count     INT,
	embedding_id    VARCHAR(64),
	vector_status   VARCHAR(16),
	enabled         INT NOT NULL DEFAULT 1,
	create_time     TIMESTAMP,
	update_time     TIMESTAMP,
	is_deleted      INT NOT NULL DEFAULT 0
);
CREATE INDEX idx_ai_kb_seg_kb ON ai_knowledge_segment (knowledge_id);

CREATE TABLE ai_dataset (
	id              BIGINT PRIMARY KEY,
	tenant_id       VARCHAR(12),
	icon            VARCHAR(255),
	name            VARCHAR(64) NOT NULL,
	description     VARCHAR(200),
	dataset_type    VARCHAR(16),
	model_id        BIGINT,
	enabled         INT NOT NULL DEFAULT 1,
	max_rows        INT DEFAULT 1000,
	timeout_ms      INT DEFAULT 30000,
	create_time     TIMESTAMP,
	update_time     TIMESTAMP,
	is_deleted      INT NOT NULL DEFAULT 0
);

CREATE TABLE ai_dataset_table (
	id              BIGINT PRIMARY KEY,
	tenant_id       VARCHAR(12),
	dataset_id      BIGINT NOT NULL,
	datasource_id   BIGINT,
	table_name      VARCHAR(64) NOT NULL,
	table_alias     VARCHAR(64),
	table_comment   VARCHAR(255),
	fields_json     TEXT,
	relations_json  TEXT,
	create_time     TIMESTAMP,
	update_time     TIMESTAMP,
	is_deleted      INT NOT NULL DEFAULT 0
);
CREATE INDEX idx_ai_dataset_table_ds ON ai_dataset_table (dataset_id);

CREATE TABLE ai_terminology (
	id              BIGINT PRIMARY KEY,
	tenant_id       VARCHAR(12),
	name            VARCHAR(64) NOT NULL,
	term_type       VARCHAR(16),
	content         TEXT,
	synonyms        VARCHAR(512),
	remark          VARCHAR(255),
	create_time     TIMESTAMP,
	update_time     TIMESTAMP,
	is_deleted      INT NOT NULL DEFAULT 0
);

CREATE TABLE ai_dataset_term (
	id              BIGINT PRIMARY KEY,
	dataset_id      BIGINT NOT NULL,
	terminology_id  BIGINT NOT NULL,
	create_time     TIMESTAMP,
	update_time     TIMESTAMP,
	is_deleted      INT NOT NULL DEFAULT 0
);

CREATE TABLE ai_dashboard (
	id              BIGINT PRIMARY KEY,
	dataset_id      BIGINT,
	tenant_id       VARCHAR(12),
	name            VARCHAR(64) NOT NULL,
	dashboard_type  VARCHAR(16),
	description     VARCHAR(200),
	dsl             TEXT,
	layout_mode     VARCHAR(8) DEFAULT 'auto',
	enabled         INT NOT NULL DEFAULT 1,
	create_time     TIMESTAMP,
	update_time     TIMESTAMP,
	is_deleted      INT NOT NULL DEFAULT 0
);

CREATE TABLE ai_secret (
	id              BIGINT PRIMARY KEY,
	tenant_id       VARCHAR(12),
	secret_key      VARCHAR(255) NOT NULL,
	secret_prefix   VARCHAR(12),
	scope           VARCHAR(16),
	scope_id        BIGINT,
	description     VARCHAR(128) NOT NULL,
	expire_time     TIMESTAMP,
	rate_limit      INT,
	allow_ips       VARCHAR(512),
	last_used_time  TIMESTAMP,
	used_count      BIGINT DEFAULT 0,
	status          INT NOT NULL DEFAULT 1,
	create_time     TIMESTAMP,
	update_time     TIMESTAMP,
	is_deleted      INT NOT NULL DEFAULT 0
);
CREATE INDEX idx_ai_secret_prefix ON ai_secret (secret_prefix);

CREATE TABLE ai_bill (
	id                  BIGINT PRIMARY KEY,
	tenant_id           VARCHAR(12),
	message_id          BIGINT,
	session_id          BIGINT,
	user_id             BIGINT,
	model_id            BIGINT,
	model_name          VARCHAR(64),
	prompt_tokens       INT,
	completion_tokens   INT,
	total_tokens        INT,
	amount              NUMERIC(12,6),
	ip                  VARCHAR(64),
	biz_type            VARCHAR(16),
	call_time           TIMESTAMP,
	create_time         TIMESTAMP,
	update_time         TIMESTAMP,
	is_deleted          INT NOT NULL DEFAULT 0
);
CREATE INDEX idx_ai_bill_tenant_time ON ai_bill (tenant_id, call_time);

CREATE TABLE ai_quota (
	id              BIGINT PRIMARY KEY,
	tenant_id       VARCHAR(12),
	period          VARCHAR(8) NOT NULL,
	token_limit     BIGINT,
	amount_limit    NUMERIC(12,2),
	warn_ratio      INT DEFAULT 80,
	over_action     VARCHAR(16) DEFAULT 'reject',
	used_tokens     BIGINT DEFAULT 0,
	used_amount     NUMERIC(12,2) DEFAULT 0,
	reset_time      TIMESTAMP,
	status          INT NOT NULL DEFAULT 1,
	create_time     TIMESTAMP,
	update_time     TIMESTAMP,
	is_deleted      INT NOT NULL DEFAULT 0
);


INSERT INTO ai_vector_store (id, tenant_id, name, store_type, host, port, database_name, table_name,
	dimensions, metric, index_type, builtin_flag, remark, create_time, update_time, is_deleted)
SELECT 1095000000000000901, '000000', '内置向量库', 'pgvector', 'localhost', 5432, 'mugsun', 'vector_store',
	1536, 'COSINE', 'HNSW', 1, '系统内置', SYSDATE, SYSDATE, 0
FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM ai_vector_store WHERE builtin_flag = 1 AND is_deleted = 0);


-- ========== AI 菜单种子（号段 1095…）==========

-- 一级目录
INSERT INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, sort, icon, is_hide, create_time, is_deleted)
SELECT 1095000000000000001, 0, 'AI', '/ai', '/index/index', 'M', 7, 'ri:robot-2-line', 0, SYSDATE, 0
WHERE NOT EXISTS (SELECT 1 FROM sys_menu WHERE path = '/ai' AND is_deleted = 0);

-- 二级目录
INSERT INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, sort, icon, is_hide, create_time, is_deleted)
SELECT v.id, 1095000000000000001, v.n, v.p, '/index/index', 'M', v.s, v.i, 0, SYSDATE, 0
FROM (
	SELECT 1095000000000000002 AS id, 'AI 应用' AS n, '/ai/app-group' AS p, 1 AS s, 'ri:apps-2-line' AS i FROM DUAL
	UNION ALL
	SELECT 1095000000000000003, 'AI 工具', '/ai/tool-group', 2, 'ri:tools-line' FROM DUAL
	UNION ALL
	SELECT 1095000000000000004, 'AI 运维', '/ai/ops-group', 3, 'ri:settings-3-line' FROM DUAL
	UNION ALL
	SELECT 1095000000000000005, '智能体集合', '/ai/gen-group', 4, 'ri:magic-line' FROM DUAL
) v
WHERE NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.path = v.p AND x.is_deleted = 0);

-- 应用章页面 C
INSERT INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, permission, sort, icon, is_hide, create_time, is_deleted)
SELECT v.id, 1095000000000000002, v.n, v.p, v.c, 'C', v.perm, v.s, v.i, v.h, SYSDATE, 0
FROM (
	SELECT 1095000000000000010 AS id, '机器人助手' AS n, '/ai/assistant' AS p, '/ai/assistant' AS c, 'ai:assistant:list' AS perm, 1 AS s, 'ri:chat-ai-line' AS i, 0 AS h FROM DUAL
	UNION ALL
	SELECT 1095000000000000011, '机器人应用', '/ai/app', '/ai/app', 'ai:app:list', 2, 'ri:robot-line', 0 FROM DUAL
	UNION ALL
	SELECT 1095000000000000012, '应用编排设计器', '/ai/app/design/:id', '/ai/app/design', 'ai:app:design', 3, 'ri:flow-chart', 1 FROM DUAL
	UNION ALL
	SELECT 1095000000000000013, '知识库中心', '/ai/knowledge', '/ai/knowledge', 'ai:kb:list', 4, 'ri:book-2-line', 0 FROM DUAL
	UNION ALL
	SELECT 1095000000000000014, '知识库详情', '/ai/knowledge/detail/:id', '/ai/knowledge/detail', 'ai:kb:detail', 5, 'ri:file-list-3-line', 1 FROM DUAL
	UNION ALL
	SELECT 1095000000000000015, '智能体问数', '/ai/dataset', '/ai/dataset', 'ai:dataset:list', 6, 'ri:database-2-line', 0 FROM DUAL
	UNION ALL
	SELECT 1095000000000000016, '问数配置', '/ai/dataset/config/:id', '/ai/dataset/config', 'ai:dataset:config', 7, 'ri:settings-line', 1 FROM DUAL
	UNION ALL
	SELECT 1095000000000000017, '问数对话', '/ai/dataset/run/:id', '/ai/dataset/run', 'ai:dataset:run', 8, 'ri:chat-1-line', 1 FROM DUAL
	UNION ALL
	SELECT 1095000000000000018, '仪表盘设计器', '/ai/dashboard/design/:id', '/ai/dashboard/design', 'ai:dashboard:design', 9, 'ri:dashboard-line', 1 FROM DUAL
) v
WHERE NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.path = v.p AND x.is_deleted = 0);

-- 工具章页面 C
INSERT INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, permission, sort, icon, is_hide, create_time, is_deleted)
SELECT v.id, 1095000000000000003, v.n, v.p, v.c, 'C', v.perm, v.s, v.i, 0, SYSDATE, 0
FROM (
	SELECT 1095000000000000020 AS id, '大模型配置' AS n, '/ai/model' AS p, '/ai/model' AS c, 'ai:model:list' AS perm, 1 AS s, 'ri:cpu-line' AS i FROM DUAL
	UNION ALL
	SELECT 1095000000000000021, '提示词配置', '/ai/prompt', '/ai/prompt', 'ai:prompt:list', 2, 'ri:quill-pen-line' FROM DUAL
	UNION ALL
	SELECT 1095000000000000022, 'MCP 工具箱', '/ai/mcp', '/ai/mcp', 'ai:mcp:list', 3, 'ri:plug-line' FROM DUAL
	UNION ALL
	SELECT 1095000000000000023, '向量库配置', '/ai/vector', '/ai/vector', 'ai:vector:list', 4, 'ri:shape-line' FROM DUAL
	UNION ALL
	SELECT 1095000000000000024, '数据库配置', '/ai/datasource', '/ai/datasource', 'ai:datasource:list', 5, 'ri:database-line' FROM DUAL
	UNION ALL
	SELECT 1095000000000000025, '消息渠道绑定', '/ai/channel', '/ai/channel', 'ai:channel:list', 6, 'ri:mail-send-line' FROM DUAL
) v
WHERE NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.path = v.p AND x.is_deleted = 0);

-- 运维章页面 C
INSERT INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, permission, sort, icon, is_hide, create_time, is_deleted)
SELECT v.id, 1095000000000000004, v.n, v.p, v.c, 'C', v.perm, v.s, v.i, 0, SYSDATE, 0
FROM (
	SELECT 1095000000000000030 AS id, '超级密钥' AS n, '/ai/secret' AS p, '/ai/secret' AS c, 'ai:secret:list' AS perm, 1 AS s, 'ri:key-2-line' AS i FROM DUAL
	UNION ALL
	SELECT 1095000000000000031, '对话记录', '/ai/conversation', '/ai/conversation', 'ai:conversation:list', 2, 'ri:chat-history-line' FROM DUAL
	UNION ALL
	SELECT 1095000000000000032, '账单记录', '/ai/billing', '/ai/billing', 'ai:billing:list', 3, 'ri:bill-line' FROM DUAL
	UNION ALL
	SELECT 1095000000000000033, '配额与预警', '/ai/quota', '/ai/quota', 'ai:quota:list', 4, 'ri:alarm-warning-line' FROM DUAL
) v
WHERE NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.path = v.p AND x.is_deleted = 0);

-- 生成器章页面 C
INSERT INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, permission, sort, icon, is_hide, create_time, is_deleted)
SELECT v.id, 1095000000000000005, v.n, v.p, v.c, 'C', v.perm, v.s, v.i, 0, SYSDATE, 0
FROM (
	SELECT 1095000000000000040 AS id, '脑图生成器' AS n, '/ai/gen/mindmap' AS p, '/ai/gen/mindmap' AS c, 'ai:gen-mindmap:use' AS perm, 1 AS s, 'ri:mind-map' AS i FROM DUAL
	UNION ALL
	SELECT 1095000000000000041, '海报生成器', '/ai/gen/poster', '/ai/gen/poster', 'ai:gen-poster:use', 2, 'ri:image-line' FROM DUAL
	UNION ALL
	SELECT 1095000000000000042, '文章生成器', '/ai/gen/article', '/ai/gen/article', 'ai:gen-article:use', 3, 'ri:article-line' FROM DUAL
	UNION ALL
	SELECT 1095000000000000043, '产品描述生成器', '/ai/gen/product', '/ai/gen/product', 'ai:gen-product:use', 4, 'ri:shopping-bag-line' FROM DUAL
	UNION ALL
	SELECT 1095000000000000044, '营销文案生成器', '/ai/gen/marketing', '/ai/gen/marketing', 'ai:gen-marketing:use', 5, 'ri:megaphone-line' FROM DUAL
	UNION ALL
	SELECT 1095000000000000045, 'SVG 插图生成器', '/ai/gen/svg', '/ai/gen/svg', 'ai:gen-svg:use', 6, 'ri:shape-2-line' FROM DUAL
	UNION ALL
	SELECT 1095000000000000046, '自动排版生成器', '/ai/gen/layout', '/ai/gen/layout', 'ai:gen-layout:use', 7, 'ri:layout-line' FROM DUAL
) v
WHERE NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.path = v.p AND x.is_deleted = 0);

-- 按钮 F（应用）
INSERT INTO sys_menu (id, parent_id, menu_name, permission, menu_type, sort, create_time, is_deleted)
SELECT v.id, v.pid, v.n, v.perm, 'F', v.s, SYSDATE, 0
FROM (
	SELECT 1095000000000000100 AS id, 1095000000000000010 AS pid, '对话' AS n, 'ai:assistant:chat' AS perm, 1 AS s FROM DUAL
	UNION ALL
	SELECT 1095000000000000101, 1095000000000000010, '删除会话', 'ai:assistant:remove', 2 FROM DUAL
	UNION ALL
	SELECT 1095000000000000102, 1095000000000000010, '导出会话', 'ai:assistant:export', 3 FROM DUAL
	UNION ALL
	SELECT 1095000000000000110, 1095000000000000011, '保存应用', 'ai:app:save', 1 FROM DUAL
	UNION ALL
	SELECT 1095000000000000111, 1095000000000000011, '删除应用', 'ai:app:remove', 2 FROM DUAL
	UNION ALL
	SELECT 1095000000000000112, 1095000000000000011, '复制应用', 'ai:app:copy', 3 FROM DUAL
	UNION ALL
	SELECT 1095000000000000113, 1095000000000000011, '导入应用', 'ai:app:import', 4 FROM DUAL
	UNION ALL
	SELECT 1095000000000000114, 1095000000000000011, '导出应用', 'ai:app:export', 5 FROM DUAL
	UNION ALL
	SELECT 1095000000000000115, 1095000000000000011, '运行应用', 'ai:app:run', 6 FROM DUAL
	UNION ALL
	SELECT 1095000000000000116, 1095000000000000011, '发布应用', 'ai:app:publish', 7 FROM DUAL
	UNION ALL
	SELECT 1095000000000000120, 1095000000000000013, '保存知识库', 'ai:kb:save', 1 FROM DUAL
	UNION ALL
	SELECT 1095000000000000121, 1095000000000000013, '删除知识库', 'ai:kb:remove', 2 FROM DUAL
	UNION ALL
	SELECT 1095000000000000122, 1095000000000000013, '复制知识库', 'ai:kb:copy', 3 FROM DUAL
	UNION ALL
	SELECT 1095000000000000123, 1095000000000000013, '测试检索', 'ai:kb:test', 4 FROM DUAL
	UNION ALL
	SELECT 1095000000000000130, 1095000000000000014, '上传资料', 'ai:kb-asset:upload', 1 FROM DUAL
	UNION ALL
	SELECT 1095000000000000131, 1095000000000000014, '删除资料', 'ai:kb-asset:remove', 2 FROM DUAL
	UNION ALL
	SELECT 1095000000000000132, 1095000000000000014, '编辑分段', 'ai:kb-seg:edit', 3 FROM DUAL
	UNION ALL
	SELECT 1095000000000000133, 1095000000000000014, '向量化', 'ai:kb-seg:vector', 4 FROM DUAL
	UNION ALL
	SELECT 1095000000000000134, 1095000000000000014, '命中测试', 'ai:kb:hit-test', 5 FROM DUAL
	UNION ALL
	SELECT 1095000000000000140, 1095000000000000015, '保存问数', 'ai:dataset:save', 1 FROM DUAL
	UNION ALL
	SELECT 1095000000000000141, 1095000000000000015, '删除问数', 'ai:dataset:remove', 2 FROM DUAL
	UNION ALL
	SELECT 1095000000000000142, 1095000000000000015, '复制问数', 'ai:dataset:copy', 3 FROM DUAL
	UNION ALL
	SELECT 1095000000000000143, 1095000000000000015, '导出问数', 'ai:dataset:export', 4 FROM DUAL
	UNION ALL
	SELECT 1095000000000000150, 1095000000000000017, '分析', 'ai:dataset:analyze', 1 FROM DUAL
	UNION ALL
	SELECT 1095000000000000151, 1095000000000000017, '预测', 'ai:dataset:predict', 2 FROM DUAL
) v
WHERE NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.permission = v.perm AND x.is_deleted = 0);

-- 按钮 F（工具）
INSERT INTO sys_menu (id, parent_id, menu_name, permission, menu_type, sort, create_time, is_deleted)
SELECT v.id, v.pid, v.n, v.perm, 'F', v.s, SYSDATE, 0
FROM (
	SELECT 1095000000000000200 AS id, 1095000000000000020 AS pid, '保存模型' AS n, 'ai:model:save' AS perm, 1 AS s FROM DUAL
	UNION ALL
	SELECT 1095000000000000201, 1095000000000000020, '删除模型', 'ai:model:remove', 2 FROM DUAL
	UNION ALL
	SELECT 1095000000000000202, 1095000000000000020, '设为默认', 'ai:model:default', 3 FROM DUAL
	UNION ALL
	SELECT 1095000000000000203, 1095000000000000020, '探测激活', 'ai:model:test', 4 FROM DUAL
	UNION ALL
	SELECT 1095000000000000210, 1095000000000000021, '保存提示词', 'ai:prompt:save', 1 FROM DUAL
	UNION ALL
	SELECT 1095000000000000211, 1095000000000000021, '删除提示词', 'ai:prompt:remove', 2 FROM DUAL
	UNION ALL
	SELECT 1095000000000000212, 1095000000000000021, '优化提示词', 'ai:prompt:optimize', 3 FROM DUAL
	UNION ALL
	SELECT 1095000000000000213, 1095000000000000021, '试运行', 'ai:prompt:try', 4 FROM DUAL
	UNION ALL
	SELECT 1095000000000000214, 1095000000000000021, '版本', 'ai:prompt:version', 5 FROM DUAL
	UNION ALL
	SELECT 1095000000000000220, 1095000000000000022, '保存 MCP', 'ai:mcp:save', 1 FROM DUAL
	UNION ALL
	SELECT 1095000000000000221, 1095000000000000022, '删除 MCP', 'ai:mcp:remove', 2 FROM DUAL
	UNION ALL
	SELECT 1095000000000000222, 1095000000000000022, '解析工具', 'ai:mcp:parse', 3 FROM DUAL
	UNION ALL
	SELECT 1095000000000000223, 1095000000000000022, '调试', 'ai:mcp:debug', 4 FROM DUAL
	UNION ALL
	SELECT 1095000000000000224, 1095000000000000022, '锁定', 'ai:mcp:lock', 5 FROM DUAL
	UNION ALL
	SELECT 1095000000000000225, 1095000000000000022, '设为默认', 'ai:mcp:default', 6 FROM DUAL
	UNION ALL
	SELECT 1095000000000000226, 1095000000000000022, '对外暴露', 'ai:mcp:server', 7 FROM DUAL
	UNION ALL
	SELECT 1095000000000000230, 1095000000000000023, '保存向量库', 'ai:vector:save', 1 FROM DUAL
	UNION ALL
	SELECT 1095000000000000231, 1095000000000000023, '删除向量库', 'ai:vector:remove', 2 FROM DUAL
	UNION ALL
	SELECT 1095000000000000232, 1095000000000000023, '测试连接', 'ai:vector:test', 3 FROM DUAL
	UNION ALL
	SELECT 1095000000000000240, 1095000000000000024, '保存数据源', 'ai:datasource:save', 1 FROM DUAL
	UNION ALL
	SELECT 1095000000000000241, 1095000000000000024, '删除数据源', 'ai:datasource:remove', 2 FROM DUAL
	UNION ALL
	SELECT 1095000000000000242, 1095000000000000024, '测试连接', 'ai:datasource:test', 3 FROM DUAL
	UNION ALL
	SELECT 1095000000000000250, 1095000000000000025, '保存渠道', 'ai:channel:save', 1 FROM DUAL
	UNION ALL
	SELECT 1095000000000000251, 1095000000000000025, '删除渠道', 'ai:channel:remove', 2 FROM DUAL
	UNION ALL
	SELECT 1095000000000000252, 1095000000000000025, '调试发送', 'ai:channel:debug', 3 FROM DUAL
) v
WHERE NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.permission = v.perm AND x.is_deleted = 0);

-- 按钮 F（运维）
INSERT INTO sys_menu (id, parent_id, menu_name, permission, menu_type, sort, create_time, is_deleted)
SELECT v.id, v.pid, v.n, v.perm, 'F', v.s, SYSDATE, 0
FROM (
	SELECT 1095000000000000300 AS id, 1095000000000000030 AS pid, '保存密钥' AS n, 'ai:secret:save' AS perm, 1 AS s FROM DUAL
	UNION ALL
	SELECT 1095000000000000301, 1095000000000000030, '删除密钥', 'ai:secret:remove', 2 FROM DUAL
	UNION ALL
	SELECT 1095000000000000302, 1095000000000000030, '启停密钥', 'ai:secret:status', 3 FROM DUAL
	UNION ALL
	SELECT 1095000000000000310, 1095000000000000031, '对话详情', 'ai:conversation:detail', 1 FROM DUAL
	UNION ALL
	SELECT 1095000000000000311, 1095000000000000031, '导出对话', 'ai:conversation:export', 2 FROM DUAL
	UNION ALL
	SELECT 1095000000000000320, 1095000000000000032, '导出账单', 'ai:billing:export', 1 FROM DUAL
	UNION ALL
	SELECT 1095000000000000330, 1095000000000000033, '保存配额', 'ai:quota:save', 1 FROM DUAL
) v
WHERE NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.permission = v.perm AND x.is_deleted = 0);

-- ========== ai_rag_vector ==========
-- pg2dm: manual
-- 达梦无 pgvector：知识库正文列 + 向量表（不含 embedding 列），检索走关键词。

ALTER TABLE ai_knowledge_asset ADD content_text CLOB;

CREATE TABLE ai_kb_vector (
	id              BIGINT PRIMARY KEY,
	tenant_id       VARCHAR(12),
	knowledge_id    BIGINT NOT NULL,
	segment_id      BIGINT NOT NULL,
	asset_id        BIGINT,
	dims            INT DEFAULT 768 NOT NULL,
	content_preview VARCHAR(512),
	create_time     TIMESTAMP,
	update_time     TIMESTAMP,
	is_deleted      INT DEFAULT 0 NOT NULL
);
CREATE UNIQUE INDEX uk_ai_kb_vector_seg ON ai_kb_vector (segment_id);
CREATE INDEX idx_ai_kb_vector_kb ON ai_kb_vector (knowledge_id);

-- ========== fix_nested_menu_layout ==========
-- pg2dm: manual
-- 修复二级目录误配 /index/index 导致内容区嵌套双菜单

UPDATE sys_menu
SET component = NULL, update_time = SYSDATE
WHERE menu_type = 'M'
  AND parent_id <> 0
  AND component = '/index/index'
  AND is_deleted = 0;

-- 顶部菜单方案：按租户保存一组菜单，并指定其中一个为主页
CREATE TABLE sys_top_menu (
	id          BIGINT PRIMARY KEY,
	tenant_id   VARCHAR(12),
	code        VARCHAR(64) NOT NULL,
	name        VARCHAR(64) NOT NULL,
	icon        VARCHAR(64),
	path        VARCHAR(128),
	sort        INT DEFAULT 0 NOT NULL,
	is_main     INT DEFAULT 0 NOT NULL,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT DEFAULT 0 NOT NULL
);
COMMENT ON TABLE sys_top_menu IS '顶部菜单方案';
COMMENT ON COLUMN sys_top_menu.is_main IS '是否主页：0 否 / 1 是，同一租户同时只有一个';

CREATE TABLE sys_top_menu_menu (
	id          BIGINT PRIMARY KEY,
	top_menu_id BIGINT NOT NULL,
	menu_id     BIGINT NOT NULL,
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT DEFAULT 0 NOT NULL
);
COMMENT ON TABLE sys_top_menu_menu IS '顶部菜单方案包含的菜单';

-- 数据权限规则：启用后登记受控表，并在比角色更严时收紧该表的查询
CREATE TABLE sys_data_scope (
	id            BIGINT PRIMARY KEY,
	resource_code VARCHAR(64)  NOT NULL,
	scope_name    VARCHAR(64)  NOT NULL,
	menu_id       BIGINT,
	table_name    VARCHAR(64)  NOT NULL,
	dept_column   VARCHAR(64)  NOT NULL,
	user_column   VARCHAR(64)  NOT NULL,
	scope_type    INT DEFAULT 1 NOT NULL,
	status        INT DEFAULT 1 NOT NULL,
	remark        VARCHAR(255),
	create_time   TIMESTAMP,
	update_time   TIMESTAMP,
	is_deleted    INT DEFAULT 0 NOT NULL
);
COMMENT ON TABLE sys_data_scope IS '数据权限规则';
COMMENT ON COLUMN sys_data_scope.scope_type IS '1 全部 / 2 本部门 / 3 本部门及子部门 / 4 仅本人';
COMMENT ON COLUMN sys_data_scope.status IS '1 启用 / 0 停用';

-- 接口权限：启用后，除平台管理员外只有被授权的角色能调用该路径
CREATE TABLE sys_api_scope (
	id            BIGINT PRIMARY KEY,
	resource_code VARCHAR(64)  NOT NULL,
	scope_name    VARCHAR(64)  NOT NULL,
	scope_path    VARCHAR(128) NOT NULL,
	scope_type    INT DEFAULT 1 NOT NULL,
	menu_id       BIGINT,
	status        INT DEFAULT 1 NOT NULL,
	remark        VARCHAR(255),
	create_time   TIMESTAMP,
	update_time   TIMESTAMP,
	is_deleted    INT DEFAULT 0 NOT NULL
);
CREATE TABLE sys_role_api_scope (
	id           BIGINT PRIMARY KEY,
	role_id      BIGINT NOT NULL,
	api_scope_id BIGINT NOT NULL,
	create_time  TIMESTAMP,
	update_time  TIMESTAMP,
	is_deleted   INT DEFAULT 0 NOT NULL
);
COMMENT ON TABLE sys_api_scope IS '接口权限规则';
COMMENT ON COLUMN sys_api_scope.scope_type IS '1 系统接口 / 2 业务接口';
COMMENT ON COLUMN sys_api_scope.status IS '1 启用 / 0 停用';
COMMENT ON TABLE sys_role_api_scope IS '角色已授权的接口权限';

ALTER TABLE sys_login_log ADD grant_type VARCHAR(32);
COMMENT ON COLUMN sys_login_log.grant_type IS 'password 密码 / sms 短信 / social 社交 / refresh_token 刷新';

-- 密钥调用记录：每次校验留下路径、结果和耗时，SecretKey 不入库
CREATE TABLE sys_api_key_log (
	id          BIGINT PRIMARY KEY,
	tenant_id   VARCHAR(12),
	api_key_id  BIGINT,
	access_key  VARCHAR(64),
	key_name    VARCHAR(64),
	request_uri VARCHAR(255),
	method      VARCHAR(16),
	remote_ip   VARCHAR(64),
	user_agent  VARCHAR(512),
	params      VARCHAR(1000),
	cost_ms     INT,
	status      INT DEFAULT 0 NOT NULL,
	msg         VARCHAR(255),
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT DEFAULT 0 NOT NULL
);
COMMENT ON TABLE sys_api_key_log IS '密钥调用记录';
COMMENT ON COLUMN sys_api_key_log.status IS '1 通过 / 0 拒绝';
COMMENT ON COLUMN sys_api_key_log.params IS '调用摘要，不含密钥明文';

-- 通用日志：按级别和业务编号留下业务流水，参数里的口令类内容要隐藏
CREATE TABLE sys_usual_log (
	id          BIGINT PRIMARY KEY,
	tenant_id   VARCHAR(12),
	log_level   VARCHAR(16) NOT NULL,
	log_id      VARCHAR(64),
	log_data    VARCHAR(1000),
	request_uri VARCHAR(255),
	method      VARCHAR(16),
	remote_ip   VARCHAR(64),
	user_agent  VARCHAR(512),
	create_time TIMESTAMP,
	update_time TIMESTAMP,
	is_deleted  INT DEFAULT 0 NOT NULL
);
COMMENT ON TABLE sys_usual_log IS '通用日志';
COMMENT ON COLUMN sys_usual_log.log_level IS 'info 信息 / debug 调试 / warn 警告 / error 错误';
COMMENT ON COLUMN sys_usual_log.log_id IS '业务编号，例如被锁定的账号';
CREATE INDEX  idx_usual_log_tenant_del_id ON sys_usual_log (tenant_id, is_deleted, id DESC);

CREATE TABLE sys_job_server (
	id            BIGINT PRIMARY KEY,
	tenant_id     VARCHAR(12),
	server_name   VARCHAR(64)  NOT NULL,
	server_url    VARCHAR(200) NOT NULL,
	app_name      VARCHAR(64)  NOT NULL,
	app_password  VARCHAR(512) NOT NULL,
	remark        VARCHAR(200),
	sync_status   INT,
	sync_msg      VARCHAR(255),
	sync_time     TIMESTAMP,
	create_time   TIMESTAMP,
	update_time   TIMESTAMP,
	is_deleted    INT DEFAULT 0 NOT NULL
);
COMMENT ON TABLE sys_job_server IS '任务服务';
COMMENT ON COLUMN sys_job_server.sync_status IS '1 已同步 / 0 未连上，空表示还没同步';

CREATE TABLE sys_gen_datasource (
	id              BIGINT PRIMARY KEY,
	tenant_id       VARCHAR(12),
	ds_name         VARCHAR(64)  NOT NULL,
	jdbc_url        VARCHAR(300) NOT NULL,
	username        VARCHAR(64)  NOT NULL,
	password        VARCHAR(512) NOT NULL,
	driver_class    VARCHAR(128),
	remark          VARCHAR(200),
	connect_status  INT,
	connect_msg     VARCHAR(255),
	connect_time    TIMESTAMP,
	create_time     TIMESTAMP,
	update_time     TIMESTAMP,
	is_deleted      INT DEFAULT 0 NOT NULL
);
COMMENT ON TABLE sys_gen_datasource IS '代码生成数据源';
COMMENT ON COLUMN sys_gen_datasource.connect_status IS '1 已连上 / 0 未连上';
COMMENT ON COLUMN sys_gen_datasource.password IS '数据库口令，接口不回传';

CREATE TABLE sys_gen_scheme (
	id              BIGINT PRIMARY KEY,
	tenant_id       VARCHAR(12),
	scheme_name     VARCHAR(64)  NOT NULL,
	scheme_code     VARCHAR(40)  NOT NULL,
	module_name     VARCHAR(32)  NOT NULL,
	base_package    VARCHAR(120) NOT NULL,
	table_prefix    VARCHAR(20),
	author          VARCHAR(32)  NOT NULL,
	parent_menu_id  BIGINT,
	remark          VARCHAR(200),
	status          INT DEFAULT 0 NOT NULL,
	create_time     TIMESTAMP,
	update_time     TIMESTAMP,
	is_deleted      INT DEFAULT 0 NOT NULL
);
COMMENT ON TABLE sys_gen_scheme IS '代码生成方案';
COMMENT ON COLUMN sys_gen_scheme.status IS '1 启用 / 0 未启用，同一租户只启用一套';

ALTER TABLE sys_data_audit ADD action VARCHAR(16);
ALTER TABLE sys_data_audit ADD http_method VARCHAR(16);
ALTER TABLE sys_data_audit ADD request_path VARCHAR(255);
ALTER TABLE sys_data_audit ADD client_ip VARCHAR(64);
COMMENT ON COLUMN sys_data_audit.action IS 'create 新增 / update 修改 / delete 删除';
COMMENT ON COLUMN sys_data_audit.http_method IS '触发这次变更的请求方法';
COMMENT ON COLUMN sys_data_audit.request_path IS '触发这次变更的请求路径';
COMMENT ON COLUMN sys_data_audit.client_ip IS '触发这次变更的来源地址';

ALTER TABLE sys_post ADD category VARCHAR(16);
COMMENT ON COLUMN sys_post.category IS 'manage 管理 / tech 技术 / biz 业务';

ALTER TABLE sys_dept ADD full_name VARCHAR(128);
ALTER TABLE sys_dept ADD category VARCHAR(16);
COMMENT ON COLUMN sys_dept.full_name IS '部门全称';
COMMENT ON COLUMN sys_dept.category IS 'company 公司 / dept 部门 / team 小组';

ALTER TABLE sys_api_key ADD expire_time TIMESTAMP;
ALTER TABLE sys_api_key ADD api_path VARCHAR(255);
COMMENT ON COLUMN sys_api_key.expire_time IS '到期时间，空表示不限制';
COMMENT ON COLUMN sys_api_key.api_path IS '允许调用的路径，逗号分隔，空表示不限制';

-- ====================================================================
-- section: file-permissions
-- ====================================================================
-- pg2dm: manual
-- 附件越权治理（达梦；原 B4 误追加进已发布 V1，现移到这里）。幂等。
BEGIN
	EXECUTE IMMEDIATE 'ALTER TABLE sys_attach ADD create_user BIGINT';
EXCEPTION WHEN OTHERS THEN NULL;
END;
/
COMMENT ON COLUMN sys_attach.create_user IS '上传者用户 id';

INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_menu(id)) */ INTO sys_menu (id, parent_id, menu_name, menu_type, permission, sort, create_time, is_deleted) VALUES
(1077000000000000001, 1200000000000000112, '管理全部附件', 'F', 'sys:file:manage', 1, SYSDATE, 0),
(1077000000000000002, 1200000000000000112, '上传公开附件', 'F', 'sys:file:public', 2, SYSDATE, 0),
(1077000000000000003, 1200000000000000112, '删除附件',     'F', 'sys:file:remove', 3, SYSDATE, 0);

INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_role_menu(id)) */ INTO sys_role_menu (id, role_id, menu_id, create_time, is_deleted)
SELECT 1077000000000000101, MIN(r.id), 1077000000000000001, SYSDATE, 0 FROM sys_role r WHERE r.role_code = 'admin' AND r.is_deleted = 0
  AND NOT EXISTS (SELECT 1 FROM sys_role_menu x WHERE x.role_id = r.id AND x.menu_id = 1077000000000000001) HAVING COUNT(*) > 0;
INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_role_menu(id)) */ INTO sys_role_menu (id, role_id, menu_id, create_time, is_deleted)
SELECT 1077000000000000102, MIN(r.id), 1077000000000000002, SYSDATE, 0 FROM sys_role r WHERE r.role_code = 'admin' AND r.is_deleted = 0
  AND NOT EXISTS (SELECT 1 FROM sys_role_menu x WHERE x.role_id = r.id AND x.menu_id = 1077000000000000002) HAVING COUNT(*) > 0;
INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX(sys_role_menu(id)) */ INTO sys_role_menu (id, role_id, menu_id, create_time, is_deleted)
SELECT 1077000000000000103, MIN(r.id), 1077000000000000003, SYSDATE, 0 FROM sys_role r WHERE r.role_code = 'admin' AND r.is_deleted = 0
  AND NOT EXISTS (SELECT 1 FROM sys_role_menu x WHERE x.role_id = r.id AND x.menu_id = 1077000000000000003) HAVING COUNT(*) > 0;

-- ====================================================================
-- section: unique-index-delete-flag
-- ====================================================================
-- pg2dm: manual
-- 唯一索引只约束未删除的行（达梦）。与 PG V7 同号。
-- 背景：V1 在达梦上把 6 个唯一索引建成全量唯一（PG 是 WHERE is_deleted = 0 的部分唯一）。
-- 逻辑删除后的行仍占着键，删租户后再建同编号租户、撤销菜单后再授权都会撞键。
-- 做法：函数唯一索引，键列包一层 CASE WHEN is_deleted = 0 THEN 列 END。
-- 已删除的行整组键都是 NULL。达梦按 Oracle 口径：整组键全为 NULL 的行互不冲突，部分为 NULL 仍会冲突，
-- 所以每一列都要包 CASE，不能只包一列。同一个键可以反复删除、反复新建；未删除的行与原索引同样唯一。
-- 不用 (列, is_deleted)：同一个键删两次会有两行 (列, 1)，第二次删除就撞键。
-- 手机号：V1 在达梦上只是普通索引。改成与 PG 相同的口径：未删除、手机号非空非空串时，同租户内唯一。
-- 达梦的 DDL 自动提交，所以第 1 步查重放在最前面：有重复就中止，此时还没有改任何索引。

-- 1. 先查重复手机号
DECLARE
	dup_groups INT;
BEGIN
	SELECT COUNT(*) INTO dup_groups FROM (
		SELECT tenant_id, phone FROM sys_user
		WHERE is_deleted = 0 AND phone IS NOT NULL AND phone <> ''
		GROUP BY tenant_id, phone HAVING COUNT(*) > 1
	) d;
	IF dup_groups > 0 THEN
		RAISE_APPLICATION_ERROR(-20001, 'V7 升级中止：sys_user 有 ' || dup_groups
			|| ' 组同租户重复手机号（未删除用户），手机号唯一索引建不了。请按 https://docs.mugsun.com/boot/upgrade 的「同租户重复手机号」一节查出并处理，再重新执行迁移');
	END IF;
END;
/

-- 2. 6 个唯一索引改为只约束未删除的行
DROP INDEX IF EXISTS uk_tenant_code;
CREATE UNIQUE INDEX uk_tenant_code ON sys_tenant (CASE WHEN is_deleted = 0 THEN tenant_code END);

DROP INDEX IF EXISTS uk_user_tenant_username;
CREATE UNIQUE INDEX uk_user_tenant_username ON sys_user (
	CASE WHEN is_deleted = 0 THEN tenant_id END, CASE WHEN is_deleted = 0 THEN username END);

DROP INDEX IF EXISTS uk_user_role;
CREATE UNIQUE INDEX uk_user_role ON sys_user_role (
	CASE WHEN is_deleted = 0 THEN user_id END, CASE WHEN is_deleted = 0 THEN role_id END);

DROP INDEX IF EXISTS uk_role_menu;
CREATE UNIQUE INDEX uk_role_menu ON sys_role_menu (
	CASE WHEN is_deleted = 0 THEN role_id END, CASE WHEN is_deleted = 0 THEN menu_id END);

DROP INDEX IF EXISTS uk_role_dept;
CREATE UNIQUE INDEX uk_role_dept ON sys_role_dept (
	CASE WHEN is_deleted = 0 THEN role_id END, CASE WHEN is_deleted = 0 THEN dept_id END);

DROP INDEX IF EXISTS uk_tenant_ds_code;
CREATE UNIQUE INDEX uk_tenant_ds_code ON sys_tenant_datasource (CASE WHEN is_deleted = 0 THEN tenant_code END);

-- 3. 手机号：普通索引换成唯一索引。已删除、手机号为 NULL 或空串的行整组键为 NULL，不参与唯一
DROP INDEX IF EXISTS uk_user_tenant_phone;
CREATE UNIQUE INDEX uk_user_tenant_phone ON sys_user (
	CASE WHEN is_deleted = 0 AND phone IS NOT NULL AND phone <> '' THEN tenant_id END,
	CASE WHEN is_deleted = 0 AND phone IS NOT NULL AND phone <> '' THEN phone END);

-- ====================================================================
-- section: oper-log-chain-guard
-- ====================================================================
-- pg2dm: manual
-- 操作日志哈希链多节点防分叉（达梦）。
-- ① 链头锁行：落库事务内 SELECT ... FOR UPDATE 串行化各实例的「读链头→写新记录」。
CREATE TABLE sys_oper_log_chain (
	id          INT       PRIMARY KEY,
	update_time TIMESTAMP
);
INSERT INTO sys_oper_log_chain (id, update_time)
SELECT 1, SYSDATE FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM sys_oper_log_chain WHERE id = 1);
COMMENT ON TABLE sys_oper_log_chain IS '操作日志哈希链链头锁（单行 id=1）';

-- ② 唯一兜底：新记录 chain_prev = prev_hash，唯一索引让两条记录无法接在同一链头后。
--    历史记录保持 NULL（不回填，避免历史分叉/重复的 prev_hash 让本迁移失败；达梦唯一索引允许多个 NULL）。
ALTER TABLE sys_oper_log ADD chain_prev VARCHAR(64);
COMMENT ON COLUMN sys_oper_log.chain_prev IS '链唯一兜底：新记录等于 prev_hash，历史记录为空';
CREATE UNIQUE INDEX uk_oper_log_chain_prev ON sys_oper_log (chain_prev);

-- ====================================================================
-- section: tenant-captcha
-- ====================================================================
-- pg2dm: manual
-- 租户级行为验证码开关（达梦）。幂等。
BEGIN
	EXECUTE IMMEDIATE 'ALTER TABLE sys_tenant ADD captcha_enabled INT DEFAULT 1';
EXCEPTION WHEN OTHERS THEN NULL;
END;
/
UPDATE sys_tenant SET captcha_enabled = 1 WHERE captcha_enabled IS NULL;
COMMENT ON COLUMN sys_tenant.captcha_enabled IS '行为验证码开关（1/NULL 开，0 关）';

-- ====================================================================
-- section: tenant-captcha-types
-- ====================================================================
-- pg2dm: manual
-- 租户启用的行为验证码题型（达梦）。幂等：先查列是否存在，不吞其它错误。
-- 用 ALL_TAB_COLUMNS + OWNER = 当前模式：迁移账号不是表 owner（只授了 ALTER ANY TABLE 等）时也能正确判列。
DECLARE
	cnt INT;
BEGIN
	SELECT COUNT(*) INTO cnt FROM ALL_TAB_COLUMNS
	 WHERE OWNER = SYS_CONTEXT('USERENV', 'CURRENT_SCHEMA')
	   AND TABLE_NAME = UPPER('sys_tenant') AND COLUMN_NAME = UPPER('captcha_types');
	IF cnt = 0 THEN
		EXECUTE IMMEDIATE 'ALTER TABLE sys_tenant ADD captcha_types VARCHAR(128)';
	END IF;
END;
/
COMMENT ON COLUMN sys_tenant.captcha_types IS '启用的验证码题型（SLIDER,ROTATE,WORD_CLICK,ICON_CLICK,JIGSAW；NULL 用平台默认）';

-- ====================================================================
-- section: tenant-code-full-unique
-- ====================================================================
-- pg2dm: manual
-- 租户编号永不复用（达梦）。与 PG V11 同号。
-- sys_tenant.tenant_code 改回全量唯一（含已删除行）。
-- uk_tenant_ds_code 不动，仍是 V7 的 CASE 表达式索引、只约束未删除行：现存租户可以删掉数据源配置再用同一编号重建。
-- 背景：删租户只逻辑删除组织数据，业务表、凭据、会话、数据源路由仍按编号关联。编号一旦被新租户复用，
-- 新租户会接手旧租户的残留数据。应用层 genCode 查重已包含已删除行，这里在库层兜底。
-- V1 是全量唯一，V7 把 uk_tenant_code 改成了只约束未删除行，本版本改回。
-- 达梦的 DDL 自动提交，所以第 1 步查重放在最前面：已经有编号被复用就中止，此时还没有改任何索引。

-- 1. 先查重复编号（含已删除行）
DECLARE
	dup_tenant INT;
BEGIN
	SELECT COUNT(*) INTO dup_tenant FROM (
		SELECT tenant_code FROM sys_tenant GROUP BY tenant_code HAVING COUNT(*) > 1) d;
	IF dup_tenant > 0 THEN
		RAISE_APPLICATION_ERROR(-20001, 'V11 升级中止：sys_tenant 有 ' || dup_tenant
			|| ' 个租户编号被重复使用（含已删除行），全量唯一索引建不了。请按 https://docs.mugsun.com/boot/upgrade 的「V11 中止：租户编号被复用」一节查出并处理，再重新执行迁移');
	END IF;
END;
/

-- 2. uk_tenant_code 改回全量唯一
DROP INDEX IF EXISTS uk_tenant_code;
CREATE UNIQUE INDEX uk_tenant_code ON sys_tenant (tenant_code);

-- ====================================================================
-- section: export-import-upload-flow-perm
-- ====================================================================
-- pg2dm: manual
-- 导出/导入/上传/表单/流程按钮权限码（达梦）。幂等。
-- 1) 用户导出导入拆出 sys:user:export / sys:user:import（原为 sys:user:list / sys:user:add）
-- 2) 附件上传 sys:file:upload（原先登录即可）
-- 3) 表单设计保存删除、流程部署设计发布改为方法级注解，权限码与原兜底守卫派生的码一致
-- 升级不掉权限：
-- - 已有 sys:user:list 的角色补授导出码，已有 sys:user:add 的角色补授导入码
-- - sys:file:upload 补授给全部现有角色（意见反馈等页面也在用上传）
-- - 表单、流程的新按钮只补授给各租户的 admin 角色（原先非管理员本就会被兜底守卫拒绝）。
--   admin 现在经 MugsunStpInterface 直接拿到通配 *，这条补授当前是冗余的，
--   为将来收回通配预留；脚本已在测试库执行过，不再改语句，只改注释
-- 父级按业务键 path 找（全新库与升级库的主键不同）；父菜单不存在时跳过。

INSERT INTO sys_menu (id, parent_id, menu_name, menu_type, permission, sort, create_time, is_deleted)
SELECT 1078000000000000001, (SELECT MIN(id) FROM sys_menu WHERE path = '/system/user' AND is_deleted = 0),
       '导出用户', 'F', 'sys:user:export', 6, SYSDATE, 0 FROM DUAL
WHERE EXISTS (SELECT 1 FROM sys_menu WHERE path = '/system/user' AND is_deleted = 0)
  AND NOT EXISTS (SELECT 1 FROM sys_menu WHERE id = 1078000000000000001 OR (permission = 'sys:user:export' AND is_deleted = 0));
INSERT INTO sys_menu (id, parent_id, menu_name, menu_type, permission, sort, create_time, is_deleted)
SELECT 1078000000000000002, (SELECT MIN(id) FROM sys_menu WHERE path = '/system/user' AND is_deleted = 0),
       '导入用户', 'F', 'sys:user:import', 7, SYSDATE, 0 FROM DUAL
WHERE EXISTS (SELECT 1 FROM sys_menu WHERE path = '/system/user' AND is_deleted = 0)
  AND NOT EXISTS (SELECT 1 FROM sys_menu WHERE id = 1078000000000000002 OR (permission = 'sys:user:import' AND is_deleted = 0));
INSERT INTO sys_menu (id, parent_id, menu_name, menu_type, permission, sort, create_time, is_deleted)
SELECT 1078000000000000003, (SELECT MIN(id) FROM sys_menu WHERE path = '/system/attach' AND is_deleted = 0),
       '上传附件', 'F', 'sys:file:upload', 4, SYSDATE, 0 FROM DUAL
WHERE EXISTS (SELECT 1 FROM sys_menu WHERE path = '/system/attach' AND is_deleted = 0)
  AND NOT EXISTS (SELECT 1 FROM sys_menu WHERE id = 1078000000000000003 OR (permission = 'sys:file:upload' AND is_deleted = 0));
INSERT INTO sys_menu (id, parent_id, menu_name, menu_type, permission, sort, create_time, is_deleted)
SELECT 1078000000000000004, (SELECT MIN(id) FROM sys_menu WHERE path = '/system/form-designer' AND is_deleted = 0),
       '保存表单', 'F', 'sys:form:save', 1, SYSDATE, 0 FROM DUAL
WHERE EXISTS (SELECT 1 FROM sys_menu WHERE path = '/system/form-designer' AND is_deleted = 0)
  AND NOT EXISTS (SELECT 1 FROM sys_menu WHERE id = 1078000000000000004 OR (permission = 'sys:form:save' AND is_deleted = 0));
INSERT INTO sys_menu (id, parent_id, menu_name, menu_type, permission, sort, create_time, is_deleted)
SELECT 1078000000000000005, (SELECT MIN(id) FROM sys_menu WHERE path = '/system/form-designer' AND is_deleted = 0),
       '删除表单', 'F', 'sys:form:remove', 2, SYSDATE, 0 FROM DUAL
WHERE EXISTS (SELECT 1 FROM sys_menu WHERE path = '/system/form-designer' AND is_deleted = 0)
  AND NOT EXISTS (SELECT 1 FROM sys_menu WHERE id = 1078000000000000005 OR (permission = 'sys:form:remove' AND is_deleted = 0));
INSERT INTO sys_menu (id, parent_id, menu_name, menu_type, permission, sort, create_time, is_deleted)
SELECT 1078000000000000006, (SELECT MIN(id) FROM sys_menu WHERE path = '/system/flow-def' AND is_deleted = 0),
       '部署流程', 'F', 'sys:flow:deploy', 1, SYSDATE, 0 FROM DUAL
WHERE EXISTS (SELECT 1 FROM sys_menu WHERE path = '/system/flow-def' AND is_deleted = 0)
  AND NOT EXISTS (SELECT 1 FROM sys_menu WHERE id = 1078000000000000006 OR (permission = 'sys:flow:deploy' AND is_deleted = 0));
INSERT INTO sys_menu (id, parent_id, menu_name, menu_type, permission, sort, create_time, is_deleted)
SELECT 1078000000000000007, (SELECT MIN(id) FROM sys_menu WHERE path = '/system/flow-def' AND is_deleted = 0),
       '发布/下线流程', 'F', 'sys:flow:definition', 2, SYSDATE, 0 FROM DUAL
WHERE EXISTS (SELECT 1 FROM sys_menu WHERE path = '/system/flow-def' AND is_deleted = 0)
  AND NOT EXISTS (SELECT 1 FROM sys_menu WHERE id = 1078000000000000007 OR (permission = 'sys:flow:definition' AND is_deleted = 0));
INSERT INTO sys_menu (id, parent_id, menu_name, menu_type, permission, sort, create_time, is_deleted)
SELECT 1078000000000000008, (SELECT MIN(id) FROM sys_menu WHERE path = '/system/flow-def' AND is_deleted = 0),
       '设计流程', 'F', 'sys:flow:design', 3, SYSDATE, 0 FROM DUAL
WHERE EXISTS (SELECT 1 FROM sys_menu WHERE path = '/system/flow-def' AND is_deleted = 0)
  AND NOT EXISTS (SELECT 1 FROM sys_menu WHERE id = 1078000000000000008 OR (permission = 'sys:flow:design' AND is_deleted = 0));
INSERT INTO sys_menu (id, parent_id, menu_name, menu_type, permission, sort, create_time, is_deleted)
SELECT 1078000000000000009, (SELECT MIN(id) FROM sys_menu WHERE path = '/system/flow-graph' AND is_deleted = 0),
       '图形设计流程', 'F', 'sys:flow:design-graph', 1, SYSDATE, 0 FROM DUAL
WHERE EXISTS (SELECT 1 FROM sys_menu WHERE path = '/system/flow-graph' AND is_deleted = 0)
  AND NOT EXISTS (SELECT 1 FROM sys_menu WHERE id = 1078000000000000009 OR (permission = 'sys:flow:design-graph' AND is_deleted = 0));

-- 补授。主键用 1078 保留段，从段内已用最大值往后排，不取全表 MAX(id)，避免撞上后续脚本或种子里的固定主键
INSERT INTO sys_role_menu (id, role_id, menu_id, create_time, is_deleted)
SELECT (SELECT COALESCE(MAX(id), 1078000000000100000) FROM sys_role_menu
        WHERE id BETWEEN 1078000000000100000 AND 1078999999999999999)
       + ROW_NUMBER() OVER (ORDER BY g.role_id, g.menu_id),
       g.role_id, g.menu_id, SYSDATE, 0
FROM (
	SELECT rm.role_id, nm.id AS menu_id
	FROM sys_role_menu rm
	JOIN sys_menu m ON m.id = rm.menu_id AND m.is_deleted = 0
	JOIN (SELECT 'sys:user:list' AS src, 'sys:user:export' AS dst FROM DUAL
	      UNION ALL SELECT 'sys:user:add', 'sys:user:import' FROM DUAL) n ON m.permission = n.src
	JOIN sys_menu nm ON nm.permission = n.dst AND nm.is_deleted = 0
	WHERE rm.is_deleted = 0
	UNION
	SELECT r.id, fm.id
	FROM sys_role r
	JOIN sys_menu fm ON fm.permission = 'sys:file:upload' AND fm.is_deleted = 0
	WHERE r.is_deleted = 0
	UNION
	SELECT r.id, am.id
	FROM sys_role r
	JOIN sys_menu am ON am.id BETWEEN 1078000000000000004 AND 1078000000000000009
	                AND am.permission IN ('sys:form:save', 'sys:form:remove', 'sys:flow:deploy', 'sys:flow:definition', 'sys:flow:design', 'sys:flow:design-graph') AND am.is_deleted = 0
	WHERE r.role_code = 'admin' AND r.is_deleted = 0
) g
WHERE NOT EXISTS (SELECT 1 FROM sys_role_menu x
                  WHERE x.role_id = g.role_id AND x.menu_id = g.menu_id AND x.is_deleted = 0);

-- ====================================================================
-- section: register-role-upload
-- ====================================================================
-- pg2dm: manual
-- 注册用户可上传附件（达梦）。幂等。
-- 1) 平台租户内置「普通用户」角色（role_code=user）改由迁移播种；原先由 DataInitializer 启动时补，
--    全新库在 V13 时还没有这个角色，拿不到 sys:file:upload。DataInitializer 见到已存在即跳过。
-- 2) 新参数 security.register.register-role-code：自助注册分配的角色，缺省 user；
--    与 security.register.default-role-code 分开（后者保留给其他默认归属场景）。
-- 3) user 角色和两个参数指向的角色补授 sys:file:upload。新建角色默认仍无任何权限。

INSERT INTO sys_role (id, role_name, role_code, sort, data_scope, tenant_id, create_time, is_deleted)
SELECT 1079000000000000001, '普通用户', 'user', 9, 4, '000000', SYSDATE, 0 FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM sys_role WHERE role_code = 'user' AND tenant_id = '000000' AND is_deleted = 0)
  AND NOT EXISTS (SELECT 1 FROM sys_role WHERE id = 1079000000000000001);

INSERT INTO sys_param (id, param_name, param_key, param_value, remark, create_time, is_deleted)
SELECT 1079000000000000011, '自助注册分配的角色', 'security.register.register-role-code', 'user',
       '自助注册成功后挂的角色编码（平台租户内）；置空则不挂角色', SYSDATE, 0 FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM sys_param WHERE param_key = 'security.register.register-role-code' AND is_deleted = 0)
  AND NOT EXISTS (SELECT 1 FROM sys_param WHERE id = 1079000000000000011);

INSERT INTO sys_role_menu (id, role_id, menu_id, create_time, is_deleted)
SELECT (SELECT COALESCE(MAX(id), 1079000000000100000) FROM sys_role_menu
        WHERE id BETWEEN 1079000000000100000 AND 1079999999999999999)
       + ROW_NUMBER() OVER (ORDER BY g.role_id),
       g.role_id, g.menu_id, SYSDATE, 0
FROM (
	SELECT DISTINCT r.id AS role_id, fm.id AS menu_id
	FROM sys_role r
	JOIN sys_menu fm ON fm.permission = 'sys:file:upload' AND fm.is_deleted = 0
	WHERE r.is_deleted = 0 AND r.tenant_id = '000000'
	  AND (r.role_code = 'user'
	       OR r.role_code IN (SELECT p.param_value FROM sys_param p WHERE p.is_deleted = 0
	                          AND p.param_key IN ('security.register.register-role-code',
	                                              'security.register.default-role-code')))
) g
WHERE NOT EXISTS (SELECT 1 FROM sys_role_menu x
                  WHERE x.role_id = g.role_id AND x.menu_id = g.menu_id AND x.is_deleted = 0);

-- ====================================================================
-- section: user-must-change-password
-- ====================================================================
-- pg2dm: manual
-- 首次登录强制改密标记（达梦）。幂等。
BEGIN
	EXECUTE IMMEDIATE 'ALTER TABLE sys_user ADD must_change_password SMALLINT DEFAULT 0 NOT NULL';
EXCEPTION WHEN OTHERS THEN NULL;
END;
/
COMMENT ON COLUMN sys_user.must_change_password IS '首次登录须改密：1 是 / 0 否（重置或发放一次性口令时置 1，用户改密后清 0）';

-- ====================================================================
-- section: gis-feature-wraps-antimeridian
-- ====================================================================
-- pg2dm: manual
-- PG 侧给 gis_feature 加 wraps_antimeridian 生成列。
-- 达梦无 PostGIS / 不建 gis_feature，空间查询走 Java 回落；本文件只占同号。
SELECT 1 FROM DUAL;

-- ====================================================================
-- section: gis-feature-wrap-index
-- ====================================================================
-- pg2dm: manual
-- PG 侧 V17 以非事务 Java 迁移 CREATE INDEX CONCURRENTLY。
-- 达梦无 gis_feature，占同号。
SELECT 1 FROM DUAL;

-- ====================================================================
-- section: track-error-issue-perm
-- ====================================================================
-- pg2dm: manual
-- 错误问题单写权限：sys:track-error-issue:edit（达梦）。幂等。

INSERT INTO sys_menu (id, parent_id, menu_name, menu_type, permission, sort, create_time, is_deleted)
SELECT 1093000000000000016,
       (SELECT MIN(id) FROM sys_menu WHERE permission = 'sys:track-error:list' AND is_deleted = 0),
       '错误问题单管理', 'F', 'sys:track-error-issue:edit', 1, SYSDATE, 0 FROM DUAL
WHERE EXISTS (SELECT 1 FROM sys_menu WHERE permission = 'sys:track-error:list' AND is_deleted = 0)
  AND NOT EXISTS (SELECT 1 FROM sys_menu WHERE id = 1093000000000000016)
  AND NOT EXISTS (SELECT 1 FROM sys_menu WHERE permission = 'sys:track-error-issue:edit' AND is_deleted = 0);

INSERT INTO sys_role_menu (id, role_id, menu_id, create_time, is_deleted)
SELECT (SELECT COALESCE(MAX(id), 1093000000000100000) FROM sys_role_menu
        WHERE id BETWEEN 1093000000000100000 AND 1093999999999999999)
       + ROWNUM, g.role_id, g.menu_id, SYSDATE, 0
FROM (
	SELECT rm.role_id, nm.id AS menu_id
	FROM sys_role_menu rm
	JOIN sys_menu m ON m.id = rm.menu_id AND m.is_deleted = 0
	JOIN sys_menu nm ON nm.permission = 'sys:track-error-issue:edit' AND nm.is_deleted = 0
	WHERE rm.is_deleted = 0 AND m.permission = 'sys:track-error:list'
) g
WHERE NOT EXISTS (SELECT 1 FROM sys_role_menu x
                  WHERE x.role_id = g.role_id AND x.menu_id = g.menu_id AND x.is_deleted = 0);

-- ====================================================================
-- section: track-ask-perm
-- ====================================================================
-- pg2dm: manual
-- 埋点问数据：sys:track-ask:list（达梦）。幂等。

INSERT INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, permission, sort, icon, is_public, create_time, is_deleted)
SELECT 1093000000000000017, p.id, '问数据', '/track/ask', '/track/ask', 'C', 'sys:track-ask:list', 12, 'ri:chat-search-line', 0, SYSDATE, 0
FROM sys_menu p
WHERE p.path = '/track' AND p.is_deleted = 0
  AND NOT EXISTS (SELECT 1 FROM sys_menu WHERE id = 1093000000000000017)
  AND NOT EXISTS (SELECT 1 FROM sys_menu WHERE permission = 'sys:track-ask:list' AND is_deleted = 0);

INSERT INTO sys_role_menu (id, role_id, menu_id, create_time, is_deleted)
SELECT (SELECT COALESCE(MAX(id), 1093000000000100000) FROM sys_role_menu
        WHERE id BETWEEN 1093000000000100000 AND 1093999999999999999)
       + ROWNUM, g.role_id, g.menu_id, SYSDATE, 0
FROM (
	SELECT rm.role_id, nm.id AS menu_id
	FROM sys_role_menu rm
	JOIN sys_menu m ON m.id = rm.menu_id AND m.is_deleted = 0
	JOIN sys_menu nm ON nm.permission = 'sys:track-ask:list' AND nm.is_deleted = 0
	WHERE rm.is_deleted = 0 AND m.permission = 'sys:track-overview:list'
) g
WHERE NOT EXISTS (SELECT 1 FROM sys_role_menu x
                  WHERE x.role_id = g.role_id AND x.menu_id = g.menu_id AND x.is_deleted = 0);

-- ====================================================================
-- section: track-spatial-perm
-- ====================================================================
-- pg2dm: manual
-- 空间行为分析：sys:track-spatial:list（达梦）。幂等。

INSERT INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, permission, sort, icon, is_public, create_time, is_deleted)
SELECT 1093000000000000018, p.id, '空间行为', '/track/spatial', '/track/spatial', 'C', 'sys:track-spatial:list', 13, 'ri:map-2-line', 0, SYSDATE, 0
FROM sys_menu p
WHERE p.path = '/track' AND p.is_deleted = 0
  AND NOT EXISTS (SELECT 1 FROM sys_menu WHERE id = 1093000000000000018)
  AND NOT EXISTS (SELECT 1 FROM sys_menu WHERE permission = 'sys:track-spatial:list' AND is_deleted = 0);

INSERT INTO sys_role_menu (id, role_id, menu_id, create_time, is_deleted)
SELECT (SELECT COALESCE(MAX(id), 1093000000000100000) FROM sys_role_menu
        WHERE id BETWEEN 1093000000000100000 AND 1093999999999999999)
       + ROWNUM, g.role_id, g.menu_id, SYSDATE, 0
FROM (
	SELECT rm.role_id, nm.id AS menu_id
	FROM sys_role_menu rm
	JOIN sys_menu m ON m.id = rm.menu_id AND m.is_deleted = 0
	JOIN sys_menu nm ON nm.permission = 'sys:track-spatial:list' AND nm.is_deleted = 0
	WHERE rm.is_deleted = 0 AND m.permission = 'sys:track-overview:list'
) g
WHERE NOT EXISTS (SELECT 1 FROM sys_role_menu x
                  WHERE x.role_id = g.role_id AND x.menu_id = g.menu_id AND x.is_deleted = 0);

-- ====================================================================
-- section: form-tenant
-- ====================================================================
-- pg2dm: manual
-- 低代码表单按租户隔离（达梦）。与 PG V21 同号。幂等：先查列是否存在，不吞其它错误。
-- 存量的表单和填报一律归平台租户 000000，原因见 PG V21。
-- 表单标识改为租户内唯一，写法同 V7：每个键列都包 CASE WHEN is_deleted = 0，已删除的表单不占标识。
DECLARE
	cnt INT;
BEGIN
	SELECT COUNT(*) INTO cnt FROM ALL_TAB_COLUMNS
	 WHERE OWNER = SYS_CONTEXT('USERENV', 'CURRENT_SCHEMA')
	   AND TABLE_NAME = UPPER('sys_form') AND COLUMN_NAME = UPPER('tenant_id');
	IF cnt = 0 THEN
		EXECUTE IMMEDIATE 'ALTER TABLE sys_form ADD tenant_id VARCHAR(12)';
	END IF;
	SELECT COUNT(*) INTO cnt FROM ALL_TAB_COLUMNS
	 WHERE OWNER = SYS_CONTEXT('USERENV', 'CURRENT_SCHEMA')
	   AND TABLE_NAME = UPPER('sys_form_data') AND COLUMN_NAME = UPPER('tenant_id');
	IF cnt = 0 THEN
		EXECUTE IMMEDIATE 'ALTER TABLE sys_form_data ADD tenant_id VARCHAR(12)';
	END IF;
END;
/
UPDATE sys_form SET tenant_id = '000000' WHERE tenant_id IS NULL;
UPDATE sys_form_data SET tenant_id = '000000' WHERE tenant_id IS NULL;

DROP INDEX IF EXISTS uk_form_key;
DROP INDEX IF EXISTS uk_form_tenant_key;
CREATE UNIQUE INDEX uk_form_tenant_key ON sys_form (
	CASE WHEN is_deleted = 0 THEN tenant_id END, CASE WHEN is_deleted = 0 THEN form_key END);

COMMENT ON COLUMN sys_form.tenant_id IS '租户编号';
COMMENT ON COLUMN sys_form_data.tenant_id IS '租户编号（与所属表单相同）';

-- ====================================================================
-- section: track-storage-quota-params
-- ====================================================================
-- pg2dm: manual
-- 埋点回放和接口响应体的存储容量参数（达梦）。与 PG V22 同号同义。幂等：同 id 或同参数键已存在就跳过。
-- 参数含义见 PG V22；已有同名参数不覆盖。
INSERT INTO sys_param (id, param_name, param_key, param_value, remark, create_time, is_deleted)
SELECT 900023, '回放和响应体全平台每日落盘上限(字节)', 'track.storage.daily-max-bytes', '10737418240', '所有应用合计，按落盘的 gzip 字节、UTC 自然日计；超出后当天拒收（429）', SYSDATE, 0 FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM sys_param WHERE id = 900023 OR param_key = 'track.storage.daily-max-bytes');

INSERT INTO sys_param (id, param_name, param_key, param_value, remark, create_time, is_deleted)
SELECT 900024, '回放和响应体单应用每日落盘上限(字节)', 'track.storage.app-daily-max-bytes', '2147483648', '每个应用单独计，按落盘的 gzip 字节、UTC 自然日计；超出后该应用当天拒收（429），不影响其它应用', SYSDATE, 0 FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM sys_param WHERE id = 900024 OR param_key = 'track.storage.app-daily-max-bytes');

INSERT INTO sys_param (id, param_name, param_key, param_value, remark, create_time, is_deleted)
SELECT 900025, '埋点存储盘最低剩余空间(字节)', 'track.storage.min-free-bytes', '5368709120', '对象存储落本机磁盘时生效：存储目录所在分区剩余空间低于它就暂停接收回放和响应体（503）', SYSDATE, 0 FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM sys_param WHERE id = 900025 OR param_key = 'track.storage.min-free-bytes');

-- ====================================================================
-- section: track-journey-perm
-- ====================================================================
-- pg2dm: manual
-- 访问路径分析：sys:track-journey:list（达梦）。幂等。

INSERT INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, permission, sort, icon, is_public, create_time, is_deleted)
SELECT 1093000000000000019, p.id, '访问路径', '/track/journey', '/track/journey', 'C', 'sys:track-journey:list', 10, 'ri:route-line', 0, SYSDATE, 0
FROM sys_menu p
WHERE p.path = '/track' AND p.is_deleted = 0
  AND NOT EXISTS (SELECT 1 FROM sys_menu WHERE id = 1093000000000000019)
  AND NOT EXISTS (SELECT 1 FROM sys_menu WHERE permission = 'sys:track-journey:list' AND is_deleted = 0);

INSERT INTO sys_role_menu (id, role_id, menu_id, create_time, is_deleted)
SELECT (SELECT COALESCE(MAX(id), 1093000000000100000) FROM sys_role_menu
        WHERE id BETWEEN 1093000000000100000 AND 1093999999999999999)
       + ROWNUM, g.role_id, g.menu_id, SYSDATE, 0
FROM (
	SELECT rm.role_id, nm.id AS menu_id
	FROM sys_role_menu rm
	JOIN sys_menu m ON m.id = rm.menu_id AND m.is_deleted = 0
	JOIN sys_menu nm ON nm.permission = 'sys:track-journey:list' AND nm.is_deleted = 0
	WHERE rm.is_deleted = 0 AND m.permission = 'sys:track-overview:list'
) g
WHERE NOT EXISTS (SELECT 1 FROM sys_role_menu x
                  WHERE x.role_id = g.role_id AND x.menu_id = g.menu_id AND x.is_deleted = 0);

-- ====================================================================
-- section: rate-limit-and-holiday
-- ====================================================================
-- pg2dm: manual
-- 动态限流规则/触发日志 + 节假日与工作日日历表及菜单种子（达梦）。幂等。

CREATE TABLE sys_rate_limit (
	id             BIGINT PRIMARY KEY,
	rule_name      VARCHAR(64)  NOT NULL,
	rule_code      VARCHAR(64)  NOT NULL,
	path_pattern   VARCHAR(128) NOT NULL,
	http_method    VARCHAR(16)  DEFAULT 'ALL' NOT NULL,
	limit_type     VARCHAR(16)  DEFAULT 'IP' NOT NULL,
	limit_count    INT          NOT NULL,
	window_seconds INT          NOT NULL,
	status         INT          DEFAULT 1 NOT NULL,
	remark         VARCHAR(255),
	create_time    TIMESTAMP    DEFAULT SYSDATE,
	update_time    TIMESTAMP,
	is_deleted     INT          DEFAULT 0 NOT NULL
);
CREATE UNIQUE INDEX idx_sys_rate_limit_code ON sys_rate_limit (rule_code);
CREATE INDEX idx_sys_rate_limit_status ON sys_rate_limit (status, is_deleted);
COMMENT ON TABLE sys_rate_limit IS '动态限流规则（平台级）';

CREATE TABLE sys_rate_limit_log (
	id             BIGINT PRIMARY KEY,
	rule_id        BIGINT,
	rule_code      VARCHAR(64),
	rule_name      VARCHAR(64),
	request_path   VARCHAR(255),
	http_method    VARCHAR(16),
	limit_type     VARCHAR(16),
	limit_key      VARCHAR(128),
	client_ip      VARCHAR(64),
	user_id        BIGINT,
	tenant_id      VARCHAR(32),
	limit_count    INT,
	window_seconds INT,
	user_agent     VARCHAR(255),
	create_time    TIMESTAMP    DEFAULT SYSDATE,
	update_time    TIMESTAMP,
	is_deleted     INT          DEFAULT 0 NOT NULL
);
CREATE INDEX idx_sys_rate_limit_log_time ON sys_rate_limit_log (create_time DESC);
CREATE INDEX idx_sys_rate_limit_log_rule ON sys_rate_limit_log (rule_code);
COMMENT ON TABLE sys_rate_limit_log IS '动态限流触发日志（平台级）';

CREATE TABLE sys_holiday (
	id           BIGINT PRIMARY KEY,
	holiday_date DATE        NOT NULL,
	holiday_year INT         NOT NULL,
	holiday_name VARCHAR(64) NOT NULL,
	day_type     VARCHAR(16) NOT NULL,
	remark       VARCHAR(255),
	create_time  TIMESTAMP   DEFAULT SYSDATE,
	update_time  TIMESTAMP,
	is_deleted   INT         DEFAULT 0 NOT NULL
);
CREATE UNIQUE INDEX idx_sys_holiday_date ON sys_holiday (holiday_date);
CREATE INDEX idx_sys_holiday_year ON sys_holiday (holiday_year, is_deleted);
COMMENT ON TABLE sys_holiday IS '法定节假日与调休补班配置（平台级）';

-- 2026 年法定节假日与调休补班默认种子（达梦）
INSERT INTO sys_holiday (id, holiday_date, holiday_year, holiday_name, day_type, remark, create_time, is_deleted)
SELECT v.id, v.d, 2026, v.name, v.dtype, '内置法定节假日', SYSDATE, 0
FROM (
	SELECT 1240000000000002601 AS id, DATE '2026-01-01' AS d, '元旦' AS name, 'HOLIDAY' AS dtype FROM DUAL UNION ALL
	SELECT 1240000000000002602, DATE '2026-01-02', '元旦', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002603, DATE '2026-01-03', '元旦', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002604, DATE '2026-01-04', '元旦调休补班', 'WORKDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002605, DATE '2026-02-14', '春节调休补班', 'WORKDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002606, DATE '2026-02-15', '春节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002607, DATE '2026-02-16', '春节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002608, DATE '2026-02-17', '春节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002609, DATE '2026-02-18', '春节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002610, DATE '2026-02-19', '春节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002611, DATE '2026-02-20', '春节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002612, DATE '2026-02-21', '春节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002613, DATE '2026-02-22', '春节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002614, DATE '2026-02-23', '春节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002615, DATE '2026-02-28', '春节调休补班', 'WORKDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002616, DATE '2026-04-04', '清明节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002617, DATE '2026-04-05', '清明节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002618, DATE '2026-04-06', '清明节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002619, DATE '2026-05-01', '劳动节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002620, DATE '2026-05-02', '劳动节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002621, DATE '2026-05-03', '劳动节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002622, DATE '2026-05-04', '劳动节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002623, DATE '2026-05-05', '劳动节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002624, DATE '2026-05-09', '劳动节调休补班', 'WORKDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002625, DATE '2026-06-19', '端午节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002626, DATE '2026-06-20', '端午节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002627, DATE '2026-06-21', '端午节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002628, DATE '2026-09-20', '国庆节调休补班', 'WORKDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002629, DATE '2026-09-25', '中秋节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002630, DATE '2026-09-26', '中秋节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002631, DATE '2026-09-27', '中秋节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002632, DATE '2026-10-01', '国庆节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002633, DATE '2026-10-02', '国庆节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002634, DATE '2026-10-03', '国庆节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002635, DATE '2026-10-04', '国庆节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002636, DATE '2026-10-05', '国庆节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002637, DATE '2026-10-06', '国庆节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002638, DATE '2026-10-07', '国庆节', 'HOLIDAY' FROM DUAL UNION ALL
	SELECT 1240000000000002639, DATE '2026-10-10', '国庆节调休补班', 'WORKDAY' FROM DUAL
) v
WHERE NOT EXISTS (SELECT 1 FROM sys_holiday x WHERE x.holiday_date = v.d AND x.is_deleted = 0);

INSERT INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, permission, sort, icon, is_public, create_time, is_deleted)
SELECT 1200000000000000181, p.id, '限流规则', '/system/rate-limit', '/system/rate-limit', 'C', 'sys:rate-limit:list', 47, 'ri:speed-line', 0, SYSDATE, 0
FROM sys_menu p
WHERE p.path = '/system' AND p.is_deleted = 0
  AND NOT EXISTS (SELECT 1 FROM sys_menu WHERE path = '/system/rate-limit' AND is_deleted = 0);

INSERT INTO sys_menu (id, parent_id, menu_name, menu_type, permission, sort, create_time, is_deleted)
SELECT v.id, p.id, v.name, 'F', v.perm, v.sort, SYSDATE, 0
FROM (
	SELECT 1200000000000000182 AS id, '保存限流规则' AS name, 'sys:rate-limit:save' AS perm, 1 AS sort FROM DUAL UNION ALL
	SELECT 1200000000000000183, '启停限流规则', 'sys:rate-limit:edit', 2 FROM DUAL UNION ALL
	SELECT 1200000000000000184, '删除限流规则', 'sys:rate-limit:remove', 3 FROM DUAL
) v
JOIN sys_menu p ON p.path = '/system/rate-limit' AND p.is_deleted = 0
WHERE NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.permission = v.perm AND x.is_deleted = 0);

INSERT INTO sys_menu (id, parent_id, menu_name, path, component, menu_type, permission, sort, icon, is_public, create_time, is_deleted)
SELECT 1200000000000000185, p.id, '节假日', '/system/holiday', '/system/holiday', 'C', 'sys:holiday:list', 48, 'ri:calendar-line', 0, SYSDATE, 0
FROM sys_menu p
WHERE p.path = '/system' AND p.is_deleted = 0
  AND NOT EXISTS (SELECT 1 FROM sys_menu WHERE path = '/system/holiday' AND is_deleted = 0);

INSERT INTO sys_menu (id, parent_id, menu_name, menu_type, permission, sort, create_time, is_deleted)
SELECT v.id, p.id, v.name, 'F', v.perm, v.sort, SYSDATE, 0
FROM (
	SELECT 1200000000000000186 AS id, '保存节假日' AS name, 'sys:holiday:save' AS perm, 1 AS sort FROM DUAL UNION ALL
	SELECT 1200000000000000187, '删除节假日', 'sys:holiday:remove', 2 FROM DUAL
) v
JOIN sys_menu p ON p.path = '/system/holiday' AND p.is_deleted = 0
WHERE NOT EXISTS (SELECT 1 FROM sys_menu x WHERE x.permission = v.perm AND x.is_deleted = 0);

-- ====================================================================
-- section: sys-post-unique-index
-- ====================================================================
-- 岗位编码租户内唯一约束（达梦使用表达式唯一索引，仅约束未删除行）
CREATE UNIQUE INDEX uk_sys_post_tenant_code
    ON sys_post (CASE WHEN is_deleted = 0 THEN tenant_id END, CASE WHEN is_deleted = 0 THEN post_code END);

-- ====================================================================
-- section: log-time-and-operator-indexes
-- ====================================================================
-- 10 万级高流量日志表时间区间与操作人查询复合索引（达梦）
CREATE INDEX idx_oper_log_tenant_time
    ON sys_oper_log (tenant_id, is_deleted, create_time DESC);

CREATE INDEX idx_oper_log_tenant_operator
    ON sys_oper_log (tenant_id, is_deleted, operator, id DESC);

CREATE INDEX idx_login_log_tenant_time
    ON sys_login_log (tenant_id, is_deleted, login_time DESC);

-- ====================================================================
-- section: benchmark-composite-indexes
-- ====================================================================
-- 千万级生产压测高危表复合索引（达梦）
CREATE INDEX idx_notice_tenant_top_id
    ON sys_notice (tenant_id, is_deleted, is_top DESC, id DESC);

CREATE INDEX idx_notice_tenant_top_rel
    ON sys_notice (tenant_id, is_deleted, is_top DESC, release_time DESC, id DESC);

CREATE INDEX idx_dept_tenant_del_sort
    ON sys_dept (tenant_id, is_deleted, sort, id);

CREATE INDEX idx_post_tenant_del_sort
    ON sys_post (tenant_id, is_deleted, sort, id DESC);

CREATE INDEX idx_form_data_tenant_key_id
    ON sys_form_data (tenant_id, is_deleted, form_key, id DESC);

CREATE INDEX idx_error_log_tenant_status_id
    ON sys_error_log (tenant_id, is_deleted, status, id DESC);

CREATE INDEX idx_api_log_tenant_slow_id
    ON sys_api_log (tenant_id, is_deleted, slow, id DESC);

CREATE INDEX idx_api_log_tenant_time
    ON sys_api_log (tenant_id, is_deleted, create_time DESC);

-- ====================================================================
-- section: security-and-oss-enhancements
-- ====================================================================
-- 安全与 MFA 增强（达梦 DM8：盲索引查询索引与 sys_user_mfa 表；sys_user/sys_oss 列与 255 列宽已并入建表语句）
CREATE INDEX idx_user_tenant_id_card_hash
	ON sys_user (tenant_id, is_deleted, id_card_hash);
CREATE INDEX idx_user_tenant_phone_hash
	ON sys_user (tenant_id, is_deleted, phone_hash);

CREATE TABLE sys_user_mfa (
	id             BIGINT       PRIMARY KEY,
	user_id        BIGINT       NOT NULL,
	tenant_id      VARCHAR(32)  DEFAULT '000000' NOT NULL,
	mfa_type       VARCHAR(16)  DEFAULT 'totp' NOT NULL,
	secret         VARCHAR(512) NOT NULL,
	recovery_codes CLOB,
	enabled        SMALLINT     DEFAULT 0 NOT NULL,
	verified_time  TIMESTAMP,
	create_time    TIMESTAMP    DEFAULT CURRENT_TIMESTAMP NOT NULL,
	update_time    TIMESTAMP    DEFAULT CURRENT_TIMESTAMP NOT NULL,
	is_deleted     SMALLINT     DEFAULT 0 NOT NULL
);

CREATE INDEX idx_user_mfa_user_type
	ON sys_user_mfa (user_id, mfa_type, is_deleted);
CREATE INDEX idx_user_mfa_tenant_user
	ON sys_user_mfa (tenant_id, user_id, is_deleted);
