package com.mugsun.boot.common.constant;

/**
 * 埋点（G99）常量：独立数据源 / 权限码 / sys_param 键 / Redis 键 / 截断长度 / 摄入与调度参数。
 * 全部埋点读写经 {@code @TrackDS} 切面路由到 {@link #DS_KEY} 数据源。
 */
public interface TrackConstants {

	String DS_KEY = "track";
	String FLYWAY_LOCATIONS = "classpath:db/track/migration";
	String FLYWAY_LOCATIONS_MYSQL = "classpath:db/track/migration-mysql";
	String FLYWAY_SQL_PREFIX = "T";

	// 权限码
	String PERM_OVERVIEW_LIST = "sys:track-overview:list";
	String PERM_EVENT_LIST = "sys:track-event:list";
	String PERM_PERF_LIST = "sys:track-perf:list";
	String PERM_ERROR_LIST = "sys:track-error:list";
	String PERM_ERROR_ISSUE_EDIT = "sys:track-error-issue:edit";
	String PERM_APP_LIST = "sys:track-app:list";
	String PERM_APP_ADD = "sys:track-app:add";
	String PERM_APP_EDIT = "sys:track-app:edit";
	String PERM_REPLAY_LIST = "sys:track-replay:list";
	/** 最高敏感，查看必留痕审计 */
	String PERM_REPLAY_VIEW = "sys:track-replay:view";

	// sys_param 键与兜底默认值
	String PARAM_RATE_LIMIT = "track.collect.rate-limit";
	String PARAM_BATCH_MAX = "track.collect.batch-max";
	String PARAM_RETENTION_DAYS = "track.retention-days";
	int DEFAULT_RATE_LIMIT = 600;
	int DEFAULT_BATCH_MAX = 100;
	int DEFAULT_RETENTION_DAYS = 90;

	// Redis 键前缀与 TTL
	String REDIS_PREFIX = "mugsun:track:";
	String IDEMPOTENT_KEY_PREFIX = REDIS_PREFIX + "evt:";
	/** 25h，覆盖离线补发窗口 */
	long IDEMPOTENT_TTL_SECONDS = 90000L;
	String STREAM_KEY_PREFIX = REDIS_PREFIX + "stream:";
	int STREAM_MAX_LEN = 1000;
	String ONLINE_KEY_PREFIX = REDIS_PREFIX + "online:";
	long ONLINE_WINDOW_MS = 300000L;

	// 字段与载荷截断上限
	int PROPS_KEY_MAX_LEN = 64;
	int PROPS_VALUE_MAX_LEN = 1024;
	/** 顶层 props.stack 截断长度，与 SDK error 插件一致 */
	int PROPS_STACK_MAX_LEN = 4096;
	int PROPS_TOTAL_MAX_BYTES = 16384;
	int PROPS_MAX_DEPTH = 3;
	int EVENT_NAME_MAX_LEN = 64;
	int APP_KEY_MAX_LEN = 32;
	int URL_MAX_LEN = 512;
	int PAGE_TITLE_MAX_LEN = 255;

	int COLLECT_PAYLOAD_MAX_BYTES = 2097152;
	int CONSUME_BATCH_SIZE = 200;
	long CONSUME_BATCH_WINDOW_MS = 500L;
	/** 满则丢新 + 计数告警，宁可丢事件不拖垮 DB */
	int CONSUME_QUEUE_CAPACITY = 10000;
	int CONSUME_MAX_RETRY = 5;
	/** 独立消费虚拟线程执行器，不挂 TenantTaskDecorator */
	int CONSUME_THREAD_COUNT = 2;
	long CONSUME_RETRY_BACKOFF_BASE_MS = 1000L;
	long CONSUME_RETRY_BACKOFF_MAX_MS = 30000L;

