package com.mugsun.boot.datasource;

import com.mugsun.boot.datasource.entity.SysTenantDatasource;
import com.mugsun.boot.datasource.mapper.SysTenantDatasourceMapper;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.tenant.TenantValidator;
import com.mugsun.core.tool.exception.ServiceException;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 租户数据源 P0 回归守卫：启用态探活失败时必须在落库前抛异常，严禁持久化僵尸记录。
 */
class TenantDatasourceProbeRollbackTest {

	@Test
	void enabledSubmitDoesNotPersistWhenConnectionProbeFails() {
		SysTenantDatasourceMapper mapper = Mockito.mock(SysTenantDatasourceMapper.class);
		TenantDataSourceRegistry registry = Mockito.mock(TenantDataSourceRegistry.class);
		TenantValidator validator = Mockito.mock(TenantValidator.class);
		Mockito.when(validator.activeTenantExists("852639")).thenReturn(true);
		Mockito.when(mapper.selectCountByQuery(Mockito.any())).thenReturn(0L);
		Mockito.doThrow(new ServiceException("数据库连接失败，请核对连接地址、账号与密码，并确认数据库服务已启动后重试"))
			.when(registry).testConnection(Mockito.any());

		TenantDatasourceController controller = new TenantDatasourceController(mapper, registry, validator);
		SysTenantDatasource param = new SysTenantDatasource();
		param.setTenantCode("852639");
		param.setDsUrl("jdbc:postgresql://127.0.0.1:5432/non_existent_db");
		param.setDsUsername("postgres");
		param.setDsPassword("secret");
		param.setIsolationType(1);
		param.setStatus(1);

		try (MockedStatic<TenantContext> tc = Mockito.mockStatic(TenantContext.class)) {
			tc.when(TenantContext::requirePlatformSuperAdmin).thenAnswer(inv -> null);
			ServiceException ex = assertThrows(ServiceException.class, () -> controller.submit(param));
			assertTrue(ex.getMessage().contains("数据库连接失败"));
			Mockito.verify(mapper, Mockito.never()).insertSelective(Mockito.any());
			Mockito.verify(mapper, Mockito.never()).update(Mockito.any());
		}
	}

	@Test
	void disabledSubmitStillRejectsDangerousJdbcUrl() {
		SysTenantDatasourceMapper mapper = Mockito.mock(SysTenantDatasourceMapper.class);
		TenantDataSourceRegistry registry = Mockito.mock(TenantDataSourceRegistry.class);
		TenantValidator validator = Mockito.mock(TenantValidator.class);

		TenantDatasourceController controller = new TenantDatasourceController(mapper, registry, validator);
		SysTenantDatasource param = new SysTenantDatasource();
		param.setTenantCode("852639");
		param.setDsUrl("jdbc:postgresql://127.0.0.1:5432/app?socketFactory=evil.Factory");
		param.setDsUsername("postgres");
		param.setDsPassword("secret");
		param.setIsolationType(1);
		param.setStatus(0);

		try (MockedStatic<TenantContext> tc = Mockito.mockStatic(TenantContext.class)) {
			tc.when(TenantContext::requirePlatformSuperAdmin).thenAnswer(inv -> null);
			assertThrows(ServiceException.class, () -> controller.submit(param));
			Mockito.verify(mapper, Mockito.never()).insertSelective(Mockito.any());
		}
	}
}
