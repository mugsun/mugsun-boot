package com.mugsun.boot.datasource;

import com.mugsun.boot.tenant.TenantContext;
import com.mybatisflex.core.datasource.DataSourceKey;
import com.mybatisflex.core.datasource.FlexDataSource;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.reflect.MethodSignature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 声明式 {@link ReadOnly} 读写分离路由切面单测：覆盖轮询负载均衡、指定副本、
 * {@code @TenantRouted} 租户独立库兼容、可写事务保护、{@code forcePrimary} 逃生口与异常弹栈。
 */
class ReadOnlyReplicaAspectTest {

	@AfterEach
	void cleanup() {
		while (DataSourceKey.get() != null) {
			DataSourceKey.clear();
		}
		TenantContext.clear();
		TransactionSynchronizationManager.setActualTransactionActive(false);
		TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
	}

	static class SampleService {
		@ReadOnly
		public String queryDefault() {
			return "ok";
		}

		@ReadOnly(replica = "analytics")
		public String queryNamed() {
			return "analytics";
		}
	}

	@ReadOnly(replica = "analytics")
	static class ClassAnnotatedService {
		public String queryClassLevel() {
			return "ok";
		}

		@Transactional
		public String writeInsideReadOnlyClass() {
			return "write";
		}
	}

	static class TransactionalConflictService {
		@ReadOnly
		@Transactional
		public String readOnlyWithWriteTx() {
			return "write";
		}

		@ReadOnly
		@Transactional(readOnly = true)
		public String readOnlyWithReadOnlyTx() {
			return "read";
		}
	}

	@Transactional
	static class ClassWritableTxService {
		@ReadOnly
		public String readInsideClassWriteTx() {
			return "write";
		}

		@ReadOnly
		@Transactional(readOnly = true)
		public String readOverrideWithReadOnlyTx() {
			return "read";
		}
	}

	@Transactional(readOnly = true)
	static class ClassReadOnlyTxService {
		@ReadOnly
		public String readInsideClassReadOnlyTx() {
			return "read";
		}
	}

	@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
	@interface ExtraTxMarker {
	}

	static class ExtraTxMethodService {
		@ExtraTxMarker
		public String writeMethod() {
			return "write";
		}
	}

	@ExtraTxMarker
	static class ExtraTxClassService {
		public String writeClass() {
			return "write";
		}
	}

	interface PlainQueryApi {
		String query();
	}

	static class AnalyticsQueryImpl implements PlainQueryApi {
		@Override
		@ReadOnly(replica = "analytics")
		public String query() {
			return "analytics";
		}
	}

	private ProceedingJoinPoint joinPointFor(Object target, String methodName, Runnable body) throws Throwable {
		ProceedingJoinPoint pjp = mock(ProceedingJoinPoint.class);
		MethodSignature sig = mock(MethodSignature.class);
		Method m = target.getClass().getMethod(methodName);
		when(sig.getMethod()).thenReturn(m);
		when(pjp.getSignature()).thenReturn(sig);
		when(pjp.getTarget()).thenReturn(target);
		when(pjp.proceed()).thenAnswer(inv -> {
			body.run();
			return "ok";
		});
		return pjp;
	}

	private FlexDataSource flexWithReplicas(String... replicas) {
		java.util.Map<String, DataSource> dsMap = new java.util.LinkedHashMap<>();
		dsMap.put("primary", mock(DataSource.class));
		for (String r : replicas) {
			dsMap.put(r, mock(DataSource.class));
		}
		FlexDataSource flex = mock(FlexDataSource.class);
		when(flex.getDataSourceMap()).thenReturn(dsMap);
		return flex;
	}

	private ProceedingJoinPoint joinPoint(String methodName, Runnable body) throws Throwable {
		ProceedingJoinPoint pjp = mock(ProceedingJoinPoint.class);
		MethodSignature sig = mock(MethodSignature.class);
		Method m = SampleService.class.getMethod(methodName);
		when(sig.getMethod()).thenReturn(m);
		when(pjp.getSignature()).thenReturn(sig);
		when(pjp.getTarget()).thenReturn(new SampleService());
		when(pjp.proceed()).thenAnswer(inv -> {
			body.run();
			return "ok";
		});
		return pjp;
	}

