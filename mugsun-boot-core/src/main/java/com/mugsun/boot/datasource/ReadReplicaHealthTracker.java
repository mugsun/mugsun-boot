package com.mugsun.boot.datasource;

import com.mybatisflex.core.datasource.FlexDataSource;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * RW-V4 只读副本主动健康探测与复制延迟熔断器：
 * <ol>
 *   <li>仅在 {@code mugsun.datasource.read-replica.enabled=true} 且健康探测开启时启动守护定时任务；</li>
 *   <li>周期执行 {@code SELECT 1}（Oracle/DM 用 {@code SELECT 1 FROM DUAL}）并在 PostgreSQL 从库校验
 *       {@code pg_is_in_recovery()} 与复制延迟（WAL 位点追平时直接视为 0s，避免空闲库误判）；</li>
 *   <li>连续失败达到阈值（默认 2 次）自动摘除，全部不健康时由 {@link ReadOnlyReplicaAspect} 无感回落主库，
 *       探测恢复后自动回切；</li>
 *   <li>暴露 Micrometer 指标 {@code mugsun.db.replica.healthy{key}} 与 {@code mugsun.db.replica.lag.seconds{key}}。</li>
 * </ol>
 */
@Component
public class ReadReplicaHealthTracker implements SmartLifecycle {

	private static final Logger log = LoggerFactory.getLogger(ReadReplicaHealthTracker.class);

	static final String METRIC_HEALTHY = "mugsun.db.replica.healthy";
	static final String METRIC_LAG_SECONDS = "mugsun.db.replica.lag.seconds";

	private static final String PROBE_SQL_DEFAULT = "SELECT 1";
	private static final String PROBE_SQL_ORACLE = "SELECT 1 FROM DUAL";
	private static final String PG_LAG_SQL =
		"SELECT pg_is_in_recovery(), "
			+ "CASE WHEN pg_last_wal_receive_lsn() = pg_last_wal_replay_lsn() THEN 0.0 "
			+ "ELSE COALESCE(EXTRACT(EPOCH FROM (now() - pg_last_xact_replay_timestamp())), 0.0) END";

	private final DataSource dataSource;
	private final ReadReplicaProperties properties;
	private final MeterRegistry meterRegistry;
	private final ConcurrentHashMap<String, ReplicaState> states = new ConcurrentHashMap<>();
	private final Set<String> registeredMetricKeys = ConcurrentHashMap.newKeySet();
	private final AtomicBoolean running = new AtomicBoolean(false);
	private volatile ScheduledExecutorService scheduler;

	private static final class ReplicaState {
		private volatile boolean healthy = true;
		private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
		private final AtomicReference<Double> lagSeconds = new AtomicReference<>(0.0);
	}

	@Autowired
	public ReadReplicaHealthTracker(ObjectProvider<DataSource> dataSourceProvider,
									ReadReplicaProperties properties,
									ObjectProvider<MeterRegistry> meterRegistryProvider) {
		this(dataSourceProvider == null ? null : dataSourceProvider.getIfAvailable(),
			properties,
			meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable());
	}

	ReadReplicaHealthTracker(DataSource dataSource, ReadReplicaProperties properties, MeterRegistry meterRegistry) {
		this.dataSource = dataSource;
		this.properties = properties == null ? new ReadReplicaProperties() : properties;
		this.meterRegistry = meterRegistry;
	}

	/** 判断指定只读副本当前是否健康可用（关闭健康探测时恒返回 true）。 */
	public boolean isHealthy(String key) {
		if (!properties.isHealthCheckEnabled() || key == null || key.isBlank()) {
			return true;
		}
		ReplicaState state = stateOf(key.trim());
		return state.healthy;
	}

	/** 返回指定副本最近一次测得的复制延迟（秒）。 */
	public double lagSeconds(String key) {
		if (key == null || key.isBlank()) {
			return 0.0;
		}
		ReplicaState state = states.get(key.trim());
		return state == null ? 0.0 : state.lagSeconds.get();
	}

