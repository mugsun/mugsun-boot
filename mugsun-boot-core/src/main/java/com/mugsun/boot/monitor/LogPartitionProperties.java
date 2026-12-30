package com.mugsun.boot.monitor;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * PostgreSQL 日志按月分区运维引擎配置（{@code mugsun.log.partition.*}）。
 * <p>默认开启自动探测：仅对 PostgreSQL 中已切换为原生声明式分区表（{@code pg_class.relkind = 'p'}）的目标日志表生效，
 * 普通表与非 PostgreSQL 方言（MySQL/DM8/openGauss/Oracle/SQL Server）自动保持零侵入分批清理。
 */
@Component
@ConfigurationProperties(prefix = "mugsun.log.partition")
public class LogPartitionProperties {

	/** 是否启用 PG 分区自动探测与维护（默认 true） */
	private boolean enabled = true;

	/** 启动与每月维护时预先创建的未来月分区数（默认 3 个月，钳位 [1, 12]） */
	private int prebuildMonths = 3;

	/** 定时维护 cron（默认每日凌晨 02:15 幂等巡检并跨月自动预建） */
	private String cron = "0 15 2 * * ?";

	public boolean isEnabled() {
		return enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	public int getPrebuildMonths() {
		return Math.max(1, Math.min(12, prebuildMonths));
	}

	public void setPrebuildMonths(int prebuildMonths) {
		this.prebuildMonths = prebuildMonths;
	}

	public String getCron() {
		return cron;
	}

	public void setCron(String cron) {
		this.cron = cron;
	}
}
