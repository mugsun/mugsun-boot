package com.mugsun.boot.datasource;

import com.mugsun.boot.tenant.TenantContext;
import com.mybatisflex.core.datasource.DataSourceKey;
import com.mybatisflex.core.datasource.FlexDataSource;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.reflect.MethodSignature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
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
}
