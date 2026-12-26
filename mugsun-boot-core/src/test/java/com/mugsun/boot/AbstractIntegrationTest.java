package com.mugsun.boot;

import cn.hutool.crypto.SmUtil;
import cn.hutool.crypto.asymmetric.KeyType;
import cn.hutool.crypto.asymmetric.SM2;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.bouncycastle.crypto.engines.SM2Engine;
import com.mugsun.boot.common.crypto.Sm4TestKeys;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 集成测试基座：Testcontainers 单例容器（PostgreSQL 16 / Redis 7，JVM 级复用）+ 动态配置覆写。
 * <p>数据全部落在容器随机端口，绝不触达本机 5432/6379 的开发环境。
 * <p>复刻前端真实登录链路（验证码总开关关闭）：取 SM2 公钥 → sm-crypto 同构加密（C1C3C2、无 04 前缀）→ 登录换 token。
 */
// 启动守卫只对 dev/test/local 放行（DeployProfiles），集成测试显式激活 test
// multipart 计数 / 问数据可控 LLM 放在基类：只在子类 @Import 会改上下文缓存 key、
// 多起一个上下文，撞 warm-flow 静态 SpringUtil（NoUnique WarmFlowProperties）并污染 Redis。
// 放在这里所有子类 key 一致；包装/可控网关默认无副作用（见 MultipartResolverRecorder、TrackAskTestLlmGateway）
@Tag("integration")
@Import({
	com.mugsun.boot.security.MultipartResolverRecorder.class,
	com.mugsun.boot.track.TrackAskTestLlmGateway.class
})
@ActiveProfiles("test")
// Spring Boot 4 起 TestRestTemplate 不再随 @SpringBootTest 自动提供，要显式打开
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
	properties = {
		// 双因子码/短信码回显仅测试环境开启（生产配置恒 false）
		"mugsun.captcha.show-code=true",
		// API 文档主配置缺省关，仅测试环境打开（test 非生产，ProdHardeningGuard 放行；/v3/api-docs 公开契约用例依赖它）
		"springdoc.api-docs.enabled=true",
		"springdoc.swagger-ui.enabled=true",
		// 存量用例走验证码总开关关闭（mugsun.captcha.enabled=false）的登录链路；
		// 行为验证码链路见 captcha 包下的专项测试（运行期 props.setEnabled(true)，用完复原）
		"mugsun.captcha.enabled=false",
		"mugsun.sms.show-code=true",
		"mugsun.crypto.sm4-key=" + Sm4TestKeys.INTEGRATION_KEY,
		// 接口/签名密钥不写死：没配时自动生成，密钥目录指到 target 下，绝不碰 ~/.mugsun
		"mugsun.home=target/it-mugsun-home",
		// 不往本机 mugsun-pc 写 .env.local
		"mugsun.crypto.pc-env-local.enabled=false",
		"mugsun.web.front-url=http://frontend.test:3006",
		// 测试上下文没有显式 profile，按生产规则注册默认关闭；存量注册用例需要开放。
		// 关闭场景见 RegisterOffApiTest；IP 限流放宽，避免同 JVM 多个注册用例互相挤占，账号维度保持默认
		"mugsun.auth.register.enabled=true",
		"mugsun.auth.register.rate-limit.per-ip=1000",
		// 用例自带 Redis（容器或外部服务），固定不降级。不写这项时，RedisDevFallbackEnvironmentPostProcessor 会在
		// 下面 @DynamicPropertySource 的地址注入之前先探默认的 localhost:6379，探不到就把会话/验证码/登录锁切到内存，
		// 用例过不过就取决于本机 6379 上碰巧有没有东西在听（MonitorApiTest、SliderCaptchaApiTest 会挂）
		"mugsun.redis.mode=redis"
	})
public abstract class AbstractIntegrationTest {

	/** 平台超管租户编号 */
	protected static final String PLATFORM_TENANT = "000000";
	/** 平台超管账号（DataInitializer 首次启动播种） */
	protected static final String ADMIN_USERNAME = "admin";
	protected static final String ADMIN_PASSWORD = "123456";
	/**
	 * 测试里给新建用户代填的口令：过得了口令强度规则（8 位以上，大写、小写、数字、符号都有）。
	 * 管理员代填的口令和用户自己设的口令过同一套规则，弱口令建不了用户。
	 */
	protected static final String NEW_USER_PASSWORD = "ItUser@123456";
	/** 默认登录客户端（V40 播种：验证码开） */
	protected static final String CLIENT_WEB = "web";
	/** 租户请求头（伪造越权判定依据） */
	protected static final String TENANT_HEADER = "X-Tenant-Id";
	/** Sa-Token 令牌请求头（裸 token，无前缀） */
	protected static final String TOKEN_HEADER = "Authorization";