	@Test
	@DisplayName("默认关闭或未配置副本时无感回落主库，不压栈 DataSourceKey")
	void disabledOrEmptyFallsBackToPrimary() throws Throwable {
		FlexDataSource flex = flexWithReplicas("replica1");
		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(false);
		props.setKeys(List.of("replica1"));

		ReadOnlyReplicaAspect aspect = new ReadOnlyReplicaAspect(flex, props, null);
		AtomicReference<String> seenKey = new AtomicReference<>();
		Object ret = aspect.route(joinPoint("queryDefault", () -> seenKey.set(DataSourceKey.get())));

		assertThat(ret).isEqualTo("ok");
		assertThat(seenKey.get()).isNull();
		assertThat(ReadOnlyContext.isReadOnlyActive()).isFalse();

		// 非 FlexDataSource / 空 dsMap / 空 keys 均安全返回 null
		ReadReplicaProperties enabledProps = new ReadReplicaProperties();
		enabledProps.setEnabled(true);
		enabledProps.setKeys(List.of("replica1"));
		assertThat(new ReadOnlyReplicaAspect(mock(DataSource.class), enabledProps, null).selectReplicaKey("")).isNull();
		FlexDataSource emptyFlex = mock(FlexDataSource.class);
		when(emptyFlex.getDataSourceMap()).thenReturn(java.util.Map.of());
		assertThat(new ReadOnlyReplicaAspect(emptyFlex, enabledProps, null).selectReplicaKey("")).isNull();
		ReadReplicaProperties noKeys = new ReadReplicaProperties();
		noKeys.setEnabled(true);
		noKeys.setKeys(List.of("unknown"));
		assertThat(new ReadOnlyReplicaAspect(flex, noKeys, null).selectReplicaKey("")).isNull();
	}

	@Test
	@DisplayName("ObjectProvider 构造器、类级别 @ReadOnly 与 primary/空白当前键兼容路由")
	@SuppressWarnings("unchecked")
	void objectProviderConstructorAndClassLevelReadOnlyWork() throws Throwable {
		FlexDataSource flex = flexWithReplicas("replica1", "analytics");
		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(true);
		props.setKeys(List.of("replica1"));

		org.springframework.beans.factory.ObjectProvider<DataSource> dsProvider = mock(org.springframework.beans.factory.ObjectProvider.class);
		when(dsProvider.getIfAvailable()).thenReturn(flex);
		org.springframework.beans.factory.ObjectProvider<TenantDataSourceRegistry> regProvider = mock(org.springframework.beans.factory.ObjectProvider.class);
		when(regProvider.getIfAvailable()).thenReturn(null);

		ReadOnlyReplicaAspect aspect = new ReadOnlyReplicaAspect(dsProvider, props, regProvider);
		// 当前键显式为 primary 或空白时仍可切到类级 @ReadOnly(replica="analytics")
		DataSourceKey.use(TenantDataSourceRegistry.DEFAULT_KEY);
		AtomicReference<String> seenClass = new AtomicReference<>();
		Object ret = aspect.route(joinPointFor(new ClassAnnotatedService(), "queryClassLevel",
			() -> seenClass.set(DataSourceKey.get())));
		assertThat(ret).isEqualTo("ok");
		assertThat(seenClass.get()).isEqualTo("analytics");
		DataSourceKey.clear();

		// target 为 null 时安全回退默认轮询副本
		ProceedingJoinPoint nullTargetPjp = mock(ProceedingJoinPoint.class);
		when(nullTargetPjp.getSignature()).thenReturn(mock(org.aspectj.lang.Signature.class));
		when(nullTargetPjp.getTarget()).thenReturn(null);
		AtomicReference<String> seenNullTarget = new AtomicReference<>();
		when(nullTargetPjp.proceed()).thenAnswer(inv -> {
			seenNullTarget.set(DataSourceKey.get());
			return "ok";
		});
		assertThat(aspect.route(nullTargetPjp)).isEqualTo("ok");
		assertThat(seenNullTarget.get()).isEqualTo("replica1");

		DataSourceKey.use("   ");
		assertThat(aspect.selectReplicaKey("")).isEqualTo("replica1");
		DataSourceKey.clear();

		// null provider 安全构造
		assertThat(new ReadOnlyReplicaAspect((org.springframework.beans.factory.ObjectProvider<DataSource>) null,
			props, null).selectReplicaKey("")).isNull();
	}

