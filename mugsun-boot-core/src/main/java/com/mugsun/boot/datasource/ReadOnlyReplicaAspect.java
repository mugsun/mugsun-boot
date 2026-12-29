package com.mugsun.boot.datasource;

import com.mugsun.boot.tenant.TenantContext;
import com.mybatisflex.core.datasource.DataSourceKey;
import com.mybatisflex.core.datasource.FlexDataSource;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.io.EOFException;
import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientConnectionException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 声明式读写分离切面（{@link ReadOnly}）：排在 {@link TenantRoutedAspect}（Order=0）之后，
 * 安全与 {@code @TenantRouted} 共存：
 * <ol>
 *   <li>未开启副本开关、未注册副本池或处于 {@link ReadOnlyContext#forcePrimary} 作用域时直通主库；</li>
 *   <li>当前租户启用了独立库/Schema（或外层已压栈非主库键如 {@code tenant_*} / {@code track}）时绝不劫持到主库副本，防止跨租户串库；</li>
 *   <li>目标方法/类声明了非只读 {@link Transactional} 或当前处于可写事务时保持主库，防止写事务误落从库；</li>
 *   <li>按 {@link ReadReplicaHealthTracker} 过滤不健康或延迟超阈值的副本，全部不健康时无感回落主库；</li>
 *   <li>满足全部条件时按指定副本键或轮询策略压入 {@link DataSourceKey}，{@code finally} 精确弹栈。</li>
 * </ol>
 */
@Aspect
@Component
@Order(1)
public class ReadOnlyReplicaAspect {

	private static final Logger log = LoggerFactory.getLogger(ReadOnlyReplicaAspect.class);
	private static final String JAKARTA_TRANSACTIONAL = "jakarta.transaction.Transactional";
	private static final int MAX_CAUSE_DEPTH = 16;

	private final DataSource dataSource;
	private final ReadReplicaProperties properties;
	private final TenantDataSourceRegistry tenantRegistry;
	private final ReadReplicaHealthTracker healthTracker;
	private final AtomicInteger roundRobin = new AtomicInteger(0);

	@Autowired
	public ReadOnlyReplicaAspect(ObjectProvider<DataSource> dataSourceProvider,
								 ReadReplicaProperties properties,
								 ObjectProvider<TenantDataSourceRegistry> tenantRegistryProvider,
								 ObjectProvider<ReadReplicaHealthTracker> healthTrackerProvider) {
		this(dataSourceProvider == null ? null : dataSourceProvider.getIfAvailable(),
			properties,
			tenantRegistryProvider == null ? null : tenantRegistryProvider.getIfAvailable(),
			healthTrackerProvider == null ? null : healthTrackerProvider.getIfAvailable());
	}

	ReadOnlyReplicaAspect(ObjectProvider<DataSource> dataSourceProvider,
						  ReadReplicaProperties properties,
						  ObjectProvider<TenantDataSourceRegistry> tenantRegistryProvider) {
		this(dataSourceProvider, properties, tenantRegistryProvider, null);
	}

	ReadOnlyReplicaAspect(DataSource dataSource, ReadReplicaProperties properties,
						  TenantDataSourceRegistry tenantRegistry) {
		this(dataSource, properties, tenantRegistry, null);
	}

	ReadOnlyReplicaAspect(DataSource dataSource, ReadReplicaProperties properties,
						  TenantDataSourceRegistry tenantRegistry,
						  ReadReplicaHealthTracker healthTracker) {
		this.dataSource = dataSource;
		this.properties = properties == null ? new ReadReplicaProperties() : properties;
		this.tenantRegistry = tenantRegistry;
		this.healthTracker = healthTracker;
	}

	@Around("within(com.mugsun..*) && (@within(com.mugsun.boot.datasource.ReadOnly) || @annotation(com.mugsun.boot.datasource.ReadOnly))")
	public Object route(ProceedingJoinPoint pjp) throws Throwable {
		Method specificMethod = resolveSpecificMethod(pjp);
		Class<?> targetClass = pjp.getTarget() == null ? null : pjp.getTarget().getClass();
		boolean writableTxDeclared = isWritableTransactionalDeclared(specificMethod, targetClass);
		ReadOnly annotation = resolveAnnotation(specificMethod, targetClass);
		String targetKey = selectReplicaKey(annotation == null ? "" : annotation.replica(), writableTxDeclared);
		if (targetKey == null) {
			return pjp.proceed();
		}
		boolean outerTxActive = TransactionSynchronizationManager.isActualTransactionActive();
		boolean replicaActive = true;
		DataSourceKey.use(targetKey);
		ReadOnlyContext.enterReadOnly();
		try {
			return pjp.proceed();
		} catch (Throwable ex) {
			if (!outerTxActive && properties.isFallbackToPrimaryOnError() && isReplicaConnectionFailure(ex)) {
				if (healthTracker != null) {
					healthTracker.markUnhealthy(targetKey, ex.getClass().getSimpleName());
				}
				ReadOnlyContext.exitReadOnly();
				DataSourceKey.clear();
				replicaActive = false;
				log.warn("只读副本 {} 连接异常（{}），本次幂等读请求已无感降级重试主库",
					targetKey, ex.getClass().getSimpleName());
				return retryOnPrimary(pjp);
			}
			throw ex;
		} finally {
			if (replicaActive) {
				ReadOnlyContext.exitReadOnly();
				DataSourceKey.clear();
			}
		}
	}

	private Object retryOnPrimary(ProceedingJoinPoint pjp) throws Throwable {
		AtomicReference<Throwable> failure = new AtomicReference<>();
		Object result = ReadOnlyContext.forcePrimary(() -> {
			DataSourceKey.use(TenantDataSourceRegistry.DEFAULT_KEY);
			try {
				return pjp.proceed();
			} catch (Throwable t) {
				failure.set(t);
				return null;
			} finally {
				DataSourceKey.clear();
			}
		});
		if (failure.get() != null) {
			throw failure.get();
		}
		return result;
	}

	static boolean isReplicaConnectionFailure(Throwable ex) {
		Throwable cur = ex;
		for (int depth = 0; cur != null && depth < MAX_CAUSE_DEPTH; depth++) {
			if (cur instanceof CannotGetJdbcConnectionException
				|| cur instanceof DataAccessResourceFailureException
				|| cur instanceof SQLTransientConnectionException
				|| cur instanceof SQLNonTransientConnectionException
				|| cur instanceof SQLRecoverableException
				|| cur instanceof ConnectException
				|| cur instanceof SocketException
				|| cur instanceof SocketTimeoutException
				|| cur instanceof UnknownHostException
				|| cur instanceof EOFException) {
				return true;
			}
			if (cur instanceof SQLException sqlEx) {
				String state = sqlEx.getSQLState();
				if (state != null && (state.startsWith("08")
					|| "57P01".equals(state) || "57P02".equals(state) || "57P03".equals(state))) {
					return true;
				}
			}
			Throwable next = cur.getCause();
			if (next == cur) {
				break;
			}
			cur = next;
		}
		return false;
	}

	/** 解析本次应路由的只读副本键；不满足安全前提或无可用副本时返回 null（无感回落主库/当前源）。 */
	String selectReplicaKey(String requestedReplica) {
		return selectReplicaKey(requestedReplica, false);
	}

	String selectReplicaKey(String requestedReplica, boolean writableTxDeclared) {
		if (!properties.isEnabled() || ReadOnlyContext.isPrimaryForced()) {
			return null;
		}
		if (!(dataSource instanceof FlexDataSource flex)) {
			return null;
		}
		if (properties.isRespectTransaction()) {
			if (writableTxDeclared) {
				return null;
			}
			if (TransactionSynchronizationManager.isActualTransactionActive()
				&& !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
				return null;
			}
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
			return dsMap.containsKey(trimmed) && isReplicaHealthy(trimmed) ? trimmed : null;
		}
		List<String> available = new ArrayList<>();
		for (String key : properties.getKeys()) {
			if (key == null || key.isBlank()) {
				continue;
			}
			String trimmed = key.trim();
			if (dsMap.containsKey(trimmed) && isReplicaHealthy(trimmed)) {
				available.add(trimmed);
			}
		}
		if (available.isEmpty()) {
			return null;
		}
		int idx = Math.floorMod(roundRobin.getAndIncrement(), available.size());
		return available.get(idx);
	}

	private boolean isReplicaHealthy(String key) {
		return healthTracker == null || healthTracker.isHealthy(key);
	}

	private Method resolveSpecificMethod(ProceedingJoinPoint pjp) {
		if (!(pjp.getSignature() instanceof MethodSignature ms)) {
			return null;
		}
		Method method = ms.getMethod();
		Object target = pjp.getTarget();
		if (target == null || method == null) {
			return method;
		}
		return AopUtils.getMostSpecificMethod(method, target.getClass());
	}

	static boolean isWritableTransactionalDeclared(Method method, Class<?> targetClass) {
		return isWritableTransactionalDeclared(method, targetClass, JAKARTA_TRANSACTIONAL);
	}

	static boolean isWritableTransactionalDeclared(Method method, Class<?> targetClass, String extraTxAnnotationName) {
		if (method != null) {
			Transactional methodTx = AnnotatedElementUtils.findMergedAnnotation(method, Transactional.class);
			if (methodTx != null) {
				return !methodTx.readOnly();
			}
			if (hasAnnotationNamed(method, extraTxAnnotationName)) {
				return true;
			}
		}
		if (targetClass != null) {
			Transactional classTx = AnnotatedElementUtils.findMergedAnnotation(targetClass, Transactional.class);
			if (classTx != null) {
				return !classTx.readOnly();
			}
			if (hasAnnotationNamed(targetClass, extraTxAnnotationName)) {
				return true;
			}
		}
		return false;
	}

	private static boolean hasAnnotationNamed(AnnotatedElement element, String annotationName) {
		for (Annotation ann : element.getAnnotations()) {
			if (annotationName.equals(ann.annotationType().getName())) {
				return true;
			}
		}
		return false;
	}

	private ReadOnly resolveAnnotation(Method specificMethod, Class<?> targetClass) {
		if (specificMethod != null) {
			ReadOnly onSpecific = AnnotatedElementUtils.findMergedAnnotation(specificMethod, ReadOnly.class);
			if (onSpecific != null) {
				return onSpecific;
			}
		}
		return targetClass == null ? null : AnnotatedElementUtils.findMergedAnnotation(targetClass, ReadOnly.class);
	}
}