	/** 运行时读流量遇到连接/停机异常时立即摘除副本（不等后台探测周期），并由后台探活在恢复后自动回切。 */
	public void markUnhealthy(String key, String reason) {
		if (!properties.isHealthCheckEnabled() || key == null || key.isBlank()) {
			return;
		}
		String trimmed = key.trim();
		ReplicaState state = stateOf(trimmed);
		int threshold = Math.max(1, properties.getHealthFailureThreshold());
		state.consecutiveFailures.accumulateAndGet(threshold, Math::max);
		if (state.healthy) {
			state.healthy = false;
			log.warn("只读副本运行时连接异常，已立即摘除并回落主库/其余副本：key={}, reason={}",
				sanitizeKey(trimmed), reason);
		}
	}

	/** 收紧只读副本 HikariCP 默认 30s 建连超时至配置的短超时（默认 2000ms），绝不触碰 primary 与租户独立库。 */
	void configureReplicaPoolTimeouts() {
		long timeoutMs = properties.getConnectionTimeoutMs();
		if (timeoutMs < 250L || !(dataSource instanceof FlexDataSource flex)) {
			return;
		}
		Map<String, DataSource> dsMap = flex.getDataSourceMap();
		if (dsMap == null || dsMap.isEmpty()) {
			return;
		}
		for (String rawKey : properties.getKeys()) {
			if (rawKey == null || rawKey.isBlank()) {
				continue;
			}
			String key = rawKey.trim();
			if (TenantDataSourceRegistry.DEFAULT_KEY.equals(key)
				|| key.startsWith("tenant_")) {
				continue;
			}
			HikariDataSource hikari = unwrapHikari(dsMap.get(key));
			if (hikari != null && hikari.getConnectionTimeout() > timeoutMs) {
				if (hikari.getValidationTimeout() > timeoutMs) {
					hikari.setValidationTimeout(Math.max(250L, timeoutMs));
				}
				hikari.setConnectionTimeout(timeoutMs);
				log.info("已收紧只读副本 HikariCP 建连超时：key={}, connectionTimeoutMs={}",
					sanitizeKey(key), timeoutMs);
			}
		}
	}

	private static HikariDataSource unwrapHikari(DataSource ds) {
		if (ds == null) {
			return null;
		}
		if (ds instanceof HikariDataSource hikari) {
			return hikari;
		}
		try {
			if (ds.isWrapperFor(HikariDataSource.class)) {
				return ds.unwrap(HikariDataSource.class);
			}
		} catch (SQLException | RuntimeException ignored) {
			// 非 HikariCP 实现跳过
		}
		return null;
	}

	/** 立即探测全部已配置的副本数据源。 */
	public void probeAll() {
		if (!properties.isHealthCheckEnabled() || !(dataSource instanceof FlexDataSource flex)) {
			return;
		}
		Map<String, DataSource> dsMap = flex.getDataSourceMap();
		if (dsMap == null || dsMap.isEmpty()) {
			return;
		}
		Set<String> keysToProbe = new LinkedHashSet<>();
		for (String key : properties.getKeys()) {
			if (key != null && !key.isBlank()) {
				keysToProbe.add(key.trim());
			}
		}
		keysToProbe.addAll(states.keySet());
		for (String key : keysToProbe) {
			DataSource replicaDs = dsMap.get(key);
			if (replicaDs != null) {
				probeReplica(key, replicaDs);
			}
		}
	}

	void probeReplica(String key, DataSource ds) {
		ReplicaState state = stateOf(key);
		int timeoutSec = Math.max(1, properties.getHealthValidationTimeoutSeconds());
		double maxLag = properties.getMaxReplicationLagSeconds();
		try (Connection conn = ds.getConnection()) {
			String product = detectProductName(conn);
			boolean oracleFamily = product.contains("oracle") || product.contains("dm dbms") || product.equals("dm");
			try (Statement stmt = conn.createStatement()) {
				stmt.setQueryTimeout(timeoutSec);
				try (ResultSet rs = stmt.executeQuery(oracleFamily ? PROBE_SQL_ORACLE : PROBE_SQL_DEFAULT)) {
					if (!rs.next()) {
						recordFailure(key, state, null, "SELECT 1 returned empty result");
						return;
					}
				}
			}
			double measuredLag = 0.0;
			if (product.contains("postgresql")) {
				try (Statement lagStmt = conn.createStatement()) {
					lagStmt.setQueryTimeout(timeoutSec);
					try (ResultSet rs = lagStmt.executeQuery(PG_LAG_SQL)) {
						if (rs.next()) {
							boolean inRecovery = rs.getBoolean(1);
							if (inRecovery) {
								measuredLag = Math.max(0.0, rs.getDouble(2));
								if (maxLag > 0 && measuredLag > maxLag) {
									recordFailure(key, state, measuredLag,
										"replication lag " + measuredLag + "s > " + maxLag + "s");
									return;
								}
							}
						}
					}
				}
			}
			recordSuccess(key, state, measuredLag);
		} catch (SQLException | RuntimeException ex) {
			recordFailure(key, state, null, ex.getClass().getSimpleName());
		}
	}