	@Test
	@DisplayName("开启副本后按轮询均衡路由到已注册副本，并在执行后及异常时精确弹栈")
	void enabledRoutesRoundRobinAndRestoresOnSuccessAndError() throws Throwable {
		FlexDataSource flex = flexWithReplicas("replica1", "replica2");
		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(true);
		props.setKeys(List.of("replica1", "missing_replica", "replica2"));

		ReadOnlyReplicaAspect aspect = new ReadOnlyReplicaAspect(flex, props, null);
		AtomicReference<String> k1 = new AtomicReference<>();
		AtomicReference<String> k2 = new AtomicReference<>();
		AtomicReference<String> k3 = new AtomicReference<>();
		AtomicReference<Boolean> activeInside = new AtomicReference<>(false);

		Object routedRet = aspect.route(joinPoint("queryDefault", () -> {
			k1.set(DataSourceKey.get());
			activeInside.set(ReadOnlyContext.isReadOnlyActive());
		}));
		assertThat(routedRet).isEqualTo("ok");
		aspect.route(joinPoint("queryDefault", () -> k2.set(DataSourceKey.get())));
		aspect.route(joinPoint("queryDefault", () -> k3.set(DataSourceKey.get())));

		assertThat(k1.get()).isEqualTo("replica1");
		assertThat(k2.get()).isEqualTo("replica2");
		assertThat(k3.get()).isEqualTo("replica1");
		assertThat(activeInside.get()).isTrue();
		assertThat(DataSourceKey.get()).isNull();
		assertThat(ReadOnlyContext.isReadOnlyActive()).isFalse();

		// 异常场景必须弹栈不泄漏
		assertThatThrownBy(() -> aspect.route(joinPoint("queryDefault", () -> {
			throw new IllegalStateException("boom");
		}))).isInstanceOf(IllegalStateException.class);
		assertThat(DataSourceKey.get()).isNull();
		assertThat(ReadOnlyContext.isReadOnlyActive()).isFalse();
	}

	@Test
	@DisplayName("@ReadOnly(replica=...) 定向命中指定副本；未注册名称回落主库")
	void namedReplicaRoutesWhenRegistered() throws Throwable {
		FlexDataSource flex = flexWithReplicas("replica1", "analytics");
		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(true);
		props.setKeys(List.of("replica1"));

		ReadOnlyReplicaAspect aspect = new ReadOnlyReplicaAspect(flex, props, null);
		AtomicReference<String> seen = new AtomicReference<>();
		aspect.route(joinPoint("queryNamed", () -> seen.set(DataSourceKey.get())));
		assertThat(seen.get()).isEqualTo("analytics");

		// 未注册时安全回落
		FlexDataSource withoutAnalytics = flexWithReplicas("replica1");
		ReadOnlyReplicaAspect fallbackAspect = new ReadOnlyReplicaAspect(withoutAnalytics, props, null);
		AtomicReference<String> seenFallback = new AtomicReference<>();
		fallbackAspect.route(joinPoint("queryNamed", () -> seenFallback.set(DataSourceKey.get())));
		assertThat(seenFallback.get()).isNull();
	}

