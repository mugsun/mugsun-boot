-- Mugsun 埋点库 Flyway 基线（MySQL 8.0+ / 8.4 非分区版，独立数据源，前缀 T）
-- 对应 db/track/migration/T1__baseline.sql 的 MySQL 8 完整等价表结构（共 17 张业务表）。
-- 采用 InnoDB + utf8mb4 + 复合索引替代 PG 分区表、部分索引与专用索引；软删除唯一约束采用 MySQL 8 函数唯一索引。

-- ====================================================================
-- 1. 接入应用（appKey / 采样 / 开关 / 保留期 / 回放 / 告警 / 接口 / 地理配置）
-- ====================================================================
CREATE TABLE IF NOT EXISTS track_app (
    id                      BIGINT        PRIMARY KEY COMMENT '雪花主键',
    app_key                 VARCHAR(32)   NOT NULL COMMENT '接入标识',
    app_name                VARCHAR(64)   NOT NULL COMMENT '应用显示名',
    platform                VARCHAR(16)   NOT NULL DEFAULT 'web' COMMENT '平台：web/android/ios',
    tenant_id               VARCHAR(12)   COMMENT '归属租户',
    sample_rate             INT           NOT NULL DEFAULT 100 COMMENT '事件采样率 %',
    enabled                 INT           NOT NULL DEFAULT 1 COMMENT '总开关（0=拒收）',
    mask_selectors          VARCHAR(1024) COMMENT '前端屏蔽选择器，逗号分隔',
    retention_days          INT           NOT NULL DEFAULT 90 COMMENT '明细保留天数',
    replay_enabled          INT           NOT NULL DEFAULT 0 COMMENT '会话回放开关',
    replay_sample_rate      INT           NOT NULL DEFAULT 10 COMMENT '回放会话采样率 %',
    replay_retention_days   INT           NOT NULL DEFAULT 14 COMMENT '回放保留天数',
    alert_enabled           INT           NOT NULL DEFAULT 0 COMMENT '错误告警开关',
    alert_threshold         INT           NOT NULL DEFAULT 10 COMMENT '同指纹告警频次阈值（次/10 分钟窗）',
    api_monitor_enabled     INT           NOT NULL DEFAULT 0 COMMENT '接口元数据采集开关',
    api_body_enabled        INT           NOT NULL DEFAULT 0 COMMENT '接口响应体采集开关',
    api_body_mask_enabled   INT           NOT NULL DEFAULT 0 COMMENT '响应体业务字段脱敏开关',
    api_body_retention_days INT           NOT NULL DEFAULT 7 COMMENT '响应体保留天数',
    geo_enabled             INT           NOT NULL DEFAULT 0 COMMENT '精确位置采集开关',
    remark                  VARCHAR(255)  COMMENT '备注',
    create_time             DATETIME      COMMENT '创建时间',
    update_time             DATETIME      COMMENT '更新时间',
    is_deleted              INT           NOT NULL DEFAULT 0 COMMENT '逻辑删除（0 正常 / 1 删除）'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='埋点接入应用配置';

CREATE UNIQUE INDEX uk_track_app_key ON track_app ((CASE WHEN is_deleted = 0 THEN app_key END));
CREATE INDEX idx_track_app_tenant ON track_app (tenant_id, is_deleted);

-- ====================================================================
-- 2. 事件流水（MySQL 8 非分区表；复合索引覆盖按应用/租户/事件/用户/会话/时间线查询）
-- ====================================================================
CREATE TABLE IF NOT EXISTS track_event (
    id                BIGINT        PRIMARY KEY COMMENT '雪花主键',
    event_id          VARCHAR(36)   NOT NULL COMMENT '客户端 UUID 幂等键',
    app_key           VARCHAR(32)   NOT NULL COMMENT '接入应用标识',
    event_name        VARCHAR(64)   NOT NULL COMMENT '事件名',
    client_ts         DATETIME(6)   NOT NULL COMMENT '客户端原始时间',
    ts                DATETIME(6)   NOT NULL COMMENT '校时修正后发生时间',
    received_at       DATETIME(6)   NOT NULL COMMENT '服务端接收时间',
    clock_skewed      INT           NOT NULL DEFAULT 0 COMMENT '1=发生校时修正',
    distinct_id       VARCHAR(64)   NOT NULL COMMENT '匿名 ID',
    user_id           BIGINT        COMMENT '服务端裁定的登录用户',
    session_id        VARCHAR(36)   NOT NULL COMMENT '会话 ID',
    tenant_id         VARCHAR(12)   NOT NULL COMMENT '归属租户',
    url_path          VARCHAR(512)  COMMENT '原始路径',
    route_path        VARCHAR(255)  COMMENT '路由模板',
    page_title        VARCHAR(255)  COMMENT '页面标题',
    referrer_domain   VARCHAR(255)  COMMENT '来源域名',
    utm_source        VARCHAR(255)  COMMENT 'UTM 来源',
    utm_medium        VARCHAR(255)  COMMENT 'UTM 媒介',
    utm_campaign      VARCHAR(255)  COMMENT 'UTM 活动',
    browser           VARCHAR(32)   COMMENT '浏览器',
    os                VARCHAR(32)   COMMENT '操作系统',
    device            VARCHAR(16)   COMMENT '设备类型',
    ip                VARCHAR(64)   COMMENT '客户端 IP',
    ip_region         VARCHAR(64)   COMMENT 'IP 归属地',
    duration_ms       INT           COMMENT '时长（毫秒）',
    error_fingerprint VARCHAR(64)   COMMENT '错误指纹',
    geo_lon           DECIMAL(9, 4) COMMENT 'WGS84 经度',
    geo_lat           DECIMAL(9, 4) COMMENT 'WGS84 纬度',
    props             JSON          COMMENT '长尾自定义属性',
    create_time       DATETIME(6)   DEFAULT CURRENT_TIMESTAMP(6) COMMENT '落库时间',
    UNIQUE KEY uk_track_event_id_received (event_id, received_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='埋点事件流水（MySQL 非分区表）';

CREATE INDEX idx_event_query ON track_event (app_key, event_name, received_at);
CREATE INDEX idx_event_app_received ON track_event (app_key, received_at);
CREATE INDEX idx_event_tenant_received ON track_event (tenant_id, received_at);
CREATE INDEX idx_event_user_timeline ON track_event (app_key, user_id, received_at);
CREATE INDEX idx_event_distinct_timeline ON track_event (app_key, distinct_id, received_at);
CREATE INDEX idx_event_session ON track_event (app_key, session_id, received_at);
CREATE INDEX idx_event_geo ON track_event (app_key, geo_lon, received_at);
CREATE INDEX idx_event_user_ts_timeline ON track_event (app_key, user_id, ts, id);
CREATE INDEX idx_event_distinct_ts_timeline ON track_event (app_key, distinct_id, ts, id);

-- ====================================================================
-- 3. 跨接收窗去重登记表
-- ====================================================================
CREATE TABLE IF NOT EXISTS track_event_dedup (
    id          BIGINT      PRIMARY KEY COMMENT '雪花主键',
    app_key     VARCHAR(32) NOT NULL COMMENT '接入应用标识',
    event_id    VARCHAR(64) NOT NULL COMMENT '事件幂等键',
    tenant_id   VARCHAR(12) NOT NULL COMMENT '归属租户',
    received_at DATETIME(6) NOT NULL COMMENT '服务端接收时间',
    create_time DATETIME    COMMENT '创建时间',
    update_time DATETIME    COMMENT '更新时间',
    is_deleted  INT         NOT NULL DEFAULT 0 COMMENT '逻辑删除'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='埋点事件跨接收窗去重登记';

CREATE UNIQUE INDEX uk_track_event_dedup ON track_event_dedup (
    (CASE WHEN is_deleted = 0 THEN app_key END),
    (CASE WHEN is_deleted = 0 THEN event_id END)
);
CREATE INDEX idx_track_event_dedup_received ON track_event_dedup (received_at);
CREATE INDEX idx_track_event_dedup_tenant ON track_event_dedup (tenant_id, received_at);

-- ====================================================================
-- 4. 会话物化表
-- ====================================================================
CREATE TABLE IF NOT EXISTS track_session (
    id              BIGINT       PRIMARY KEY COMMENT '雪花主键',
    session_id      VARCHAR(36)  NOT NULL COMMENT '会话 ID',
    app_key         VARCHAR(32)  NOT NULL COMMENT '接入应用标识',
    tenant_id       VARCHAR(12)  COMMENT '归属租户',
    distinct_id     VARCHAR(64)  NOT NULL COMMENT '匿名 ID',
    user_id         BIGINT       COMMENT '登录用户',
    start_time      DATETIME     NOT NULL COMMENT '会话开始时间',
    end_time        DATETIME     NOT NULL COMMENT '会话末事件时间',
    duration_ms     INT          NOT NULL DEFAULT 0 COMMENT '会话时长（毫秒）',
    pageviews       INT          NOT NULL DEFAULT 0 COMMENT '页面浏览数',
    event_count     INT          NOT NULL DEFAULT 0 COMMENT '事件数',
    is_bounce       INT          NOT NULL DEFAULT 0 COMMENT '1=单 PV 跳出会话',
    entry_path      VARCHAR(512) COMMENT '入口路径',
    exit_path       VARCHAR(512) COMMENT '出口路径',
    referrer_domain VARCHAR(255) COMMENT '来源域名',
    utm_source      VARCHAR(255) COMMENT 'UTM 来源',
    browser         VARCHAR(32)  COMMENT '浏览器',
    os              VARCHAR(32)  COMMENT '操作系统',
    device          VARCHAR(16)  COMMENT '设备类型',
    ip_region       VARCHAR(64)  COMMENT 'IP 归属地',
    has_error       INT          NOT NULL DEFAULT 0 COMMENT '1=会话内发生过错误',
    has_replay      INT          NOT NULL DEFAULT 0 COMMENT '1=有回放数据',
    settled         INT          NOT NULL DEFAULT 0 COMMENT '1=会话已结算定稿',
    create_time     DATETIME     COMMENT '创建时间',
    update_time     DATETIME     COMMENT '更新时间',
    is_deleted      INT          NOT NULL DEFAULT 0 COMMENT '逻辑删除'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='会话物化表';

CREATE UNIQUE INDEX uk_track_session_sid ON track_session ((CASE WHEN is_deleted = 0 THEN session_id END));
CREATE INDEX idx_session_query ON track_session (app_key, start_time);
CREATE INDEX idx_session_tenant_start ON track_session (tenant_id, start_time);
CREATE INDEX idx_session_settle ON track_session (settled, is_deleted, end_time);

-- ====================================================================
-- 5. Rollup 窄表与游标（5m / day / vitals / cursor）
-- ====================================================================
CREATE TABLE IF NOT EXISTS track_stats_5m (
    id            BIGINT       PRIMARY KEY COMMENT '雪花主键',
    app_key       VARCHAR(32)  NOT NULL COMMENT '接入应用标识',
    bucket_time   DATETIME     NOT NULL COMMENT '5 分钟窗口起点',
    dim_type      VARCHAR(16)  NOT NULL COMMENT '维度类型：event/page/referrer/device',
    dim_key       VARCHAR(255) NOT NULL COMMENT '维度值',
    tenant_id     VARCHAR(12)  COMMENT '归属租户',
    pv            BIGINT       NOT NULL DEFAULT 0 COMMENT '页面浏览数',
    event_count   BIGINT       NOT NULL DEFAULT 0 COMMENT '事件数',
    session_count BIGINT       NOT NULL DEFAULT 0 COMMENT '窗口内活跃会话',
    duration_sum  BIGINT       NOT NULL DEFAULT 0 COMMENT '时长合计（毫秒）',
    create_time   DATETIME     COMMENT '创建时间',
    is_deleted    INT          NOT NULL DEFAULT 0 COMMENT '逻辑删除'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='5 分钟窗口聚合';

CREATE UNIQUE INDEX uk_stats_5m ON track_stats_5m (app_key, dim_type, dim_key, bucket_time);
CREATE INDEX idx_stats_5m_tenant ON track_stats_5m (tenant_id, bucket_time);

CREATE TABLE IF NOT EXISTS track_stats_day (
    id            BIGINT       PRIMARY KEY COMMENT '雪花主键',
    app_key       VARCHAR(32)  NOT NULL COMMENT '接入应用标识',
    stat_date     DATE         NOT NULL COMMENT '统计日',
    dim_type      VARCHAR(16)  NOT NULL COMMENT '维度类型：overview/event/page/referrer/device',
    dim_key       VARCHAR(255) NOT NULL COMMENT '维度值',
    tenant_id     VARCHAR(12)  COMMENT '归属租户',
    pv            BIGINT       NOT NULL DEFAULT 0 COMMENT '页面浏览数',
    uv            BIGINT       NOT NULL DEFAULT 0 COMMENT '独立访客',
    session_count BIGINT       NOT NULL DEFAULT 0 COMMENT '会话数',
    bounce_count  BIGINT       NOT NULL DEFAULT 0 COMMENT '跳出会话数',
    duration_sum  BIGINT       NOT NULL DEFAULT 0 COMMENT '时长合计（毫秒）',
    event_count   BIGINT       NOT NULL DEFAULT 0 COMMENT '事件数',
    create_time   DATETIME     COMMENT '创建时间',
    update_time   DATETIME     COMMENT '更新时间',
    is_deleted    INT          NOT NULL DEFAULT 0 COMMENT '逻辑删除'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='天级聚合';

CREATE UNIQUE INDEX uk_stats_day ON track_stats_day (app_key, dim_type, dim_key, stat_date);
CREATE INDEX idx_stats_day_tenant ON track_stats_day (tenant_id, stat_date);

CREATE TABLE IF NOT EXISTS track_stats_vitals (
    id          BIGINT       PRIMARY KEY COMMENT '雪花主键',
    app_key     VARCHAR(32)  NOT NULL COMMENT '接入应用标识',
    stat_date   DATE         NOT NULL COMMENT '统计日',
    metric      VARCHAR(16)  NOT NULL COMMENT '指标：lcp/inp/cls/fcp/ttfb',
    url_path    VARCHAR(512) COMMENT '路由模板路径',
    bucket      INT          NOT NULL COMMENT '直方图桶序号',
    cnt         BIGINT       NOT NULL DEFAULT 0 COMMENT '桶计数',
    tenant_id   VARCHAR(12)  COMMENT '归属租户',
    create_time DATETIME     COMMENT '创建时间',
    update_time DATETIME     COMMENT '更新时间'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='Web Vitals 分位直方图预聚合';

CREATE UNIQUE INDEX uk_stats_vitals ON track_stats_vitals (app_key, stat_date, metric, url_path, bucket);
CREATE INDEX idx_stats_vitals_tenant ON track_stats_vitals (tenant_id, stat_date);

CREATE TABLE IF NOT EXISTS track_rollup_cursor (
    id          BIGINT      PRIMARY KEY COMMENT '雪花主键',
    job_key     VARCHAR(32) NOT NULL COMMENT '任务键',
    app_key     VARCHAR(32) NOT NULL COMMENT '接入应用标识',
    last_bucket DATETIME    NOT NULL COMMENT '已聚合到的窗口（含）',
    create_time DATETIME    COMMENT '创建时间',
    update_time DATETIME    COMMENT '更新时间'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='rollup 游标';

CREATE UNIQUE INDEX uk_rollup_cursor ON track_rollup_cursor (job_key, app_key);

-- ====================================================================
-- 6. 身份映射 / 事件定义 / 会话回放 / EAV 属性
-- ====================================================================
CREATE TABLE IF NOT EXISTS track_identity (
    id              BIGINT      PRIMARY KEY COMMENT '雪花主键',
    app_key         VARCHAR(32) NOT NULL COMMENT '接入应用标识',
    distinct_id     VARCHAR(64) NOT NULL COMMENT '匿名 ID',
    user_id         BIGINT      NOT NULL COMMENT '登录用户',
    tenant_id       VARCHAR(12) NOT NULL COMMENT '归属租户',
    first_bind_time DATETIME    NOT NULL COMMENT '首次绑定时间',
    last_seen_time  DATETIME    COMMENT '最近出现时间',
    create_time     DATETIME    COMMENT '创建时间',
    update_time     DATETIME    COMMENT '更新时间',
    is_deleted      INT         NOT NULL DEFAULT 0 COMMENT '逻辑删除'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='匿名与登录身份映射';

CREATE UNIQUE INDEX uk_identity ON track_identity (
    (CASE WHEN is_deleted = 0 THEN app_key END),
    (CASE WHEN is_deleted = 0 THEN distinct_id END)
);
CREATE INDEX idx_identity_user ON track_identity (app_key, user_id);
CREATE INDEX idx_identity_tenant ON track_identity (tenant_id, app_key);

CREATE TABLE IF NOT EXISTS track_event_def (
    id              BIGINT       PRIMARY KEY COMMENT '雪花主键',
    app_key         VARCHAR(32)  NOT NULL COMMENT '接入应用标识',
    event_name      VARCHAR(64)  NOT NULL COMMENT '事件名',
    display_name    VARCHAR(64)  COMMENT '显示名',
    description     VARCHAR(255) COMMENT '事件说明',
    status          INT          NOT NULL DEFAULT 1 COMMENT '状态：1 启用 / 0 停用',
    owner           VARCHAR(64)  COMMENT '负责人',
    first_seen_time DATETIME     COMMENT '首次采集时间',
    last_seen_time  DATETIME     COMMENT '最近采集时间',
    tenant_id       VARCHAR(12)  COMMENT '归属租户',
    create_time     DATETIME     COMMENT '创建时间',
    update_time     DATETIME     COMMENT '更新时间',
    is_deleted      INT          NOT NULL DEFAULT 0 COMMENT '逻辑删除'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='事件元数据治理';

CREATE UNIQUE INDEX uk_event_def ON track_event_def (
    (CASE WHEN is_deleted = 0 THEN app_key END),
    (CASE WHEN is_deleted = 0 THEN event_name END)
);
CREATE INDEX idx_event_def_tenant ON track_event_def (tenant_id, app_key);

CREATE TABLE IF NOT EXISTS track_replay (
    id                BIGINT       PRIMARY KEY COMMENT '雪花主键',
    session_id        VARCHAR(36)  NOT NULL COMMENT '会话 ID',
    app_key           VARCHAR(32)  NOT NULL COMMENT '接入应用标识',
    tenant_id         VARCHAR(12)  COMMENT '归属租户',
    distinct_id       VARCHAR(64)  NOT NULL COMMENT '匿名 ID',
    user_id           BIGINT       COMMENT '登录用户',
    start_time        DATETIME     NOT NULL COMMENT '会话开始时间',
    duration_ms       INT          NOT NULL DEFAULT 0 COMMENT '回放时长（毫秒）',
    page_count        INT          NOT NULL DEFAULT 0 COMMENT '页面数',
    rrweb_events      INT          NOT NULL DEFAULT 0 COMMENT 'rrweb 事件条数',
    size_bytes        BIGINT       NOT NULL DEFAULT 0 COMMENT '压缩后体积（字节）',
    has_error         INT          NOT NULL DEFAULT 0 COMMENT '1=会话内发生过错误',
    entry_path        VARCHAR(512) COMMENT '入口路径',
    storage_key       VARCHAR(255) COMMENT '对象存储首块对象键',
    last_seq          INT          NOT NULL DEFAULT -1 COMMENT '已持久化最大块序号',
    storage_platform  VARCHAR(64)  COMMENT '写入时的对象存储平台名',
    storage_base_path VARCHAR(255) COMMENT '写入时存储平台 basePath',
    first_event_ts    BIGINT       COMMENT '首个 rrweb 事件时间戳（epoch 毫秒）',
    last_event_ts     BIGINT       COMMENT '末个 rrweb 事件时间戳（epoch 毫秒）',
    create_time       DATETIME     COMMENT '创建时间',
    update_time       DATETIME     COMMENT '更新时间',
    is_deleted        INT          NOT NULL DEFAULT 0 COMMENT '逻辑删除'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='会话回放元数据';

CREATE UNIQUE INDEX uk_replay_session ON track_replay ((CASE WHEN is_deleted = 0 THEN session_id END));
CREATE INDEX idx_replay_query ON track_replay (app_key, start_time);
CREATE INDEX idx_replay_tenant ON track_replay (tenant_id, start_time);

CREATE TABLE IF NOT EXISTS track_event_data (
    id          BIGINT          PRIMARY KEY COMMENT '雪花主键',
    event_id    VARCHAR(36)     NOT NULL COMMENT '关联事件 event_id',
    app_key     VARCHAR(32)     NOT NULL COMMENT '接入应用标识',
    received_at DATETIME(6)     NOT NULL COMMENT '服务端接收时间',
    prop_key    VARCHAR(64)     NOT NULL COMMENT '属性键',
    str_value   VARCHAR(512)    COMMENT '字符串值',
    num_value   DECIMAL(30, 8)  COMMENT '数值值',
    tenant_id   VARCHAR(12)     NOT NULL COMMENT '归属租户'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='长尾自定义属性 EAV（MySQL 非分区表）';

CREATE INDEX idx_event_data_key ON track_event_data (app_key, prop_key, received_at);
CREATE INDEX idx_event_data_app_received ON track_event_data (app_key, received_at);
CREATE INDEX idx_event_data_tenant_received ON track_event_data (tenant_id, received_at);

-- ====================================================================
-- 7. Sourcemap / 可视化圈选 / UV 回填备份 / 错误问题单
-- ====================================================================
CREATE TABLE IF NOT EXISTS track_sourcemap (
    id                BIGINT       PRIMARY KEY COMMENT '雪花主键',
    app_key           VARCHAR(32)  NOT NULL COMMENT '接入应用标识',
    app_release         VARCHAR(128) NOT NULL COMMENT '发布版本号',
    filename          VARCHAR(255) NOT NULL COMMENT '原始 .map 文件名',
    storage_key       VARCHAR(512) NOT NULL COMMENT '对象存储完整对象键',
    storage_platform  VARCHAR(64)  NOT NULL COMMENT '写入时的对象存储平台名',
    storage_base_path VARCHAR(255) NOT NULL DEFAULT '' COMMENT '写入时存储平台 basePath',
    size_bytes        BIGINT       NOT NULL COMMENT '文件大小（字节）',
    tenant_id         VARCHAR(12)  COMMENT '归属租户',
    create_by         BIGINT       COMMENT '上传操作人用户 id',
    create_time       DATETIME     COMMENT '创建时间',
    update_time       DATETIME     COMMENT '更新时间',
    is_deleted        INT          NOT NULL DEFAULT 0 COMMENT '逻辑删除'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='sourcemap 元数据';

CREATE UNIQUE INDEX uk_track_sourcemap ON track_sourcemap (
    (CASE WHEN is_deleted = 0 THEN app_key END),
    (CASE WHEN is_deleted = 0 THEN app_release END),
    (CASE WHEN is_deleted = 0 THEN filename END)
);
CREATE INDEX idx_track_sourcemap_tenant ON track_sourcemap (tenant_id, app_key);

CREATE TABLE IF NOT EXISTS track_visual_rule (
    id          BIGINT       PRIMARY KEY COMMENT '雪花主键',
    app_key     VARCHAR(32)  NOT NULL COMMENT '接入应用标识',
    event_name  VARCHAR(64)  NOT NULL COMMENT '自定义事件名',
    selector    VARCHAR(512) NOT NULL COMMENT 'CSS 选择器',
    route_path  VARCHAR(255) COMMENT '路由模板限定',
    match_text  VARCHAR(128) COMMENT '元素文本包含匹配',
    status      INT          NOT NULL DEFAULT 1 COMMENT '1 启用 / 0 停用',
    source      VARCHAR(16)  NOT NULL DEFAULT 'visual' COMMENT '规则来源',
    tenant_id   VARCHAR(12)  COMMENT '归属租户',
    remark      VARCHAR(255) COMMENT '备注',
    create_time DATETIME     COMMENT '创建时间',
    update_time DATETIME     COMMENT '更新时间',
    create_by   BIGINT       COMMENT '创建人',
    update_by   BIGINT       COMMENT '更新人',
    is_deleted  INT          NOT NULL DEFAULT 0 COMMENT '逻辑删除'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='圈选式可视化埋点规则';

CREATE UNIQUE INDEX uk_visual_rule ON track_visual_rule (
    (CASE WHEN is_deleted = 0 THEN SHA2(CONCAT_WS('|', app_key, event_name, selector, COALESCE(route_path, ''), COALESCE(match_text, '')), 256) END)
);
CREATE INDEX idx_visual_rule_app ON track_visual_rule (app_key, status, is_deleted);
CREATE INDEX idx_visual_rule_tenant ON track_visual_rule (tenant_id, app_key);

CREATE TABLE IF NOT EXISTS track_stats_day_uv_backup (
    id           BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '自增主键',
    run_id       VARCHAR(40)  NOT NULL COMMENT '回填批次标识',
    stats_day_id BIGINT       NOT NULL COMMENT 'track_stats_day.id',
    app_key      VARCHAR(32)  NOT NULL COMMENT '接入应用标识',
    stat_date    DATE         NOT NULL COMMENT '统计日',
    dim_type     VARCHAR(16)  NOT NULL COMMENT '维度类型',
    dim_key      VARCHAR(255) NOT NULL COMMENT '维度值',
    old_uv       BIGINT       NOT NULL COMMENT '回填前 UV',
    new_uv       BIGINT       NOT NULL COMMENT '回填后 UV',
    backup_time  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '备份时间'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='track_stats_day UV 回填备份';

CREATE INDEX idx_uv_backup_run ON track_stats_day_uv_backup (run_id);
CREATE INDEX idx_uv_backup_day ON track_stats_day_uv_backup (app_key, stat_date);

CREATE TABLE IF NOT EXISTS track_error_issue (
    id                 BIGINT        PRIMARY KEY COMMENT '雪花主键',
    app_key            VARCHAR(32)   NOT NULL COMMENT '接入应用标识',
    fingerprint        VARCHAR(64)   NOT NULL COMMENT '错误指纹',
    title              VARCHAR(512)  COMMENT '最近错误标题',
    status             VARCHAR(16)   NOT NULL DEFAULT 'OPEN' COMMENT 'OPEN / ASSIGNED / RESOLVED',
    assignee_id        BIGINT        COMMENT '指派人用户 id',
    first_release      VARCHAR(128)  COMMENT '首次出现版本',
    last_release       VARCHAR(128)  COMMENT '最近出现版本',
    first_seen_at      DATETIME      NOT NULL COMMENT '首次出现时间',
    last_seen_at       DATETIME      NOT NULL COMMENT '最近出现时间',
    resolved_at        DATETIME      COMMENT '解决时间',
    event_count        BIGINT        NOT NULL DEFAULT 1 COMMENT '错误事件数',
    session_count      BIGINT        NOT NULL DEFAULT 1 COMMENT '影响会话数',
    user_count         BIGINT        NOT NULL DEFAULT 0 COMMENT '影响用户数',
    regressed          INT           NOT NULL DEFAULT 0 COMMENT '1=曾解决后复发',
    latest_session_id  VARCHAR(36)   COMMENT '最近会话 ID',
    latest_user_id     BIGINT        COMMENT '最近登录用户 ID',
    latest_distinct_id VARCHAR(64)   COMMENT '最近访客 ID',
    latest_event_id    VARCHAR(36)   COMMENT '最近事件 ID',
    latest_url_path    VARCHAR(512)  COMMENT '最近页面路径',
    latest_route_path  VARCHAR(255)  COMMENT '最近路由模板',
    latest_stack       VARCHAR(4096) COMMENT '最近错误堆栈',
    releases           LONGTEXT      NOT NULL DEFAULT ('[]') COMMENT '见过的 release 列表 JSON',
    tenant_id          VARCHAR(12)   NOT NULL COMMENT '归属租户',
    create_time        DATETIME      COMMENT '创建时间',
    update_time        DATETIME      COMMENT '更新时间',
    is_deleted         INT           NOT NULL DEFAULT 0 COMMENT '逻辑删除'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='错误问题单';

CREATE UNIQUE INDEX uk_track_error_issue ON track_error_issue (
    (CASE WHEN is_deleted = 0 THEN app_key END),
    (CASE WHEN is_deleted = 0 THEN fingerprint END)
);
CREATE INDEX idx_track_error_issue_app_status ON track_error_issue (app_key, status, last_seen_at DESC, is_deleted);
CREATE INDEX idx_track_error_issue_assignee ON track_error_issue (assignee_id, status, is_deleted);
CREATE INDEX idx_track_error_issue_tenant ON track_error_issue (tenant_id, last_seen_at DESC, is_deleted);

CREATE TABLE IF NOT EXISTS track_error_issue_member (
    id          BIGINT       PRIMARY KEY COMMENT '雪花主键',
    issue_id    BIGINT       NOT NULL COMMENT '问题单 ID',
    kind        VARCHAR(1)   NOT NULL COMMENT 's=会话 / u=访客',
    member_id   VARCHAR(128) NOT NULL COMMENT '成员标识',
    tenant_id   VARCHAR(12)  NOT NULL COMMENT '归属租户',
    create_time DATETIME     COMMENT '创建时间',
    update_time DATETIME     COMMENT '更新时间',
    is_deleted  INT          NOT NULL DEFAULT 0 COMMENT '逻辑删除'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='错误问题单去重成员集';

CREATE UNIQUE INDEX uk_track_error_issue_member ON track_error_issue_member (
    (CASE WHEN is_deleted = 0 THEN issue_id END),
    (CASE WHEN is_deleted = 0 THEN kind END),
    (CASE WHEN is_deleted = 0 THEN member_id END)
);
CREATE INDEX idx_track_error_issue_member_tenant ON track_error_issue_member (tenant_id, issue_id);

-- ====================================================================
-- 8. 默认应用种子：mugsun-pc 自监控（关闭回放，采样率 10）
-- ====================================================================
INSERT IGNORE INTO track_app (
    id, app_key, app_name, platform, tenant_id, sample_rate, enabled,
    retention_days, replay_enabled, replay_sample_rate, replay_retention_days, remark,
    create_time, update_time, is_deleted
) VALUES (
    1899000000000000001, 'ak_000000000000000000000001', 'mugsun-pc 自监控', 'web', '000000', 100, 1,
    90, 0, 10, 14, '默认应用种子：mugsun-pc 自埋点（开发联调固定 app_key，生产环境请新建应用并改用下发配置）',
    NOW(), NOW(), 0
);
