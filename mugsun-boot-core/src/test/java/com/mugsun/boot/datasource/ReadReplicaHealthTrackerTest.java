package com.mugsun.boot.datasource;

import com.mybatisflex.core.datasource.FlexDataSource;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * RW-V4 副本主动健康探测与复制延迟熔断（{@link ReadReplicaHealthTracker}）TDD 单测：
 * 覆盖 SELECT 1 探测、PG 复制延迟超阈值摘除、连续失败阈值、全部不健康无感回落主库、
 * 恢复后自动回切以及 Micrometer 指标暴露。
 */
class ReadReplicaHealthTrackerTest {

	private DataSource mockReplicaDataSource(boolean postgres, AtomicBoolean reachable,
											 AtomicBoolean inRecovery, AtomicReference<Double> lagSec) throws Exception {
		DataSource ds = mock(DataSource.class);
		when(ds.getConnection()).thenAnswer(inv -> {
			if (!reachable.get()) {
				throw new SQLException("connection refused");
			}
			Connection conn = mock(Connection.class);
			DatabaseMetaData meta = mock(DatabaseMetaData.class);
			when(meta.getDatabaseProductName()).thenReturn(postgres ? "PostgreSQL" : "MySQL");
			when(conn.getMetaData()).thenReturn(meta);
			Statement stmt = mock(Statement.class);
			when(conn.createStatement()).thenReturn(stmt);
			when(stmt.executeQuery(anyString())).thenAnswer(qInv -> {
				String sql = qInv.getArgument(0, String.class);
				ResultSet rs = mock(ResultSet.class);
				if (sql.contains("pg_is_in_recovery")) {
					when(rs.next()).thenReturn(true);
					when(rs.getBoolean(1)).thenReturn(inRecovery.get());
					when(rs.getDouble(2)).thenReturn(lagSec.get());
				} else {
					when(rs.next()).thenReturn(true);
					when(rs.getInt(1)).thenReturn(1);
				}
				return rs;
			});
			return conn;
		});
		return ds;
	}