	@Test
	@DisplayName("兼容 @TenantRouted：租户独立源已激活或外层已压栈 tenant_* 时绝不劫持到平台只读副本")
	void honorsTenantRoutedIsolationAndDoesNotHijackTenantDs() throws Throwable {
		FlexDataSource flex = flexWithReplicas("replica1", "tenant_acme");
		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(true);
		props.setKeys(List.of("replica1"));

		TenantDataSourceRegistry registry = mock(TenantDataSourceRegistry.class);
		when(registry.resolveDsKey("acme")).thenReturn("tenant_acme");
		when(registry.resolveDsKey("000000")).thenReturn(TenantDataSourceRegistry.DEFAULT_KEY);

		ReadOnlyReplicaAspect aspect = new ReadOnlyReplicaAspect(flex, props, registry);

		// 场景 1：外层 @TenantRouted 已压栈 tenant_acme
		DataSourceKey.use("tenant_acme");
		AtomicReference<String> seen1 = new AtomicReference<>();
		aspect.route(joinPoint("queryDefault", () -> seen1.set(DataSourceKey.get())));
		assertThat(seen1.get()).isEqualTo("tenant_acme");
		DataSourceKey.clear();

		// 场景 2：TenantContext 当前租户存在独立源注册（即使外层未显式压栈）
		TenantContext.set("acme");
		AtomicReference<String> seen2 = new AtomicReference<>();
		aspect.route(joinPoint("queryDefault", () -> seen2.set(DataSourceKey.get())));
		assertThat(seen2.get()).isNull();

		// 场景 3：普通 FIELD 隔离租户（默认主库）正常走只读副本
		TenantContext.set("000000");
		AtomicReference<String> seen3 = new AtomicReference<>();
		aspect.route(joinPoint("queryDefault", () -> seen3.set(DataSourceKey.get())));
		assertThat(seen3.get()).isEqualTo("replica1");
	}

	@Test
	@DisplayName("可写事务中保持主库保写后读一致；只读事务允许走副本；forcePrimary 逃生口强制走主库")
	void respectsWriteTransactionAndForcePrimary() throws Throwable {
		FlexDataSource flex = flexWithReplicas("replica1");
		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(true);
		props.setKeys(List.of("replica1"));
		ReadOnlyReplicaAspect aspect = new ReadOnlyReplicaAspect(flex, props, null);

		// 写事务：保持主库
		TransactionSynchronizationManager.setActualTransactionActive(true);
		TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
		AtomicReference<String> writeTxKey = new AtomicReference<>();
		aspect.route(joinPoint("queryDefault", () -> writeTxKey.set(DataSourceKey.get())));
		assertThat(writeTxKey.get()).isNull();

		// 只读事务：允许走副本
		TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
		AtomicReference<String> readTxKey = new AtomicReference<>();
		aspect.route(joinPoint("queryDefault", () -> readTxKey.set(DataSourceKey.get())));
		assertThat(readTxKey.get()).isEqualTo("replica1");
		TransactionSynchronizationManager.setActualTransactionActive(false);
		TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);