	String RATE_LIMIT_KEY_PREFIX = REDIS_PREFIX + "rl:";
	long RATE_LIMIT_EXPIRE_SECONDS = 70L;
	String RATE_LIMIT_MINUTE_PATTERN = "yyyyMMddHHmm";
	/** 多副本各自缓存、无广播，生效最坏延迟 = TTL */
	long APP_CACHE_TTL_MS = 30000L;

	/** |client_ts − received_at| 超 24h 则 ts := received_at 且 clock_skewed=1 */
	long CLOCK_SKEW_THRESHOLD_MS = 86400000L;
	/** 晚于 received_at + 7 天视为荒谬时间，丢弃并计数 */
	long CLIENT_TS_MAX_FUTURE_MS = 604800000L;
	/** 2020-01-01T00:00:00Z epoch 毫秒，早于此视为荒谬时间 */
	long CLIENT_TS_MIN_EPOCH_MS = 1577836800000L;

	int DISTINCT_ID_MAX_LEN = 64;
	int SESSION_ID_MAX_LEN = 36;
	int EVENT_ID_MAX_LEN = 36;
	int DIM_MAX_LEN = 255;
	int DEVICE_MAX_LEN = 16;
	int BROWSER_OS_MAX_LEN = 32;
	int ERROR_FINGERPRINT_MAX_LEN = 64;

	String EVENT_PAGEVIEW = "$pageview";
	String EVENT_ERROR = "$error";
	String EVENT_SESSION_END = "$session_end";
	String EVENT_IDENTIFY = "$identify";

	/** 不在清单内的 $ 前缀保留事件一律拒收，防伪造污染统计 */
	java.util.Set<String> PREDEFINED_EVENTS = java.util.Set.of(
		EVENT_PAGEVIEW, "$pageleave", "$click", "$exposure", "$web_vitals",
		EVENT_ERROR, "$session_start", EVENT_SESSION_END, EVENT_IDENTIFY);
	java.util.regex.Pattern CUSTOM_EVENT_NAME = java.util.regex.Pattern.compile("^[A-Za-z][A-Za-z0-9_]{0,63}$");

	String PLATFORM_WEB = "web";
	String DEVICE_DESKTOP = "desktop";
	String DEVICE_MOBILE = "mobile";
	String DEVICE_TABLET = "tablet";

	String FIELD_APP_KEY = "app_key";
	String FIELD_EVENTS = "events";
	String FIELD_EVENT_ID = "event_id";
	String FIELD_EVENT_NAME = "event";
	String FIELD_TS = "ts";
	String FIELD_DISTINCT_ID = "distinct_id";

	/**
	 * UV 统一口径（表别名固定 e）：按设备级 distinct_id 去重，不用登录 user_id 归并；
	 * 漏斗/留存的行为主体 actor 另按 identity 归并。
	 */
	String UV_EXPR = "count(DISTINCT e.distinct_id)";
	String FIELD_SESSION_ID = "session_id";
	String FIELD_PROPS = "props";
	String FIELD_SDK = "sdk";
	String FIELD_PLATFORM = "platform";
	/** 客户端上报的登录用户不可信，仅 $identify 一致性核对用 */
	String FIELD_USER_ID = "user_id";

	String PROP_URL_PATH = "url_path";
	String PROP_ROUTE_PATH = "route_path";
	String PROP_PAGE_TITLE = "page_title";
	String PROP_REFERRER_DOMAIN = "referrer_domain";
	String PROP_REFERRER = "referrer";
	String PROP_UTM_SOURCE = "utm_source";
	String PROP_UTM_MEDIUM = "utm_medium";
	String PROP_UTM_CAMPAIGN = "utm_campaign";
	String PROP_DURATION_MS = "duration_ms";
	String PROP_ERROR_FINGERPRINT = "error_fingerprint";
	String PROP_DEVICE = "device";
	String PROP_ERROR_MESSAGE = "message";
	String PROP_ERROR_STACK = "stack";

