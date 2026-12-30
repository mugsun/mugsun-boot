package com.mugsun.boot.datasource;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.tenant.MugsunTenantContextBridge;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.datasource.ReadOnly;
import com.mugsun.core.datasource.ReadOnlyContext;
import com.mugsun.core.datasource.ReadOnlyReplicaAspect;
import com.mugsun.core.datasource.ReadReplicaHealthTracker;
import com.mugsun.core.datasource.ReadReplicaProperties;
import com.mugsun.core.datasource.RedisWriteStickyStore;
import com.mugsun.core.datasource.ReplicaMetricsRegistrar;
import com.mugsun.core.datasource.TenantDataSourceResolver;
import com.mugsun.core.datasource.WriteStickyActor;
import com.mugsun.core.datasource.WriteStickyActorResolver;
import com.mugsun.core.datasource.WriteStickyStore;
import com.mugsun.core.datasource.WriteStickyTracker;
import com.mugsun.core.datasource.config.MugsunDatasourceAutoConfiguration;
import com.mugsun.core.datasource.web.WriteStickyFilter;
import com.mybatisflex.core.datasource.DataSourceKey;
import com.mybatisflex.core.datasource.FlexDataSource;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.yaml.snakeyaml.Yaml;

import javax.sql.DataSource;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ReadReplicaSpiConfiguration} 与 {@code mugsun-starter-datasource} 自动装配协作单测：
 * 验证租户数据源解析 SPI、Sa-Token 主体解析 SPI、Redis 粘滞存储、Micrometer 副本指标、
 * {@code application.yml} 写后即读排除路径及真实 {@code @ReadOnly} AOP 代理路由闭环。
 */
class ReadReplicaSpiConfigurationTest {