		// forcePrimary 逃生口：强制主库
		AtomicReference<String> forcedKey = new AtomicReference<>();
		ReadOnlyContext.forcePrimary(() -> {
			try {
				aspect.route(joinPoint("queryDefault", () -> forcedKey.set(DataSourceKey.get())));
			} catch (Throwable e) {
				throw new RuntimeException(e);
			}
		});
		assertThat(forcedKey.get()).isNull();
		assertThat(ReadOnlyContext.isPrimaryForced()).isFalse();
	}

	@Test
	@DisplayName("RW-V1: @ReadOnly 内嵌套 forcePrimary() 真实切回 primary，退出后精确恢复副本键，且不误清 tenant_* 租户库键")
	void nestedForcePrimaryInsideReadOnlySwitchesToPrimaryAndRestoresReplicaWithoutClobberingTenantKey() throws Throwable {
		FlexDataSource flex = flexWithReplicas("replica1", "tenant_acme");
		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(true);
		props.setKeys(List.of("replica1"));
		ReadOnlyReplicaAspect aspect = new ReadOnlyReplicaAspect(flex, props, null);

		AtomicReference<String> beforeForce = new AtomicReference<>();
		AtomicReference<String> insideForce = new AtomicReference<>();
		AtomicReference<String> insideNestedForce = new AtomicReference<>();
		AtomicReference<String> insideNestedReadOnly = new AtomicReference<>();
		AtomicReference<String> afterForce = new AtomicReference<>();
		AtomicReference<String> insideTenantForce = new AtomicReference<>();
		AtomicReference<String> afterTenantForce = new AtomicReference<>();

		aspect.route(joinPoint("queryDefault", () -> {
			beforeForce.set(DataSourceKey.get());
			ReadOnlyContext.forcePrimary(() -> {
				insideForce.set(DataSourceKey.get());
				// 二次嵌套 forcePrimary 不应多弹栈
				ReadOnlyContext.forcePrimary(() -> insideNestedForce.set(DataSourceKey.get()));
				// forcePrimary 内再进入 @ReadOnly 仍保持 primary
				try {
					aspect.route(joinPoint("queryDefault", () -> insideNestedReadOnly.set(DataSourceKey.get())));
				} catch (Throwable e) {
					throw new RuntimeException(e);
				}
			});
			afterForce.set(DataSourceKey.get());

			// 若内层已切租户独立库 tenant_acme，forcePrimary 绝不可误切或误清 tenant_acme
			DataSourceKey.use("tenant_acme");
			try {
				ReadOnlyContext.forcePrimary(() -> insideTenantForce.set(DataSourceKey.get()));
				afterTenantForce.set(DataSourceKey.get());
			} finally {
				DataSourceKey.clear();
			}
		}));

		assertThat(beforeForce.get()).isEqualTo("replica1");
		assertThat(insideForce.get()).isEqualTo(TenantDataSourceRegistry.DEFAULT_KEY);
		assertThat(insideNestedForce.get()).isEqualTo(TenantDataSourceRegistry.DEFAULT_KEY);
		assertThat(insideNestedReadOnly.get()).isEqualTo(TenantDataSourceRegistry.DEFAULT_KEY);
		assertThat(afterForce.get()).isEqualTo("replica1");
		assertThat(insideTenantForce.get()).isEqualTo("tenant_acme");
		assertThat(afterTenantForce.get()).isEqualTo("tenant_acme");
		assertThat(DataSourceKey.get()).isNull();
		assertThat(ReadOnlyContext.isReadOnlyActive()).isFalse();
		assertThat(ReadOnlyContext.isPrimaryForced()).isFalse();
	}

	@Test
	@DisplayName("RW-V2: 切面先于 @Transactional 运行时，方法或类上非只读 @Transactional 绝不落从库；@Transactional(readOnly=true) 允许落从库")
	void writableTransactionalAnnotationNeverRoutesToReplicaEvenBeforeTxStarts() throws Throwable {
		FlexDataSource flex = flexWithReplicas("replica1", "analytics");
		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(true);
		props.setKeys(List.of("replica1"));
		ReadOnlyReplicaAspect aspect = new ReadOnlyReplicaAspect(flex, props, null);

		// 此时 TransactionSynchronizationManager.isActualTransactionActive() == false（模拟 @Order(1) 切面早于 TransactionInterceptor）
		assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();

		// 1) 同一方法 @ReadOnly + @Transactional(readOnly=false 默认) -> 绝不落从库
		AtomicReference<String> seen1 = new AtomicReference<>();
		aspect.route(joinPointFor(new TransactionalConflictService(), "readOnlyWithWriteTx",
			() -> seen1.set(DataSourceKey.get())));
		assertThat(seen1.get()).as("同方法非只读 @Transactional 必须保持主库").isNull();

		// 2) 类级 @ReadOnly + 方法级 @Transactional -> 绝不落从库
		AtomicReference<String> seen2 = new AtomicReference<>();
		aspect.route(joinPointFor(new ClassAnnotatedService(), "writeInsideReadOnlyClass",
			() -> seen2.set(DataSourceKey.get())));
		assertThat(seen2.get()).as("类级 @ReadOnly 下的写事务方法必须保持主库").isNull();

		// 3) 类级 @Transactional + 方法级 @ReadOnly（未声明 readOnly=true）-> 绝不落从库
		AtomicReference<String> seen3 = new AtomicReference<>();
		aspect.route(joinPointFor(new ClassWritableTxService(), "readInsideClassWriteTx",
			() -> seen3.set(DataSourceKey.get())));
		assertThat(seen3.get()).as("类级可写 @Transactional 下的方法必须保持主库").isNull();

		// 4) 同方法 @ReadOnly + @Transactional(readOnly=true) -> 正常落从库
		AtomicReference<String> seen4 = new AtomicReference<>();
		aspect.route(joinPointFor(new TransactionalConflictService(), "readOnlyWithReadOnlyTx",
			() -> seen4.set(DataSourceKey.get())));
		assertThat(seen4.get()).as("显式 @Transactional(readOnly=true) 允许落从库").isEqualTo("replica1");

		// 5) 类级可写 @Transactional 但方法显式覆盖 @Transactional(readOnly=true) -> 正常落从库
		AtomicReference<String> seen5 = new AtomicReference<>();
		aspect.route(joinPointFor(new ClassWritableTxService(), "readOverrideWithReadOnlyTx",
			() -> seen5.set(DataSourceKey.get())));
		assertThat(seen5.get()).as("方法显式覆盖 @Transactional(readOnly=true) 允许落从库").isEqualTo("replica1");
	}

	@Test
	@DisplayName("P1-RW-1: 从库连接瞬断/停机时立即摘除副本并单次无感降级重试主库（0 报错），业务异常绝不误重试")
	void replicaConnectionFailureMarksUnhealthyAndRetriesOnceOnPrimary() throws Throwable {
		FlexDataSource flex = flexWithReplicas("replica1");
		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(true);
		props.setKeys(List.of("replica1"));
		props.setHealthCheckEnabled(true);
		props.setHealthFailureThreshold(2);

		ReadReplicaHealthTracker tracker = new ReadReplicaHealthTracker(flex, props, null);
		ReadOnlyReplicaAspect aspect = new ReadOnlyReplicaAspect(flex, props, null, tracker);

		// 模拟从库突然停机（PostgreSQL 57P01 / Hikari SQLTransientConnectionException）
		java.util.List<String> attemptedKeys = new java.util.ArrayList<>();
		ProceedingJoinPoint pjp = mock(ProceedingJoinPoint.class);
		MethodSignature sig = mock(MethodSignature.class);
		when(sig.getMethod()).thenReturn(SampleService.class.getMethod("queryDefault"));
		when(pjp.getSignature()).thenReturn(sig);
		when(pjp.getTarget()).thenReturn(new SampleService());
		when(pjp.proceed()).thenAnswer(inv -> {
			String key = DataSourceKey.get();
			attemptedKeys.add(key);
			if ("replica1".equals(key)) {
				throw new RuntimeException("wrapped", new java.sql.SQLTransientConnectionException("HikariPool timed out", "08006"));
			}
			return "primary-ok";
		});

		Object ret = aspect.route(pjp);
		assertThat(ret).isEqualTo("primary-ok");
		assertThat(attemptedKeys).containsExactly("replica1", TenantDataSourceRegistry.DEFAULT_KEY);
		assertThat(tracker.isHealthy("replica1")).isFalse();
		assertThat(DataSourceKey.get()).isNull();
		assertThat(ReadOnlyContext.isReadOnlyActive()).isFalse();
		assertThat(ReadOnlyContext.isPrimaryForced()).isFalse();

		// 业务异常（非连接故障）不得触发降级重试，也不得误摘除健康副本
		ReadReplicaHealthTracker tracker2 = new ReadReplicaHealthTracker(flex, props, null);
		ReadOnlyReplicaAspect aspect2 = new ReadOnlyReplicaAspect(flex, props, null, tracker2);
		java.util.concurrent.atomic.AtomicInteger bizCalls = new java.util.concurrent.atomic.AtomicInteger(0);
		assertThatThrownBy(() -> aspect2.route(joinPoint("queryDefault", () -> {
			bizCalls.incrementAndGet();
			throw new IllegalStateException("business-error");
		}))).isInstanceOf(IllegalStateException.class);
		assertThat(bizCalls.get()).isEqualTo(1);
		assertThat(tracker2.isHealthy("replica1")).isTrue();
	}

	@Test
	@DisplayName("主库重试失败透传异常、SQLException SQLState 分级、类级只读事务、扩展事务注解与 null target 方法注解解析")
	void edgeCasesForRetryFailureSqlStatesTxAnnotationsAndNullTarget() throws Throwable {
		FlexDataSource flex = flexWithReplicas("replica1", "analytics");
		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(true);
		props.setKeys(List.of("replica1"));
		ReadOnlyReplicaAspect aspect = new ReadOnlyReplicaAspect(flex, props, null);

		// 1) 主库降级重试自身抛异常时必须原样透传且彻底清理上下文
		ProceedingJoinPoint retryFailPjp = mock(ProceedingJoinPoint.class);
		MethodSignature sig = mock(MethodSignature.class);
		when(sig.getMethod()).thenReturn(SampleService.class.getMethod("queryDefault"));
		when(retryFailPjp.getSignature()).thenReturn(sig);
		when(retryFailPjp.getTarget()).thenReturn(new SampleService());
		when(retryFailPjp.proceed()).thenAnswer(inv -> {
			if ("replica1".equals(DataSourceKey.get())) {
				throw new java.sql.SQLTransientConnectionException("replica down", "08006");
			}
			throw new IllegalStateException("primary-also-failed");
		});
		assertThatThrownBy(() -> aspect.route(retryFailPjp))
			.isInstanceOf(IllegalStateException.class)
			.hasMessage("primary-also-failed");
		assertThat(DataSourceKey.get()).isNull();
		assertThat(ReadOnlyContext.isReadOnlyActive()).isFalse();
		assertThat(ReadOnlyContext.isPrimaryForced()).isFalse();

		// 2) SQLException SQLState 分类：08* / 57P01 / 57P02 / 57P03 视为连接故障；其他与 null 状态视为非连接故障
		assertThat(ReadOnlyReplicaAspect.isReplicaConnectionFailure(new java.sql.SQLException("broken", "08001"))).isTrue();
		assertThat(ReadOnlyReplicaAspect.isReplicaConnectionFailure(new java.sql.SQLException("admin", "57P01"))).isTrue();
		assertThat(ReadOnlyReplicaAspect.isReplicaConnectionFailure(new java.sql.SQLException("crash", "57P02"))).isTrue();
		assertThat(ReadOnlyReplicaAspect.isReplicaConnectionFailure(new java.sql.SQLException("starting", "57P03"))).isTrue();
		assertThat(ReadOnlyReplicaAspect.isReplicaConnectionFailure(new java.sql.SQLException("syntax", "42601"))).isFalse();
		assertThat(ReadOnlyReplicaAspect.isReplicaConnectionFailure(new java.sql.SQLException("no-state", (String) null))).isFalse();

		// 3) 类级 @Transactional(readOnly = true) 允许落从库
		AtomicReference<String> seenReadOnlyClassTx = new AtomicReference<>();
		aspect.route(joinPointFor(new ClassReadOnlyTxService(), "readInsideClassReadOnlyTx",
			() -> seenReadOnlyClassTx.set(DataSourceKey.get())));
		assertThat(seenReadOnlyClassTx.get()).isEqualTo("replica1");

		// 4) 扩展事务注解（如 jakarta.transaction.Transactional）无论标在方法或类上均识别为可写事务
		String markerName = ExtraTxMarker.class.getName();
		assertThat(ReadOnlyReplicaAspect.isWritableTransactionalDeclared(
			ExtraTxMethodService.class.getMethod("writeMethod"), ExtraTxMethodService.class, markerName)).isTrue();
		assertThat(ReadOnlyReplicaAspect.isWritableTransactionalDeclared(
			ExtraTxClassService.class.getMethod("writeClass"), ExtraTxClassService.class, markerName)).isTrue();
		assertThat(ReadOnlyReplicaAspect.isWritableTransactionalDeclared(
			SampleService.class.getMethod("queryDefault"), SampleService.class, markerName)).isFalse();

		// 5) target 为 null 但 MethodSignature 携带 @ReadOnly(replica="analytics") 时，仍能命中 analytics 副本
		ProceedingJoinPoint nullTargetNamedPjp = mock(ProceedingJoinPoint.class);
		MethodSignature namedSig = mock(MethodSignature.class);
		when(namedSig.getMethod()).thenReturn(SampleService.class.getMethod("queryNamed"));
		when(nullTargetNamedPjp.getSignature()).thenReturn(namedSig);
		when(nullTargetNamedPjp.getTarget()).thenReturn(null);
		AtomicReference<String> seenNullTargetNamed = new AtomicReference<>();
		when(nullTargetNamedPjp.proceed()).thenAnswer(inv -> {
			seenNullTargetNamed.set(DataSourceKey.get());
			return "ok";
		});
		assertThat(aspect.route(nullTargetNamedPjp)).isEqualTo("ok");
		assertThat(seenNullTargetNamed.get()).isEqualTo("analytics");

		// 6) 异常 cause 链深度边界：第 16 层（depth=15）命中连接异常返回 true，第 17 层（depth=16）超出 MAX_CAUSE_DEPTH 返回 false
		Throwable at15 = new java.net.ConnectException("conn-refused");
		for (int i = 0; i < 15; i++) {
			at15 = new RuntimeException("wrap-" + i, at15);
		}
		assertThat(ReadOnlyReplicaAspect.isReplicaConnectionFailure(at15)).isTrue();
		Throwable at16 = new RuntimeException("wrap-16", at15);
		assertThat(ReadOnlyReplicaAspect.isReplicaConnectionFailure(at16)).isFalse();

		// 7) 副本被健康检查摘除后，selectReplicaKey 必须跳过不健康副本（无参轮询与定向指定均回落 null）
		ReadReplicaProperties healthProps = new ReadReplicaProperties();
		healthProps.setEnabled(true);
		healthProps.setKeys(List.of("replica1"));
		healthProps.setHealthCheckEnabled(true);
		ReadReplicaHealthTracker unhealthyTracker = new ReadReplicaHealthTracker(flex, healthProps, null);
		unhealthyTracker.markUnhealthy("replica1", "down");
		ReadOnlyReplicaAspect healthAspect = new ReadOnlyReplicaAspect(flex, healthProps, null, unhealthyTracker);
		assertThat(healthAspect.selectReplicaKey("")).isNull();
		assertThat(healthAspect.selectReplicaKey("replica1")).isNull();

		// 8) 接口方法无 @ReadOnly、实现类方法有 @ReadOnly(replica="analytics") 时，AopUtils.getMostSpecificMethod 必须解析到实现类注解
		ProceedingJoinPoint ifacePjp = mock(ProceedingJoinPoint.class);
		MethodSignature ifaceSig = mock(MethodSignature.class);
		when(ifaceSig.getMethod()).thenReturn(PlainQueryApi.class.getMethod("query"));
		when(ifacePjp.getSignature()).thenReturn(ifaceSig);
		when(ifacePjp.getTarget()).thenReturn(new AnalyticsQueryImpl());
		AtomicReference<String> seenImplReplica = new AtomicReference<>();
		when(ifacePjp.proceed()).thenAnswer(inv -> {
			seenImplReplica.set(DataSourceKey.get());
			return "ok";
		});
		assertThat(aspect.route(ifacePjp)).isEqualTo("ok");
		assertThat(seenImplReplica.get()).isEqualTo("analytics");
	}
}