	String METRIC_RECEIVED = "track.ingest.received";
	String METRIC_DROPPED = "track.ingest.dropped";
	String METRIC_RATELIMITED = "track.ingest.ratelimited";
	String METRIC_DUPLICATED = "track.ingest.duplicated";
	String METRIC_CLOCK_SKEWED = "track.ingest.clock_skewed";
	String METRIC_IDENTITY_REJECTED = "track.ingest.identity_rejected";
	String METRIC_LAG = "track.ingest.lag";

	long ROLLUP_TICK_MS = 300000L;
	long SESSION_SETTLE_TICK_MS = 60000L;
	long SESSION_SETTLE_SILENCE_MS = 1800000L;
	long PARTITION_TICK_MS = 3600000L;

	// Rollup 流水线 / 维护任务 / 分析 API
	String CURSOR_JOB_STATS_5M = "stats_5m";
	String CURSOR_JOB_STATS_DAY = "stats_day";
	String CURSOR_JOB_STATS_VITALS = "stats_vitals";

	/** 交给 LockTemplate（由 mugsun.lock.key-prefix 自动叠加 mugsun: 前缀） */
	String LOCK_NAME_PREFIX = "track:lock:";
	String LOCK_STATS_5M = LOCK_NAME_PREFIX + "stats-5m";
	String LOCK_STATS_DAY = LOCK_NAME_PREFIX + "stats-day";
	String LOCK_STATS_VITALS = LOCK_NAME_PREFIX + "stats-vitals";
	String LOCK_SESSION_SETTLE = LOCK_NAME_PREFIX + "session-settle";
	String LOCK_PARTITION = LOCK_NAME_PREFIX + "partition";

	long ROLLUP_SCHED_TICK_MS = 60000L;
	long STATS_DAY_TICK_MS = 3600000L;
	/** 单次最多追 288 窗（1 天），防宕机恢复单轮爆量 */
	int ROLLUP_5M_MAX_WINDOWS = 288;
	/** 单次最多追 92 天（一季度），剩余逐轮追平 */
	int ROLLUP_DAY_MAX_WINDOWS = 92;

	String DIM_EVENT = "event";
	String DIM_PAGE = "page";
	String DIM_REFERRER = "referrer";
	String DIM_DEVICE = "device";
	String DIM_OVERVIEW = "overview";
	String DIM_KEY_ALL = "ALL";

	java.util.Set<String> VITALS_METRICS = java.util.Set.of("lcp", "inp", "cls", "fcp", "ttfb");
	String VITALS_METRIC_CLS = "cls";
	/** 毫秒类指标对数桶界（共 9 桶，末桶溢出） */
	long[] VITALS_MS_BUCKET_BOUNDS = {100L, 250L, 500L, 1000L, 2500L, 5000L, 10000L, 30000L};
	/** CLS 千分制桶界（共 8 桶，SDK 上报 CLS×1000） */
	long[] VITALS_CLS_BUCKET_BOUNDS = {10L, 25L, 50L, 100L, 250L, 500L, 1000L};
	String PROP_VITALS_METRIC = "metric";
	String PROP_VITALS_VALUE = "value";
	/** 空串代替 NULL 防唯一索引 ON CONFLICT 失配 */
	String VITALS_DIM_UNKNOWN = "";

	int ANALYSIS_DAYS_MAX = 90;
	int QUERY_PAGE_SIZE_MAX = 500;
	int ANALYSIS_TOP_LIMIT = 10;
	int ANALYSIS_CACHE_SECONDS = 45;
	String DIM_REFERRER_DIRECT = "direct";
	String DIM_UNKNOWN = "unknown";

	String APP_KEY_PREFIX = "ak_";
	int APP_KEY_RANDOM_LEN = 24;
	int PARTITION_PREBUILD_DAY_OF_MONTH = 25;
	String METRIC_DEFAULT_PARTITION_ROWS = "track.partition.default.rows";