	/** CI 可通过环境变量切换到外部服务（GitHub Actions services: Postgres/Redis） */
	private static boolean useExternalServices() {
		String flag = System.getenv("MUGSUN_TEST_USE_SERVICES");
		return flag != null && ("true".equalsIgnoreCase(flag) || "1".equals(flag));
	}
	private static String envOr(String key, String def) {
		String v = System.getenv(key);
		return v == null || v.isBlank() ? def : v;
	}
	private static final String EXT_PG_HOST = envOr("POSTGRES_HOST", "127.0.0.1");
	private static final int EXT_PG_PORT = Integer.parseInt(envOr("POSTGRES_PORT", "5432"));
	private static final String EXT_PG_DB   = envOr("POSTGRES_DB", "mugsun");
	private static final String EXT_PG_USER = envOr("POSTGRES_USER", "mugsun");
	private static final String EXT_PG_PASS = envOr("POSTGRES_PASSWORD", "mugsun");
	private static final String EXT_REDIS_HOST = envOr("REDIS_HOST", "127.0.0.1");
	private static final int EXT_REDIS_PORT = Integer.parseInt(envOr("REDIS_PORT", "6379"));

	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
		DockerImageName.parse("postgres:16-alpine"))
		.withDatabaseName("mugsun")
		.withUsername("mugsun")
		.withPassword("mugsun");

	private static final GenericContainer<?> REDIS = new GenericContainer<>(
		DockerImageName.parse("redis:7-alpine"))
		.withExposedPorts(6379);

	/** 埋点库名（与模块 yml 的 track.url 库名段一致；建库/迁移由 TrackFlywayConfig 经 primary 完成） */
	protected static final String TRACK_DB = "mugsun_track";

	/** classpath 是否带有埋点模块（core-only 测试勿注册 track 数据源，避免连不存在的库） */
	private static final boolean TRACK_MODULE_PRESENT = isPresent("com.mugsun.boot.track.TrackFlywayConfig");

	private static boolean isPresent(String className) {
		try {
			Class.forName(className);
			return true;
		} catch (ClassNotFoundException e) {
			return false;
		}
	}

	static {
		if (!useExternalServices()) {
			POSTGRES.start();
			REDIS.start();
		}
	}

	/** 同容器双库：把容器 JDBC URL 的库名段替换为埋点库名 */
	private static String trackJdbcUrl() {
		String url = useExternalServices()
			? "jdbc:postgresql://" + EXT_PG_HOST + ":" + EXT_PG_PORT + "/" + EXT_PG_DB
			: POSTGRES.getJdbcUrl();
		return url.substring(0, url.lastIndexOf('/')) + "/" + TRACK_DB;
	}

	/**
	 * 子类在静态初始化块里放入的覆盖项，在 {@link #containerProperties} 末尾注册、优先于上面的默认值
	 * （父子各写一个 {@code @DynamicPropertySource} 时父类后执行，子类无法覆盖同名属性）。
	 * 只给独立 surefire fork 里的测试用（如 DemoAccountsApiTest），否则会污染同 JVM 后续上下文。
	 */
	protected static final java.util.Map<String, java.util.function.Supplier<Object>> PROPERTY_OVERRIDES =
		new java.util.LinkedHashMap<>();

	@DynamicPropertySource
	static void containerProperties(DynamicPropertyRegistry registry) {
		if (useExternalServices()) {
			registry.add("mybatis-flex.datasource.primary.url",
				() -> "jdbc:postgresql://" + EXT_PG_HOST + ":" + EXT_PG_PORT + "/" + EXT_PG_DB);
			registry.add("mybatis-flex.datasource.primary.username", () -> EXT_PG_USER);
			registry.add("mybatis-flex.datasource.primary.password", () -> EXT_PG_PASS);
		} else {
			registry.add("mybatis-flex.datasource.primary.url", POSTGRES::getJdbcUrl);
			registry.add("mybatis-flex.datasource.primary.username", POSTGRES::getUsername);
			registry.add("mybatis-flex.datasource.primary.password", POSTGRES::getPassword);
		}
		// 埋点独立数据源：仅全量装配（track jar 在 classpath）时注册，保持上下文缓存键稳定
		if (TRACK_MODULE_PRESENT) {
			registry.add("mybatis-flex.datasource.track.url", () -> trackJdbcUrl());
			registry.add("mybatis-flex.datasource.track.username",
				() -> useExternalServices() ? EXT_PG_USER : POSTGRES.getUsername());
			registry.add("mybatis-flex.datasource.track.password",
				() -> useExternalServices() ? EXT_PG_PASS : POSTGRES.getPassword());
		}
		if (useExternalServices()) {
			registry.add("spring.data.redis.host", () -> EXT_REDIS_HOST);
			registry.add("spring.data.redis.port", () -> EXT_REDIS_PORT);
		} else {
			registry.add("spring.data.redis.host", REDIS::getHost);
			registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
		}
		registry.add("jetcache.remote.default.uri",
			() -> "redis://" + (useExternalServices() ? EXT_REDIS_HOST : REDIS.getHost()) + ":"
				+ (useExternalServices() ? EXT_REDIS_PORT : REDIS.getMappedPort(6379)) + "/3");
		// 测试环境不连 PowerJob Server
		registry.add("powerjob.worker.enabled", () -> "false");
		// 时间线索引后台补建：测试里按需显式打开（防 02–06 点跑 CI 时后台任务与用例抢 advisory 锁）
		registry.add("mugsun.track.timeline-index.backfill-enabled", () -> "false");
		// 文件存储落 target 下临时目录，不污染 /tmp。
		// 注意 Spring 列表绑定规则：列表在多属性源时按最高优先级源「整体替换」——只覆盖 storage-path
		// 会把该元素的 platform/enable-storage 等字段冲成默认值（平台不注册、默认平台不可用），
		// 故整元素补齐（取值与 application.yml 一致，仅存储目录改道 target/it-files/）
		registry.add("dromara.x-file-storage.local-plus[0].platform", () -> "local-plus-1");
		registry.add("dromara.x-file-storage.local-plus[0].enable-storage", () -> "true");
		registry.add("dromara.x-file-storage.local-plus[0].enable-access", () -> "true");
		registry.add("dromara.x-file-storage.local-plus[0].domain", () -> "http://127.0.0.1:8080/file/");
		registry.add("dromara.x-file-storage.local-plus[0].base-path", () -> "mugsun/");
		registry.add("dromara.x-file-storage.local-plus[0].path-patterns", () -> "/file/**");
		// 绝对路径消歧：LocalPlus 对相对 storage-path 的解析基准与测试 JVM 工作目录不一致（OssStorageApiTest 同款教训）
		registry.add("dromara.x-file-storage.local-plus[0].storage-path",
			() -> new java.io.File("target/it-files/").getAbsolutePath() + "/");
		// Redis 容器就绪，推送扇出保持 redis 模式
		registry.add("mugsun.websocket.sender-type", () -> "redis");
		// 同上，分布式锁保持 redis 模式：容器端口是随机的，开发态降级探测的是默认端口，会误判成没有 Redis 而改用单机锁
		registry.add("mugsun.lock.type", () -> "redis");
		// application.yml 的 SMTP 为占位符，邮件健康检查必然 DOWN 拖垮聚合 503；测试环境关闭该指标
		registry.add("management.health.mail.enabled", () -> "false");
		PROPERTY_OVERRIDES.forEach(registry::add);
	}

	@LocalServerPort
	protected int port;

	@Autowired
	protected TestRestTemplate rest;

	@Autowired
	protected JdbcTemplate jdbc;

	@Autowired
	protected PasswordEncoder passwordEncoder;

	/**
	 * DataInitializer 播种平台 admin 时 must_change_password=1；
	 * 集成测试沿用固定 ADMIN_PASSWORD，须在登录前清库标记，否则会话写入 true，
	 * 仅 @BeforeEach 清库拦不住 @BeforeAll 里拿到的 token。
	 * <p>demo 只读账号（{@code mugsun_demo_ro}）无权 UPDATE sys_user：捕获权限错误并跳过。
	 * DemoAccountsApiTest 须在 prepare() 用 owner 连接预先清标记，loginAdmin 才能避开 ForceChange。
	 */
	protected void clearPlatformAdminMustChangeFlag() {
		try {
			jdbc.update(
				"UPDATE sys_user SET must_change_password = 0 WHERE username = ? AND tenant_id = ? AND is_deleted = 0",
				ADMIN_USERNAME, PLATFORM_TENANT);
		} catch (DataAccessException ex) {
			if (isSysUserUpdatePermissionDenied(ex)) {
				return;
			}
			throw ex;
		}
	}

	/** demo RO / 受限库：UPDATE sys_user 被拒（PostgreSQL 42501 等） */
	private static boolean isSysUserUpdatePermissionDenied(Throwable ex) {
		for (Throwable t = ex; t != null; t = t.getCause()) {
			String msg = t.getMessage();
			if (msg != null && msg.toLowerCase().contains("permission denied")
					&& msg.toLowerCase().contains("sys_user")) {
				return true;
			}
			if (t instanceof java.sql.SQLException sql && "42501".equals(sql.getSQLState())) {
				return true;
			}
		}
		return false;
	}

	@BeforeEach
	void releasePlatformAdminMustChangeFlag() {
		clearPlatformAdminMustChangeFlag();
	}


	protected final ObjectMapper om = new ObjectMapper();

	/**
	 * 每个用例前把 Sm4Util 恢复成测试密钥：单测改过静态密钥后，缓存复用的上下文不会再初始化，
	 * 否则会用错密钥往共享库写 sys_user.id_card 等密文，后续模块启动自检解不开就拒绝启动。
	 */
	@BeforeAll
	static void resetSm4KeyBeforeClass() {
		// 子类的 @BeforeAll（如 FieldMaskApiTest 建数据）在这之后执行，也拿到正确密钥
		Sm4TestKeys.useIntegrationKey();
	}

	@BeforeEach
	void resetSm4KeyToIntegrationKey() {
		Sm4TestKeys.useIntegrationKey();
	}

	@BeforeAll
	static void containersRunning() {
		if (!useExternalServices()) {
			assertThat(POSTGRES.isRunning()).as("PostgreSQL 容器已启动").isTrue();
			assertThat(REDIS.isRunning()).as("Redis 容器已启动").isTrue();
		}
	}

	/** 解析 R 信封响应体 */
	protected JsonNode readBody(ResponseEntity<String> response) {
		try {
			return om.readTree(response.getBody());
		} catch (Exception e) {
			throw new IllegalStateException("响应体非 JSON：" + response.getBody(), e);
		}
	}

	/** 带 token 的请求头（裸 token，与前端一致） */
	protected HttpHeaders authHeaders(String token) {
		HttpHeaders headers = new HttpHeaders();
		headers.setContentType(MediaType.APPLICATION_JSON);
		if (token != null) {
			headers.set(TOKEN_HEADER, token);
		}
		return headers;
	}

	protected ResponseEntity<String> get(String url, String token) {
		return rest.exchange(url, HttpMethod.GET, new HttpEntity<>(authHeaders(token)), String.class);
	}

	protected ResponseEntity<String> post(String url, Object body, String token) {
		return rest.exchange(url, HttpMethod.POST, new HttpEntity<>(body, authHeaders(token)), String.class);
	}

	/** 原文 POST（text/plain）：KML / GPX 等原文直接作请求体提交，不包成 JSON */
	protected ResponseEntity<String> postText(String url, String body, String token) {
		HttpHeaders headers = authHeaders(token);
		headers.setContentType(new MediaType(MediaType.TEXT_PLAIN, java.nio.charset.StandardCharsets.UTF_8));
		return rest.exchange(url, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
	}

	/** 带伪造租户头的 GET（租户守卫测试用） */
	protected ResponseEntity<String> getWithTenantHeader(String url, String token, String tenantHeader) {
		HttpHeaders headers = authHeaders(token);
		headers.set(TENANT_HEADER, tenantHeader);
		return rest.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), String.class);
	}

	/**
	 * 完整登录链路（与前端一致，验证码总开关关闭）：SM2 公钥 → 加密密码 → 登录。
	 * 断言各步 R.code=200，返回 token。
	 */
	protected String login(String tenantId, String username, String rawPassword) {
		// 1) SM2 传输公钥（国密开关开启时前端公钥加密密码）
		ResponseEntity<String> keyResp = get("/auth/sm2-public-key", null);
		JsonNode keyData = readBody(keyResp).path("data");
		String password = rawPassword;
		if (keyData.path("gmEnabled").asBoolean()) {
			password = sm2Encrypt(rawPassword, keyData.path("publicKey").asText());
		}

		// 2) 登录
		Map<String, Object> body = new HashMap<>();
		body.put("tenantId", tenantId);
		body.put("username", username);
		body.put("password", password);
		body.put("clientId", CLIENT_WEB);
		ResponseEntity<String> loginResp = post("/auth/login", body, null);
		assertThat(loginResp.getStatusCode().value()).as("登录接口 HTTP 状态").isEqualTo(200);
		JsonNode login = readBody(loginResp);
		assertThat(login.path("code").asInt()).as("登录应成功：" + login.path("msg").asText()).isEqualTo(200);
		String token = login.path("data").path("token").asText();
		assertThat(token).isNotBlank();
		return token;
	}

	/** SM2 公钥加密（对齐前端 sm-crypto：C1C3C2，密文不带 04 前缀） */
	protected String sm2Encrypt(String plain, String publicKeyHex) {
		SM2 sm2 = SmUtil.sm2(null, publicKeyHex);
		sm2.setMode(SM2Engine.Mode.C1C3C2);
		String hex = sm2.encryptHex(plain, KeyType.PublicKey);
		return hex.startsWith("04") ? hex.substring(2) : hex;
	}

	/** 解析建租户响应：兼容 {tenantCode, initialPassword} 对象与纯字符串格式 */
	protected static String tenantCodeOf(JsonNode resp) {
		JsonNode data = resp.path("data");
		if (data.isTextual()) {
			return data.asText();
		}
		return data.path("tenantCode").asText();
	}

	protected static String initialPasswordOf(JsonNode resp) {
		return resp.path("data").path("initialPassword").asText();
	}

	/**
	 * 将租户 admin 口令写成测试固定口令并清 must_change，便于存量集成用例登录。
	 */
	protected void normalizeTenantAdminPassword(String tenantCode) {
		String hash = passwordEncoder.encode(ADMIN_PASSWORD);
		int n = jdbc.update(
			"UPDATE sys_user SET password = ?, must_change_password = 0 WHERE username = ? AND tenant_id = ? AND is_deleted = 0",
			hash, ADMIN_USERNAME, tenantCode);
		assertThat(n).as("租户 %s 应有 admin 可归一口令", tenantCode).isEqualTo(1);
	}

	/** 以平台超管身份登录（登录前清须改密标记，避免 ForceChange 闸拦业务测） */
	protected String loginAdmin() {
		clearPlatformAdminMustChangeFlag();
		return login(PLATFORM_TENANT, ADMIN_USERNAME, ADMIN_PASSWORD);
	}

	/**
	 * 管理员建出来的用户首次登录要先改密，改密前业务接口都被拦。
	 * 业务用例不测这一条时，登录前把这个标记清掉（和 loginAdmin() 对平台超管的做法一样）。
	 */
	protected void clearMustChangePassword(String tenantId, String username) {
		jdbc.update(
			"UPDATE sys_user SET must_change_password = 0 WHERE username = ? AND tenant_id = ? AND is_deleted = 0",
			username, tenantId);
	}

	/** 登录一个由管理员建出来的测试用户：先清掉须改密标记，拿到的会话可以直接调业务接口 */
	protected String loginNewUser(String tenantId, String username, String rawPassword) {
		clearMustChangePassword(tenantId, username);
		return login(tenantId, username, rawPassword);
	}

	/** Testcontainers 主库 JDBC（租户独立源等联调用） */
	protected static String primaryJdbcUrl() {
		return useExternalServices()
			? "jdbc:postgresql://" + EXT_PG_HOST + ":" + EXT_PG_PORT + "/" + EXT_PG_DB
			: POSTGRES.getJdbcUrl();
	}

	protected static String primaryJdbcUsername() {
		return useExternalServices() ? EXT_PG_USER : POSTGRES.getUsername();
	}

	protected static String primaryJdbcPassword() {
		return useExternalServices() ? EXT_PG_PASS : POSTGRES.getPassword();
	}

	/**
	 * 在同容器创建附加库（idempotent）。用于租户独立数据源联调，不污染主库 schema。
	 */
	protected static void ensureExtraDatabase(String databaseName) {
		String adminUrl = (useExternalServices()
			? ("jdbc:postgresql://" + EXT_PG_HOST + ":" + EXT_PG_PORT + "/postgres")
			: POSTGRES.getJdbcUrl().replaceFirst("/[^/]+$", "/postgres"));
		try (java.sql.Connection c = java.sql.DriverManager.getConnection(
			adminUrl, primaryJdbcUsername(), primaryJdbcPassword());
			 java.sql.Statement st = c.createStatement();
			 java.sql.ResultSet rs = st.executeQuery(
				"SELECT 1 FROM pg_database WHERE datname = '" + databaseName.replace("'", "") + "'")) {
			if (!rs.next()) {
				st.execute("CREATE DATABASE " + databaseName);
			}
		} catch (Exception e) {
			throw new IllegalStateException("创建附加库失败：" + databaseName, e);
		}
	}

	/** 将主库 JDBC URL 的库名段替换为指定库 */
	protected static String jdbcUrlForDatabase(String databaseName) {
		String base = primaryJdbcUrl();
		return base.replaceFirst("/[^/]+$", "/" + databaseName);
	}
}