	private String detectProductName(Connection conn) {
		try {
			DatabaseMetaData meta = conn.getMetaData();
			String name = meta == null ? null : meta.getDatabaseProductName();
			return name == null ? "" : name.toLowerCase(Locale.ROOT);
		} catch (SQLException ignored) {
			return "";
		}
	}

	private void recordSuccess(String key, ReplicaState state, double measuredLag) {
		state.consecutiveFailures.set(0);
		state.lagSeconds.set(measuredLag);
		if (!state.healthy) {
			state.healthy = true;
			log.info("只读副本恢复健康并重新加入轮询池：key={}, lagSeconds={}", sanitizeKey(key), measuredLag);
		}
	}

	private void recordFailure(String key, ReplicaState state, Double measuredLag, String reason) {
		if (measuredLag != null) {
			state.lagSeconds.set(measuredLag);
		}
		int threshold = Math.max(1, properties.getHealthFailureThreshold());
		int failures = state.consecutiveFailures.incrementAndGet();
		if (failures >= threshold && state.healthy) {
			state.healthy = false;
			log.warn("只读副本连续 {} 次探测失败，已摘除并回落主库/其余副本：key={}, reason={}",
				failures, sanitizeKey(key), reason);
		}
	}

	private ReplicaState stateOf(String key) {
		ReplicaState state = states.computeIfAbsent(key, k -> new ReplicaState());
		registerMetricsOnce(key, state);
		return state;
	}

	private void registerMetricsOnce(String key, ReplicaState state) {
		if (meterRegistry == null || !registeredMetricKeys.add(key)) {
			return;
		}
		Gauge.builder(METRIC_HEALTHY, state, s -> s.healthy ? 1.0 : 0.0)
			.tag("key", key)
			.description("Read replica health status (1=healthy, 0=unhealthy)")
			.register(meterRegistry);
		Gauge.builder(METRIC_LAG_SECONDS, state, s -> s.lagSeconds.get())
			.tag("key", key)
			.description("Read replica replication lag in seconds")
			.register(meterRegistry);
	}

	private static String sanitizeKey(String key) {
		return key.replace('\r', '_').replace('\n', '_');
	}

	@Override
	public void start() {
		if (!properties.isEnabled() || !properties.isHealthCheckEnabled()) {
			return;
		}
		if (!running.compareAndSet(false, true)) {
			return;
		}
		configureReplicaPoolTimeouts();
		long intervalMs = Math.max(500L, properties.getHealthCheckIntervalMs());
		ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "mugsun-read-replica-health");
			t.setDaemon(true);
			return t;
		});
		this.scheduler = exec;
		exec.scheduleWithFixedDelay(this::probeAllSafe, 0L, intervalMs, TimeUnit.MILLISECONDS);
	}

	private void probeAllSafe() {
		try {
			probeAll();
		} catch (RuntimeException ex) {
			log.debug("只读副本周期探测异常：{}", ex.getClass().getSimpleName());
		}
	}

	@Override
	public void stop() {
		if (!running.compareAndSet(true, false)) {
			return;
		}
		ScheduledExecutorService exec = this.scheduler;
		this.scheduler = null;
		if (exec != null) {
			exec.shutdownNow();
		}
	}

	@Override
	public boolean isRunning() {
		return running.get();
	}
}
