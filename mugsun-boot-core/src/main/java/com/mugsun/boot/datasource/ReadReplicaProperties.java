package com.mugsun.boot.datasource;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 主从只读副本路由配置：副本数据源本身按 MyBatis-Flex 标准在 {@code mybatis-flex.datasource.<key>} 声明，
 * 此处仅登记参与 {@link ReadOnly} 自动分流的副本键列表与安全守卫开关。
 */
@Component
@ConfigurationProperties(prefix = "mugsun.datasource.read-replica")
public class ReadReplicaProperties {

	/** 是否开启 @ReadOnly 自动路由至副本（默认关闭，零额外开销） */
	private boolean enabled = false;

	/** 参与轮询的只读副本数据源键（须与 mybatis-flex.datasource.* 中的键一致） */
	private List<String> keys = new ArrayList<>();

	/** 存在租户独立库/Schema（@TenantRouted 或 tenant_* 路由键）时保持租户库不切主库只读副本，严防跨租户串库 */
	private boolean honorTenantRoute = true;

	/** 存在非只读活动事务时保持主库，确保写后读一致性（read-your-own-writes） */
	private boolean respectTransaction = true;

	/** 是否启用写后即读主库粘滞窗口（仅在 enabled=true 且 writeStickyMs > 0 时生效） */
	private boolean writeStickyEnabled = true;

	/** 写后即读粘滞主库窗口（毫秒，默认 2000ms；<= 0 关闭） */
	private long writeStickyMs = 2_000L;

	/** 是否启用副本主动健康探测与复制延迟校验 */
	private boolean healthCheckEnabled = true;

	/** 副本健康探测周期（毫秒，默认 5000ms） */
	private long healthCheckIntervalMs = 5_000L;

	/** 连续探测失败达到该次数后自动摘除副本（默认 2 次） */
	private int healthFailureThreshold = 2;

	/** PostgreSQL 从库允许的最大复制延迟（秒，默认 5.0 秒） */
	private double maxReplicationLagSeconds = 5.0;

	/** 单次探测查询超时（秒，默认 2 秒） */
	private int healthValidationTimeoutSeconds = 2;

	/** 只读副本 HikariCP 建连超时上限（毫秒，默认 2000ms），避免从库突发停机时阻塞 30s 才摘除 */
	private long connectionTimeoutMs = 2_000L;

	/** 从库连接瞬断/停机时是否自动摘除副本并单次降级重试主库（仅限幂等 @ReadOnly 读方法，默认开启） */
	private boolean fallbackToPrimaryOnError = true;

	public boolean isEnabled() {
		return enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	public List<String> getKeys() {
		return keys;
	}

	public void setKeys(List<String> keys) {
		this.keys = keys == null ? new ArrayList<>() : new ArrayList<>(keys);
	}

	public boolean isHonorTenantRoute() {
		return honorTenantRoute;
	}

	public void setHonorTenantRoute(boolean honorTenantRoute) {
		this.honorTenantRoute = honorTenantRoute;
	}

	public boolean isRespectTransaction() {
		return respectTransaction;
	}

	public void setRespectTransaction(boolean respectTransaction) {
		this.respectTransaction = respectTransaction;
	}

	public boolean isWriteStickyEnabled() {
		return writeStickyEnabled;
	}

	public void setWriteStickyEnabled(boolean writeStickyEnabled) {
		this.writeStickyEnabled = writeStickyEnabled;
	}

	public long getWriteStickyMs() {
		return writeStickyMs;
	}

	public void setWriteStickyMs(long writeStickyMs) {
		this.writeStickyMs = writeStickyMs;
	}

	public boolean isWriteStickyEffective() {
		return enabled && writeStickyEnabled && writeStickyMs > 0;
	}

	public boolean isHealthCheckEnabled() {
		return healthCheckEnabled;
	}

	public void setHealthCheckEnabled(boolean healthCheckEnabled) {
		this.healthCheckEnabled = healthCheckEnabled;
	}

	public long getHealthCheckIntervalMs() {
		return healthCheckIntervalMs;
	}

	public void setHealthCheckIntervalMs(long healthCheckIntervalMs) {
		this.healthCheckIntervalMs = healthCheckIntervalMs;
	}

	public int getHealthFailureThreshold() {
		return healthFailureThreshold;
	}

	public void setHealthFailureThreshold(int healthFailureThreshold) {
		this.healthFailureThreshold = healthFailureThreshold;
	}

	public double getMaxReplicationLagSeconds() {
		return maxReplicationLagSeconds;
	}

	public void setMaxReplicationLagSeconds(double maxReplicationLagSeconds) {
		this.maxReplicationLagSeconds = maxReplicationLagSeconds;
	}

	public int getHealthValidationTimeoutSeconds() {
		return healthValidationTimeoutSeconds;
	}

	public void setHealthValidationTimeoutSeconds(int healthValidationTimeoutSeconds) {
		this.healthValidationTimeoutSeconds = healthValidationTimeoutSeconds;
	}

	public long getConnectionTimeoutMs() {
		return connectionTimeoutMs;
	}

	public void setConnectionTimeoutMs(long connectionTimeoutMs) {
		this.connectionTimeoutMs = connectionTimeoutMs;
	}

	public boolean isFallbackToPrimaryOnError() {
		return fallbackToPrimaryOnError;
	}

	public void setFallbackToPrimaryOnError(boolean fallbackToPrimaryOnError) {
		this.fallbackToPrimaryOnError = fallbackToPrimaryOnError;
	}
}
