package com.mugsun.boot.config;

import com.mugsun.boot.cache.ReplicaInvalidations;
import com.mugsun.boot.common.tx.AfterCommit;
import com.mugsun.boot.cache.ReplicaInvalidations.Topic;
import org.springframework.beans.factory.annotation.Autowired;
import com.mugsun.boot.datascope.DataScopeRuleIndex;
import com.mugsun.boot.datascope.spi.DataScopeLookupPort;
import com.mugsun.boot.datascope.spi.DataScopeRule;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 启动后把启用中的数据权限规则装进内存，查询时不再查库。
 */
@Component
@Order(20)
public class DataScopeRuleLoader implements CommandLineRunner {

	private final DataScopeLookupPort lookupPort;

	private final ReplicaInvalidations invalidations;

	public DataScopeRuleLoader(DataScopeLookupPort lookupPort) {
		this(lookupPort, ReplicaInvalidations.local());
	}

	@Autowired
	public DataScopeRuleLoader(DataScopeLookupPort lookupPort,
			ReplicaInvalidations invalidations) {
		this.invalidations = invalidations;
		this.lookupPort = lookupPort;
		invalidations.subscribe(this::invalidate);
	}

	@Override
	public void run(String... args) {
		reload();
	}

	private final java.util.concurrent.locks.ReentrantLock refresh = new java.util.concurrent.locks.ReentrantLock();

	public void changed() {
		invalidations.publish(Topic.DATA_SCOPE, "");
	}

	private void invalidate(Topic topic, String id) {
		if (topic == Topic.DATA_SCOPE || topic == Topic.CATCH_UP) {
			reload();
		}
	}

	@org.springframework.scheduling.annotation.Scheduled(initialDelay = 60000, fixedDelay = 60000)
	public void reload() {
		AfterCommit.execute(this::refreshCommitted);
	}

	private void refreshCommitted() {
		refresh.lock();
		try {
			loadSnapshot();
		} finally {
			refresh.unlock();
		}
	}

	private void loadSnapshot() {
		List<DataScopeRule> rows = lookupPort.listEnabledRules();
		if (rows == null) {
			// 没加载到（远端实现返回 null 表示这次没取到）：保持未加载态，引擎拒绝放行
			return;
		}
		DataScopeRuleIndex.replace(rows.stream()
			.map(row -> new DataScopeRuleIndex.Hit(
				row.tableName(), row.deptColumn(), row.userColumn(),
				row.scopeType() == null ? 1 : row.scopeType()))
			.toList());
	}
}
