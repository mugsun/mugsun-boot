package com.mugsun.boot.datasource;

import com.mugsun.boot.tenant.TenantContext;
import com.mybatisflex.core.datasource.DataSourceKey;
import com.mybatisflex.core.datasource.FlexDataSource;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 声明式读写分离切面（{@link ReadOnly}）：排在 {@link TenantRoutedAspect}（Order=0）之后，
 * 安全与 {@code @TenantRouted} 共存：
 * <ol>
 *   <li>未开启副本开关、未注册副本池或处于 {@link ReadOnlyContext#forcePrimary} 作用域时直通主库；</li>
 *   <li>当前租户启用了独立库/Schema（或外层已压栈非主库键如 {@code tenant_*} / {@code track}）时绝不劫持到主库副本，防止跨租户串库；</li>
 *   <li>当前处于可写事务时保持主库，确保写后读一致性；</li>
 *   <li>满足全部条件时按指定副本键或轮询策略压入 {@link DataSourceKey}，{@code finally} 精确弹栈。</li>
 * </ol>
 */
@Aspect
@Component
@Order(1)
public class ReadOnlyReplicaAspect {

	private final DataSource dataSource;
	private final ReadReplicaProperties properties;
	private final TenantDataSourceRegistry tenantRegistry;
	private final AtomicInteger roundRobin = new AtomicInteger(0);

	@Autowired
	public ReadOnlyReplicaAspect(ObjectProvider<DataSource> dataSourceProvider,
								 ReadReplicaProperties properties,
								 ObjectProvider<TenantDataSourceRegistry> tenantRegistryProvider) {
		this(dataSourceProvider == null ? null : dataSourceProvider.getIfAvailable(),
			properties,
			tenantRegistryProvider == null ? null : tenantRegistryProvider.getIfAvailable());
	}

	ReadOnlyReplicaAspect(DataSource dataSource, ReadReplicaProperties properties,
						  TenantDataSourceRegistry tenantRegistry) {
		this.dataSource = dataSource;
		this.properties = properties == null ? new ReadReplicaProperties() : properties;
		this.tenantRegistry = tenantRegistry;
	}

	@Around("@within(com.mugsun.boot.datasource.ReadOnly) || @annotation(com.mugsun.boot.datasource.ReadOnly)")
	public Object route(ProceedingJoinPoint pjp) throws Throwable {
		ReadOnly annotation = resolveAnnotation(pjp);
		String targetKey = selectReplicaKey(annotation == null ? "" : annotation.replica());
		if (targetKey == null) {
			return pjp.proceed();
		}
		DataSourceKey.use(targetKey);
		ReadOnlyContext.enterReadOnly();
		try {
			return pjp.proceed();
		} finally {
			ReadOnlyContext.exitReadOnly();
			DataSourceKey.clear();
		}
	}

	/** 解析本次应路由的只读副本键；不满足安全前提或无可用副本时返回 null（无感回落主库/当前源）。 */
	String selectReplicaKey(String requestedReplica) {
		if (!properties.isEnabled() || ReadOnlyContext.isPrimaryForced()) {
			return null;
		}
		if (!(dataSource instanceof FlexDataSource flex)) {
			return null;
		}
		if (properties.isRespectTransaction()
			&& TransactionSynchronizationManager.isActualTransactionActive()
			&& !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
			return null;
		}
		if (properties.isHonorTenantRoute()) {
			String currentKey = DataSourceKey.get();
			if (currentKey != null && !currentKey.isBlank()
				&& !TenantDataSourceRegistry.DEFAULT_KEY.equals(currentKey)) {
				return null;
			}
			if (tenantRegistry != null) {
				String resolved = tenantRegistry.resolveDsKey(TenantContext.current());
				if (!TenantDataSourceRegistry.DEFAULT_KEY.equals(resolved)) {
					return null;
				}
			}
		}
		Map<String, DataSource> dsMap = flex.getDataSourceMap();
		if (dsMap == null || dsMap.isEmpty()) {
			return null;
		}
		if (requestedReplica != null && !requestedReplica.isBlank()) {
			String trimmed = requestedReplica.trim();
			return dsMap.containsKey(trimmed) ? trimmed : null;
		}
		List<String> available = new ArrayList<>();
		for (String key : properties.getKeys()) {
			if (key != null && !key.isBlank() && dsMap.containsKey(key.trim())) {
				available.add(key.trim());
			}
		}
		if (available.isEmpty()) {
			return null;
		}
		int idx = Math.floorMod(roundRobin.getAndIncrement(), available.size());
		return available.get(idx);
	}

	private ReadOnly resolveAnnotation(ProceedingJoinPoint pjp) {
		if (pjp.getSignature() instanceof MethodSignature ms) {
			Method method = ms.getMethod();
			ReadOnly onMethod = AnnotatedElementUtils.findMergedAnnotation(method, ReadOnly.class);
			if (onMethod != null) {
				return onMethod;
			}
		}
		Object target = pjp.getTarget();
		return target == null ? null : AnnotatedElementUtils.findMergedAnnotation(target.getClass(), ReadOnly.class);
	}
}