	// 会话回放（rrweb）
	int REPLAY_RATE_LIMIT_FACTOR = 2;
	String REPLAY_RATE_LIMIT_KEY_PREFIX = REDIS_PREFIX + "rlr:";
	int REPLAY_ENVELOPE_MAX_BYTES = 1572864;
	/** 4MB 解压上限：首块全量快照含整页 DOM/内联样式实测 1~3MB，1MB 会误杀首块 */
	int REPLAY_BLOCK_MAX_BYTES = 4194304;
	int REPLAY_PAYLOAD_B64_MAX_LEN = 1442802;
	long DEFAULT_REPLAY_SESSION_MAX_BYTES = 20971520L;
	String PARAM_REPLAY_SESSION_MAX = "track.replay.session-max-bytes";
	String REPLAY_SIZE_KEY_PREFIX = REDIS_PREFIX + "replay-size:";
	String REPLAY_BAN_KEY_PREFIX = REDIS_PREFIX + "replay-ban:";
	String REPLAY_SEQ_KEY_PREFIX = REDIS_PREFIX + "replay-seq:";
	long REPLAY_KEY_TTL_SECONDS = 90000L;

	int REPLAY_QUEUE_CAPACITY = 256;
	/** 单线程保会话内块按到达序落储 */
	int REPLAY_CONSUME_THREAD_COUNT = 1;

	String REPLAY_PATH_PREFIX = "replay/";
	String REPLAY_PATH_MONTH_PATTERN = "yyyyMM";
	String REPLAY_BLOCK_SUFFIX = ".gz";
	String REPLAY_BLOCK_CONTENT_TYPE = "application/gzip";
	int REPLAY_SEQ_MAX = 100000;
	java.util.regex.Pattern REPLAY_PATH_SAFE = java.util.regex.Pattern.compile("^[A-Za-z0-9_-]+$");

	String LOCK_REPLAY_CLEAN = LOCK_NAME_PREFIX + "replay-clean";
	long REPLAY_CLEAN_TICK_MS = 3600000L;
	int REPLAY_CLEAN_BATCH_SIZE = 500;
	int REPLAY_DEFAULT_RETENTION_DAYS = 14;

	String METRIC_REPLAY_RECEIVED = "track.replay.received";
	String METRIC_REPLAY_DUPLICATED = "track.replay.duplicated";

	// 错误问题单与 sourcemap / 告警
	String ERROR_ISSUE_STATUS_OPEN = "OPEN";
	String ERROR_ISSUE_STATUS_ASSIGNED = "ASSIGNED";
	String ERROR_ISSUE_STATUS_RESOLVED = "RESOLVED";
	String ERROR_ISSUE_FLAG_NEW = "NEW";
	String ERROR_ISSUE_FLAG_REGRESSED = "REGRESSED";
	String ERROR_ISSUE_FLAG_ONGOING = "ONGOING";
	int ERROR_ISSUE_TITLE_MAX_LEN = 512;
	String PROP_RELEASE = "release";

	String SOURCEMAP_PATH_PREFIX = "sourcemap/";
	long SOURCEMAP_MAX_BYTES = 20971520L;
	String SOURCEMAP_SUFFIX = ".map";
	String SOURCEMAP_CONTENT_TYPE = "application/json";
	int SOURCEMAP_RELEASE_MAX_LEN = 128;
	int SOURCEMAP_FILENAME_MAX_LEN = 255;
	java.util.regex.Pattern SOURCEMAP_PATH_SAFE = java.util.regex.Pattern.compile("^[A-Za-z0-9._-]+$");

	int DEFAULT_ALERT_THRESHOLD = 10;
	int ALERT_THRESHOLD_MAX = 1000;
	String ALERT_NEW_KEY_PREFIX = REDIS_PREFIX + "alert-new:";
	long ALERT_NEW_TTL_SECONDS = 604800L;
	String ALERT_FREQ_KEY_PREFIX = REDIS_PREFIX + "alert-freq:";
	long ALERT_FREQ_WINDOW_SECONDS = 600L;
	String ALERT_FREQ_SENT_KEY_PREFIX = REDIS_PREFIX + "alert-sent:";
	String ALERT_MESSAGE_TITLE = "埋点错误告警";
	String ALERT_ERROR_LINK = "#/track/error";
	String METRIC_ALERT_SENT = "track.alert.sent";