	@Test
	@DisplayName("连续失败达到阈值自动摘除不健康副本，全部不健康回落主库，恢复后自动回切，并暴露 Micrometer 指标")
	void evictsAfterConsecutiveFailuresFallsBackToPrimaryAndRecoversWithMetrics() throws Exception {
		AtomicBoolean r1Reachable = new AtomicBoolean(true);
		AtomicBoolean r2Reachable = new AtomicBoolean(true);
		AtomicBoolean r1Recovery = new AtomicBoolean(true);
		AtomicBoolean r2Recovery = new AtomicBoolean(true);
		AtomicReference<Double> r1Lag = new AtomicReference<>(0.2);
		AtomicReference<Double> r2Lag = new AtomicReference<>(0.4);

		DataSource primary = mock(DataSource.class);
		DataSource r1 = mockReplicaDataSource(true, r1Reachable, r1Recovery, r1Lag);
		DataSource r2 = mockReplicaDataSource(true, r2Reachable, r2Recovery, r2Lag);

		Map<String, DataSource> dsMap = new LinkedHashMap<>();
		dsMap.put("primary", primary);
		dsMap.put("replica1", r1);
		dsMap.put("replica2", r2);
		FlexDataSource flex = mock(FlexDataSource.class);
		when(flex.getDataSourceMap()).thenReturn(dsMap);

		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(true);
		props.setKeys(List.of("replica1", "replica2"));
		props.setHealthCheckEnabled(true);
		props.setHealthFailureThreshold(2);
		props.setMaxReplicationLagSeconds(5.0);

		SimpleMeterRegistry registry = new SimpleMeterRegistry();
		ReadReplicaHealthTracker tracker = new ReadReplicaHealthTracker(flex, props, registry);
		ReadOnlyReplicaAspect aspect = new ReadOnlyReplicaAspect(flex, props, null, tracker);

		// 初始探测：均健康，指标上报 1.0 与真实延迟
		tracker.probeAll();
		assertThat(tracker.isHealthy("replica1")).isTrue();
		assertThat(tracker.isHealthy("replica2")).isTrue();
		Gauge g1 = registry.find(ReadReplicaHealthTracker.METRIC_HEALTHY).tag("key", "replica1").gauge();
		Gauge lag1 = registry.find(ReadReplicaHealthTracker.METRIC_LAG_SECONDS).tag("key", "replica1").gauge();
		assertThat(g1).isNotNull();
		assertThat(g1.value()).isEqualTo(1.0);
		assertThat(lag1).isNotNull();
		assertThat(lag1.value()).isEqualTo(0.2);

		// replica1 宕机 1 次 -> 尚未达阈值 2，仍保持健康（防偶发抖动误摘）
		r1Reachable.set(false);
		tracker.probeAll();
		assertThat(tracker.isHealthy("replica1")).isTrue();

		// replica1 连续失败 2 次 -> 自动摘除，切面轮询仅路由到 replica2
		tracker.probeAll();
		assertThat(tracker.isHealthy("replica1")).isFalse();
		assertThat(g1.value()).isEqualTo(0.0);
		assertThat(aspect.selectReplicaKey("")).isEqualTo("replica2");
		assertThat(aspect.selectReplicaKey("")).isEqualTo("replica2");
		assertThat(aspect.selectReplicaKey("replica1")).isNull();

		// replica2 复制延迟飙升至 12.5s (> 5.0s) 连续 2 次 -> replica2 也被摘除，全部不健康回落主库 (null)
		r2Lag.set(12.5);
		tracker.probeAll();
		assertThat(tracker.isHealthy("replica2")).isTrue();
		tracker.probeAll();
		assertThat(tracker.isHealthy("replica2")).isFalse();
		assertThat(registry.find(ReadReplicaHealthTracker.METRIC_LAG_SECONDS).tag("key", "replica2").gauge().value())
			.isEqualTo(12.5);
		assertThat(aspect.selectReplicaKey("")).isNull();

		// replica1 恢复在线（延迟 0.1s）-> 单次成功探测即自动回切，指标恢复为 1.0
		r1Reachable.set(true);
		r1Lag.set(0.1);
		tracker.probeAll();
		assertThat(tracker.isHealthy("replica1")).isTrue();
		assertThat(g1.value()).isEqualTo(1.0);
		assertThat(lag1.value()).isEqualTo(0.1);
		assertThat(aspect.selectReplicaKey("")).isEqualTo("replica1");
	}

	@Test
	@DisplayName("P1-RW-1: 启动探活时自动将只读副本 HikariDataSource 默认 30s connectionTimeout 收紧至 2000ms，绝不触碰 primary 主库")
	void tightensReplicaHikariConnectionTimeoutWithoutTouchingPrimary() {
		com.zaxxer.hikari.HikariDataSource primary = new com.zaxxer.hikari.HikariDataSource();
		com.zaxxer.hikari.HikariDataSource replica = new com.zaxxer.hikari.HikariDataSource();
		assertThat(primary.getConnectionTimeout()).isEqualTo(30_000L);
		assertThat(replica.getConnectionTimeout()).isEqualTo(30_000L);

		Map<String, DataSource> dsMap = new LinkedHashMap<>();
		dsMap.put("primary", primary);
		dsMap.put("replica1", replica);
		FlexDataSource flex = mock(FlexDataSource.class);
		when(flex.getDataSourceMap()).thenReturn(dsMap);

		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(true);
		props.setKeys(List.of("replica1"));
		props.setHealthCheckEnabled(true);

		ReadReplicaHealthTracker tracker = new ReadReplicaHealthTracker(flex, props, null);
		tracker.configureReplicaPoolTimeouts();

		assertThat(replica.getConnectionTimeout()).isEqualTo(2_000L);
		assertThat(replica.getValidationTimeout()).isLessThanOrEqualTo(2_000L);
		assertThat(primary.getConnectionTimeout()).isEqualTo(30_000L);
	}
}
