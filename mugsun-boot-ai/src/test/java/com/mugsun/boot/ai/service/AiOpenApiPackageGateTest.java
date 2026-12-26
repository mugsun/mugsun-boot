package com.mugsun.boot.ai.service;

import com.mugsun.boot.ai.AiConstants;
import com.mugsun.boot.ai.AiModuleService;
import com.mugsun.boot.ai.entity.AiSecret;
import com.mugsun.boot.ai.mapper.AiSecretMapper;
import com.mugsun.boot.common.constant.TenantConstants;
import com.mugsun.boot.tenant.TenantValidator;
import com.mugsun.boot.tenant.spi.TenantLookupPort;
import com.mugsun.boot.tenant.spi.TenantSnapshot;
import com.mugsun.core.lock.template.LockTemplate;
import com.mugsun.core.tool.exception.ForbiddenException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * OpenAI 兼容开放接口（/v1/**）租户与套餐闸门守卫：
 * 验证 {@link AiSecretBizService#authenticate(String)} 同步校验租户可用性与 SaaS 套餐 AI 授权。
 */
class AiOpenApiPackageGateTest {

	private static final String PLAIN_KEY = "sk-test-openapi-key-1234567890abcdef";

	private AiModuleService moduleService;
	private AiSecretMapper mapper;
	private TenantLookupPort lookup;
	private TenantValidator validator;
	private AiSecretBizService service;

	@BeforeEach
	void setUp() {
		moduleService = mock(AiModuleService.class);
		mapper = mock(AiSecretMapper.class);
		lookup = mock(TenantLookupPort.class);
		validator = new TenantValidator(lookup, mock(LockTemplate.class));
		service = new AiSecretBizService(moduleService, mapper, validator);
	}

	private AiSecret secretFor(String tenantId) {
		AiSecret s = new AiSecret();
		s.setId(1L);
		s.setTenantId(tenantId);
		s.setSecretPrefix(PLAIN_KEY.substring(0, 8));
		s.setSecretKey(PLAIN_KEY);
		s.setStatus(AiConstants.STATUS_ENABLE);
		when(mapper.selectListByQuery(any())).thenReturn(List.of(s));
		return s;
	}

	@Test
	@DisplayName("未购 AI 套餐或套餐已停用的租户调用 /v1 必须 403 拒绝")
	void deniesRestrictedOrDisabledPackageOnV1() {
		secretFor("100001");
		when(lookup.findByCode("100001"))
			.thenReturn(new TenantSnapshot("100001", "T1", 1, null, 801L, 10, 0, null));
		when(lookup.findPackageMenuKeys(801L)).thenReturn(Set.of("User", "Dept"));

		assertThatThrownBy(() -> service.authenticate("Bearer " + PLAIN_KEY))
			.isInstanceOf(ForbiddenException.class)
			.hasMessageContaining("不在您的套餐内");

		// 套餐停用（null）同样拒绝
		when(lookup.findPackageMenuKeys(801L)).thenReturn(null);
		validator.evictPackage(801L);
		assertThatThrownBy(() -> service.authenticate("Bearer " + PLAIN_KEY))
			.isInstanceOf(ForbiddenException.class)
			.hasMessageContaining("套餐已停用");
	}

	@Test
	@DisplayName("套餐含 Ai 或 AiSecret、未绑套餐、或平台租户 000000 均正常放行 /v1")
	void allowsEntitledPackageUnboundOrPlatformTenant() {
		secretFor("100002");
		when(lookup.findByCode("100002"))
			.thenReturn(new TenantSnapshot("100002", "T2", 1, null, 802L, 10, 0, null));
		when(lookup.findPackageMenuKeys(802L)).thenReturn(Set.of("AiSecret"));
		assertThat(service.authenticate("Bearer " + PLAIN_KEY).getTenantId()).isEqualTo("100002");

		// 平台租户豁免套餐限制
		secretFor(TenantConstants.DEFAULT_TENANT_ID);
		assertThat(service.authenticate("Bearer " + PLAIN_KEY).getTenantId()).isEqualTo(TenantConstants.DEFAULT_TENANT_ID);

		// 未绑套餐租户（packageId == null）仅校验可用性
		secretFor("100003");
		when(lookup.findByCode("100003"))
			.thenReturn(new TenantSnapshot("100003", "T3", 1, null, null, 10, 0, null));
		assertThat(service.authenticate("Bearer " + PLAIN_KEY).getTenantId()).isEqualTo("100003");
	}
}