	// 用户细查时间线 + 接口响应体采集
	String PERM_USER_LIST = "sys:track-user:list";
	/** 最高敏感，查看必留痕审计 */
	String PERM_USER_VIEW_BODY = "sys:track-user:view-body";

	String PARAM_API_BODY_MAX_BYTES = "track.api-body.max-bytes";
	long DEFAULT_API_BODY_MAX_BYTES = 1048576L;
	String API_BODY_RATE_LIMIT_KEY_PREFIX = REDIS_PREFIX + "rla:";
	String API_BODY_IDEMPOTENT_KEY_PREFIX = REDIS_PREFIX + "api-body:";
	long API_BODY_KEY_TTL_SECONDS = 90000L;
	int API_BODY_ENVELOPE_MAX_BYTES = 1572864;
	int API_BODY_PAYLOAD_B64_MAX_LEN = 1442802;

	String API_BODY_PATH_PREFIX = "api-body/";
	String API_BODY_FILE_SUFFIX = ".json.gz";
	String API_BODY_CONTENT_TYPE = "application/gzip";
	String API_BODY_PATH_MONTH_PATTERN = "yyyyMM";
	String PROP_BODY_REF = "body_ref";
	int API_BODY_MAX_RETENTION_DAYS = 30;
	int API_BODY_DEFAULT_RETENTION_DAYS = 7;

	long TIMELINE_RANGE_MAX_MS = 604800000L;
	int TIMELINE_DEFAULT_PAGE_SIZE = 20;
	int TIMELINE_PAGE_SIZE_MAX = 100;

	String LOCK_API_BODY_CLEAN = LOCK_NAME_PREFIX + "api-body-clean";
	long API_BODY_CLEAN_TICK_MS = 3600000L;
	int API_BODY_CLEAN_BATCH_SIZE = 500;
	String METRIC_API_BODY_RECEIVED = "track.api-body.received";
	String METRIC_API_BODY_DUPLICATED = "track.api-body.duplicated";

	// 回放 / 响应体存储容量闸
	String PARAM_STORAGE_DAILY_MAX = "track.storage.daily-max-bytes";
	long DEFAULT_STORAGE_DAILY_MAX_BYTES = 10737418240L;
	String PARAM_STORAGE_APP_DAILY_MAX = "track.storage.app-daily-max-bytes";
	long DEFAULT_STORAGE_APP_DAILY_MAX_BYTES = 2147483648L;
	String PARAM_STORAGE_MIN_FREE = "track.storage.min-free-bytes";
	long DEFAULT_STORAGE_MIN_FREE_BYTES = 5368709120L;
	long STORAGE_FREE_CHECK_INTERVAL_MS = 5000L;
	String STORAGE_QUOTA_KEY_PREFIX = REDIS_PREFIX + "storage-quota:";
	String STORAGE_QUOTA_DAY_PATTERN = "yyyyMMdd";
	long STORAGE_QUOTA_KEY_TTL_SECONDS = 93600L;

	// 漏斗 / 留存 / 问数据
	String PERM_FUNNEL_LIST = "sys:track-funnel:list";
	String PERM_RETENTION_LIST = "sys:track-retention:list";
	String PERM_ASK_LIST = "sys:track-ask:list";
	int FUNNEL_DAYS_MAX = 30;
	int FUNNEL_STEPS_MAX = 5;
	java.util.Set<Long> FUNNEL_WINDOW_OPTIONS_HOURS = java.util.Set.of(1L, 24L, 168L);
	long FUNNEL_WINDOW_DEFAULT_HOURS = 24L;
	int RETENTION_DAYS_MAX = 30;
	/** 回看窗首日截断无法判定新老，保守排除（宁漏不假新客） */
	int RETENTION_LOOKBACK_DAYS = 30;

