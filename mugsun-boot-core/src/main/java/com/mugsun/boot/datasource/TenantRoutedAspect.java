package com.mugsun.boot.datasource;

import com.mugsun.boot.tenant.TenantContext;
import com.mybatisflex.core.datasource.DataSourceKey;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 租户数据源自动路由切面：{@link TenantRouted} 标注的业务类/方法执行前，按当前租户隔离策略解析路由键并压栈，
 * 方法结束弹栈（{@link DataSourceKey} 为 ThreadLocal 栈，{@code use}/{@code clear} 精确配对、可嵌套重入）。
 * <p>取代 BizCustomerController 手工 {@code DataSourceKey.use} 包裹，实现声明式路由。
 */
@Aspect
@Component
@Order(0)
public class TenantRoutedAspect {

	private final TenantDataSourceRegistry registry;

	public TenantRoutedAspect(TenantDataSourceRegistry registry) {
		this.registry = registry;
	}

	@Around("within(com.mugsun..*) && (@within(com.mugsun.boot.datasource.TenantRouted) || @annotation(com.mugsun.boot.datasource.TenantRouted))")
	public Object route(ProceedingJoinPoint pjp) throws Throwable {
		try (var route = registry.acquire(TenantContext.current())) {
			String key = route.key();
			// 已绑定事务的连接不能在配置切换后改投另一条路由。
			String current = DataSourceKey.get();
			boolean tenantRoute = current != null && current.startsWith(TenantDataSourceRegistry.KEY_PREFIX);
			if (TransactionSynchronizationManager.isActualTransactionActive()
					&& (tenantRoute || !TenantDataSourceRegistry.DEFAULT_KEY.equals(key)) && !key.equals(current)) {
				throw new TenantDatasourceUnavailableException();
			}
			DataSourceKey.use(key);
			try {
				return pjp.proceed();
			} catch (org.springframework.jdbc.CannotGetJdbcConnectionException ex) {
				if (!TenantDataSourceRegistry.DEFAULT_KEY.equals(key)) {
					throw new TenantDatasourceUnavailableException();
				}
				throw ex;
			} finally {
				DataSourceKey.clear();
			}
		}
	}
}
