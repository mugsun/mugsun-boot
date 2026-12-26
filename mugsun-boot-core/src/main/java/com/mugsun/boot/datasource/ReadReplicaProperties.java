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
}