	// 圈选式可视化埋点
	String PERM_VISUAL_LIST = "sys:track-visual:list";
	String PERM_VISUAL_EDIT = "sys:track-visual:edit";
	String VISUAL_TOKEN_KEY_PREFIX = REDIS_PREFIX + "visual-token:";
	long VISUAL_TOKEN_TTL_SECONDS = 1800L;
	int VISUAL_TOKEN_RANDOM_LEN = 48;
	String VISUAL_DRAFT_KEY_PREFIX = REDIS_PREFIX + "visual-draft:";
	int VISUAL_DRAFT_MAX_PER_TOKEN = 50;
	int VISUAL_DRAFT_RATE_LIMIT = 60;
	String VISUAL_RATE_LIMIT_KEY_PREFIX = REDIS_PREFIX + "rlv:";
	int VISUAL_RULES_MAX = 200;
	int VISUAL_SELECTOR_MAX_LEN = 512;
	int VISUAL_MATCH_TEXT_MAX_LEN = 128;
	String VISUAL_RULE_SOURCE = "visual";
	String VISUAL_INSPECT_PARAM = "__mst_inspect";

	// 事件定义缓存与明细清理
	long EVENT_DEF_CACHE_TTL_MS = 30000L;
	String LOCK_EVENT_CLEAN = LOCK_NAME_PREFIX + "event-clean";
	long EVENT_CLEAN_TICK_MS = 3600000L;
	int EVENT_CLEAN_BATCH_SIZE = 500;
	int EVENT_CLEAN_MAX_BATCHES = 100;
	int REPLAY_SESSION_EVENTS_MAX = 500;

	// 地理与空间行为分析
	String PROP_GEO_LON = "geo_lon";
	String PROP_GEO_LAT = "geo_lat";
	String PROP_GEO_LON_ALT = "$geo_lon";
	String PROP_GEO_LAT_ALT = "$geo_lat";
	String PROP_GEO_ACC = "geo_acc";
	/** 4 位小数 ≈ 11m，隐私圆整 */
	int GEO_SCALE = 4;
	int GEO_POINTS_MAX = 2000;
	int GEO_REGIONS_MAX = 50;
	String GEO_REGION_UNKNOWN = "未知";
	String GEO_REGION_INTRANET = "内网";

	String PERM_SPATIAL_LIST = "sys:track-spatial:list";
	int SPATIAL_DAYS_MAX = 30;
	int GEO_CELLS_MAX = 5000;
	int SPATIAL_DEFAULT_PRECISION = 2;
	int SPATIAL_RATE_LIMIT = 60;
	String SPATIAL_RATE_LIMIT_KEY_PREFIX = REDIS_PREFIX + "rls:";
	long SPATIAL_RATE_LIMIT_WINDOW_SECONDS = 60L;
	long SPATIAL_RATE_LIMIT_EXPIRE_SECONDS = 70L;
	String LAB_GEO_APP_KEY = "ak_lab_spatial_demo";

	// 访问路径 / 入口页 / 退出页
	String PERM_JOURNEY_LIST = "sys:track-journey:list";
	int JOURNEY_DAYS_MAX = 30;
	int JOURNEY_STEPS_MAX = 5;
	int JOURNEY_NEXT_LIMIT_DEFAULT = 10;
	int JOURNEY_NEXT_LIMIT_MAX = 50;
	String JOURNEY_START_ANY = "any";
	String JOURNEY_START_ENTRY = "entry";

	String PAGES_TYPE_TOP = "top";
	String PAGES_TYPE_ENTRY = "entry";
	String PAGES_TYPE_EXIT = "exit";
	int PAGES_EDGE_DAYS_MAX = 30;
}