	private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(MugsunDatasourceAutoConfiguration.class))
		.withUserConfiguration(ReadReplicaSpiConfiguration.class, MugsunTenantContextBridge.class);

	@AfterEach
	void tearDown() {
		while (DataSourceKey.get() != null) {
			DataSourceKey.clear();
		}
		TenantContext.clear();
		assertThat(ReadOnlyContext.isPrimaryForced()).isFalse();
	}

	@Test
	@DisplayName("TenantDataSourceResolver 优先采用显式租户参数并兜底 TenantContext，保护独立库租户且放行共享主库")
	void tenantResolverHonorsExplicitTenantAndFallsBackToTenantContext() {
		TenantDataSourceRegistry registry = mock(TenantDataSourceRegistry.class);
		when(registry.resolveDsKey("acme")).thenReturn("tenant_acme");
		when(registry.resolveDsKey("000000")).thenReturn(TenantDataSourceRegistry.DEFAULT_KEY);

		assertThat(ReadReplicaSpiConfiguration.isPrimaryDataSource(null, "acme")).isTrue();
		assertThat(ReadReplicaSpiConfiguration.isPrimaryDataSource(registry, "acme")).isFalse();
		assertThat(ReadReplicaSpiConfiguration.isPrimaryDataSource(registry, "000000")).isTrue();

		// 显式参数为空时兜底读取 TenantContext.current()
		TenantContext.execute("acme", () ->
			assertThat(ReadReplicaSpiConfiguration.isPrimaryDataSource(registry, null)).isFalse());
		TenantContext.execute("000000", () ->
			assertThat(ReadReplicaSpiConfiguration.isPrimaryDataSource(registry, "  ")).isTrue());
	}

	@Test
	@DisplayName("WriteStickyActorResolver 桥接 Sa-Token StpUtil 与 TenantContext，未登录/空白/异常均安全返回 null")
	void actorResolverBridgesStpUtilAndTenantContextSafely() {
		try (MockedStatic<StpUtil> stp = mockStatic(StpUtil.class)) {
			stp.when(StpUtil::getLoginIdDefaultNull).thenReturn(10086L);
			TenantContext.execute("t-01", () -> {
				WriteStickyActor actor = ReadReplicaSpiConfiguration.resolveCurrentStickyActor();
				assertThat(actor).isEqualTo(new WriteStickyActor("t-01", "10086"));
			});

			stp.when(StpUtil::getLoginIdDefaultNull).thenReturn(null);
			assertThat(ReadReplicaSpiConfiguration.resolveCurrentStickyActor()).isNull();

			stp.when(StpUtil::getLoginIdDefaultNull).thenReturn("   ");
			assertThat(ReadReplicaSpiConfiguration.resolveCurrentStickyActor()).isNull();

			stp.when(StpUtil::getLoginIdDefaultNull).thenThrow(new IllegalStateException("no web context"));
			assertThat(ReadReplicaSpiConfiguration.resolveCurrentStickyActor()).isNull();
		}
	}

	@Test
	@DisplayName("容器装配闭环：SPI 适配器、Redis 粘滞存储、Micrometer 副本指标与 WriteStickyFilter 协同工作")
	@SuppressWarnings("unchecked")
	void autoConfigurationWiresBootSpiRedisMicrometerAndFilter() throws Exception {
		DataSource replica = mockHealthyPgReplica(0.3);
		Map<String, DataSource> dsMap = new LinkedHashMap<>();
		dsMap.put("primary", mock(DataSource.class));
		dsMap.put("replica1", replica);
		FlexDataSource flex = mock(FlexDataSource.class);
		when(flex.getDataSourceMap()).thenReturn(dsMap);

		TenantDataSourceRegistry registry = mock(TenantDataSourceRegistry.class);
		when(registry.resolveDsKey("acme")).thenReturn("tenant_acme");
		when(registry.resolveDsKey("000000")).thenReturn(TenantDataSourceRegistry.DEFAULT_KEY);

		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		ValueOperations<String, String> valueOps = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(valueOps);
		String expectedStickyKey = WriteStickyTracker.KEY_PREFIX + "000000:42";
		when(redis.hasKey(expectedStickyKey)).thenReturn(Boolean.TRUE);

		SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

		runner
			.withBean(DataSource.class, () -> flex)
			.withBean(TenantDataSourceRegistry.class, () -> registry)
			.withBean(StringRedisTemplate.class, () -> redis)
			.withBean(MeterRegistry.class, () -> meterRegistry)
			.withPropertyValues(
				"mugsun.datasource.read-replica.enabled=true",
				"mugsun.datasource.read-replica.keys=replica1",
				"mugsun.datasource.read-replica.health-check-enabled=true",
				"mugsun.datasource.read-replica.write-sticky-ms=3000",
				"mugsun.datasource.read-replica.write-sticky-excluded-paths[0]=/auth/login",
				"mugsun.datasource.read-replica.write-sticky-excluded-paths[1]=/track/collect"
			)
			.run(ctx -> {
				assertThat(ctx).hasNotFailed();
				assertThat(ctx).hasSingleBean(ReadOnlyReplicaAspect.class);
				assertThat(ctx).hasSingleBean(ReadReplicaHealthTracker.class);
				assertThat(ctx).hasSingleBean(WriteStickyTracker.class);
				assertThat(ctx).hasSingleBean(WriteStickyFilter.class);
				assertThat(ctx).hasSingleBean(TenantDataSourceResolver.class);
				assertThat(ctx).hasSingleBean(WriteStickyActorResolver.class);
				assertThat(ctx.getBean(WriteStickyStore.class)).isInstanceOf(RedisWriteStickyStore.class);
				assertThat(ctx).hasSingleBean(ReplicaMetricsRegistrar.class);

				// 1) TenantDataSourceResolver SPI：独立库租户返回 false，共享主库租户返回 true
				TenantDataSourceResolver tenantResolver = ctx.getBean(TenantDataSourceResolver.class);
				assertThat(tenantResolver.isPrimaryDataSource("acme")).isFalse();
				assertThat(tenantResolver.isPrimaryDataSource("000000")).isTrue();

				// 2) Micrometer ReplicaMetricsRegistrar：探测后暴露健康度与延迟指标（强引用抗 GC）
				ReadReplicaHealthTracker healthTracker = ctx.getBean(ReadReplicaHealthTracker.class);
				healthTracker.probeAll();
				System.gc();
				Gauge healthyGauge = meterRegistry.find(ReadReplicaHealthTracker.METRIC_HEALTHY)
					.tag("key", "replica1").gauge();
				Gauge lagGauge = meterRegistry.find(ReadReplicaHealthTracker.METRIC_LAG_SECONDS)
					.tag("key", "replica1").gauge();
				assertThat(healthyGauge).isNotNull();
				assertThat(healthyGauge.value()).isEqualTo(1.0);
				assertThat(lagGauge).isNotNull();
				assertThat(lagGauge.value()).isEqualTo(0.3);

				// 3) WriteStickyFilter + WriteStickyActorResolver(StpUtil) + RedisWriteStickyStore
				WriteStickyFilter filter = ctx.getBean(WriteStickyFilter.class);
				try (MockedStatic<StpUtil> stp = mockStatic(StpUtil.class)) {
					stp.when(StpUtil::getLoginIdDefaultNull).thenReturn("42");
					TenantContext.execute("000000", () -> {
						try {
							// 排除路径不写 Redis 粘滞标记
							filter.doFilter(new MockHttpServletRequest("POST", "/auth/login"),
								new MockHttpServletResponse(),
								(req, res) -> ((HttpServletResponse) res).setStatus(200));

							// 正常写请求写 Redis 粘滞标记
							filter.doFilter(new MockHttpServletRequest("POST", "/system/user/submit"),
								new MockHttpServletResponse(),
								(req, res) -> ((HttpServletResponse) res).setStatus(200));
							verify(valueOps).set(eq(expectedStickyKey), eq("1"), eq(Duration.ofMillis(3_000L)));

							// 随后 GET 请求在 FilterChain 内强制走主库
							AtomicBoolean forced = new AtomicBoolean(false);
							filter.doFilter(new MockHttpServletRequest("GET", "/system/user/page"),
								new MockHttpServletResponse(),
								(req, res) -> forced.set(ReadOnlyContext.isPrimaryForced()));
							assertThat(forced.get()).isTrue();
						} catch (Exception e) {
							throw new RuntimeException(e);
						}
					});
				}
			});
	}

	@Test
	@DisplayName("application.yml 显式声明 mugsun-boot 写后即读排除路径且核心 @ReadOnly 注解来自 mugsun-core")
	@SuppressWarnings("unchecked")
	void applicationYmlDeclaresBootExcludedWritePathsAndCoreReadOnlyAnnotation() throws Exception {
		assertThat(ReadOnly.class.getName()).isEqualTo("com.mugsun.core.datasource.ReadOnly");

		try (InputStream in = getClass().getClassLoader().getResourceAsStream("application.yml")) {
			assertThat(in).isNotNull();
			Map<String, Object> root = new Yaml().load(in);
			Map<String, Object> mugsun = (Map<String, Object>) root.get("mugsun");
			Map<String, Object> datasource = (Map<String, Object>) mugsun.get("datasource");
			Map<String, Object> readReplica = (Map<String, Object>) datasource.get("read-replica");
			List<String> excluded = (List<String>) readReplica.get("write-sticky-excluded-paths");
			assertThat(excluded).contains(
				"/auth/login", "/auth/logout", "/auth/captcha", "/auth/refresh",
				"/app/auth/login", "/app/auth/logout", "/app/captcha",
				"/track/collect", "/system/api-log", "/system/error-log",
				"/actuator", "/ping"
			);
		}
	}

	private static DataSource mockHealthyPgReplica(double lagSec) throws Exception {
		DataSource ds = mock(DataSource.class);
		when(ds.getConnection()).thenAnswer(inv -> {
			Connection conn = mock(Connection.class);
			DatabaseMetaData meta = mock(DatabaseMetaData.class);
			when(meta.getDatabaseProductName()).thenReturn("PostgreSQL");
			when(conn.getMetaData()).thenReturn(meta);
			Statement stmt = mock(Statement.class);
			when(conn.createStatement()).thenReturn(stmt);
			when(stmt.executeQuery(anyString())).thenAnswer(qInv -> {
				String sql = qInv.getArgument(0, String.class);
				ResultSet rs = mock(ResultSet.class);
				when(rs.next()).thenReturn(true);
				if (sql.contains("pg_is_in_recovery")) {
					when(rs.getBoolean(1)).thenReturn(true);
					when(rs.getDouble(2)).thenReturn(lagSec);
				} else {
					when(rs.getInt(1)).thenReturn(1);
				}
				return rs;
			});
			return conn;
		});
		return ds;
	}
}
