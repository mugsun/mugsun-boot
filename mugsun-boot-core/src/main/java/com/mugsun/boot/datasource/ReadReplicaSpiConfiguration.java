package com.mugsun.boot.datasource;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.datasource.ReadReplicaHealthTracker;
import com.mugsun.core.datasource.ReplicaMetricsRegistrar;
import com.mugsun.core.datasource.TenantDataSourceResolver;
import com.mugsun.core.datasource.WriteStickyActor;
import com.mugsun.core.datasource.WriteStickyActorResolver;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.function.DoubleSupplier;

/**
 * {@code mugsun-starter-datasource} 读写分离底座的业务 SPI 适配装配：
 * <ul>
 *   <li>{@link TenantDataSourceResolver}：桥接 {@link TenantDataSourceRegistry} 与 {@link TenantContext}，
 *       确保独立库/独立 Schema 租户绝不被平台只读副本切面劫持；</li>
 *   <li>{@link WriteStickyActorResolver}：桥接 Sa-Token {@link StpUtil} 与 {@link TenantContext}，
 *       为写后即读主库粘滞窗口提供当前登录主体与租户边界；</li>
 *   <li>{@link ReplicaMetricsRegistrar}：以强引用方式注册 Micrometer 副本健康度与延迟 Gauge，
 *       防止临时 Lambda 被 GC 回收退化为 {@code NaN}；</li>
 *   <li>Redis 跨实例粘滞存储（{@code StringRedisTemplate} → {@code RedisWriteStickyStore}）
 *       由 {@code MugsunDatasourceAutoConfiguration} 按容器 Bean 自动接入。</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class ReadReplicaSpiConfiguration {

	@Bean
	@ConditionalOnMissingBean
	public TenantDataSourceResolver mugsunTenantDataSourceResolver(
			ObjectProvider<TenantDataSourceRegistry> registryProvider) {
		return tenantId -> isPrimaryDataSource(registryProvider.getIfAvailable(), tenantId);
	}

	@Bean
	@ConditionalOnMissingBean
	public WriteStickyActorResolver mugsunWriteStickyActorResolver() {
		return ReadReplicaSpiConfiguration::resolveCurrentStickyActor;
	}

	@Bean
	@ConditionalOnMissingBean(ReplicaMetricsRegistrar.class)
	public ReplicaMetricsRegistrar mugsunReplicaMetricsRegistrar(
			ObjectProvider<MeterRegistry> meterRegistryProvider) {
		return (key, healthySupplier, lagSecondsSupplier) -> {
			MeterRegistry meterRegistry = meterRegistryProvider.getIfAvailable();
			if (meterRegistry == null) {
				return;
			}
			Gauge.builder(ReadReplicaHealthTracker.METRIC_HEALTHY, healthySupplier,
					s -> s.getAsBoolean() ? 1.0 : 0.0)
				.tag("key", key)
				.description("Read replica health status (1=healthy, 0=unhealthy)")
				.strongReference(true)
				.register(meterRegistry);
			Gauge.builder(ReadReplicaHealthTracker.METRIC_LAG_SECONDS, lagSecondsSupplier,
					DoubleSupplier::getAsDouble)
				.tag("key", key)
				.description("Read replica replication lag in seconds")
				.strongReference(true)
				.register(meterRegistry);
		};
	}

	/** 供 SPI Bean 与并发隔离属性测试复用的租户主库判定适配器。 */
	public static boolean isPrimaryDataSource(TenantDataSourceRegistry registry, String tenantId) {
		if (registry == null) {
			return true;
		}
		String effectiveTenant = (tenantId != null && !tenantId.isBlank()) ? tenantId : TenantContext.current();
		return TenantDataSourceRegistry.DEFAULT_KEY.equals(registry.resolveDsKey(effectiveTenant));
	}

	/** 解析当前 Sa-Token 登录主体与活跃租户（未认证或非 Web 上下文返回 {@code null}）。 */
	static WriteStickyActor resolveCurrentStickyActor() {
		try {
			Object loginId = StpUtil.getLoginIdDefaultNull();
			if (loginId == null) {
				return null;
			}
			String actorId = loginId.toString();
			if (actorId.isBlank()) {
				return null;
			}
			return new WriteStickyActor(TenantContext.current(), actorId);
		} catch (RuntimeException ignored) {
			return null;
		}
	}
}
