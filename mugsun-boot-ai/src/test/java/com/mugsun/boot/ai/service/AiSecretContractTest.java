package com.mugsun.boot.ai.service;

import com.mugsun.boot.ai.AiModuleService;
import com.mugsun.boot.ai.controller.AiSecretController;
import com.mugsun.boot.ai.entity.AiSecret;
import com.mugsun.boot.ai.mapper.AiSecretMapper;
import com.mugsun.boot.support.TestJson;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.tenant.TenantValidator;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AiSecretContractTest {
	private final AiSecretMapper mapper = mock(AiSecretMapper.class);
	private final AiSecretController controller = new AiSecretController(new AiSecretBizService(
		mock(AiModuleService.class), mapper, mock(TenantValidator.class)));

	@Test
	void creationIsTheOnlyResponseWithPlaintext() {
		AiSecret body = new AiSecret();
		body.setDescription("v1");
		var created = TenantContext.execute("t1", () -> controller.submit(body).getData());
		assertThat(created).containsEntry("createdOnce", true)
			.containsEntry("apiKeyMask", body.getSecretPrefix() + "******");
		assertThat(body.getSecretKey() != null && !body.getSecretKey().isBlank()).isTrue();
		assertThat(body.getSecretKey().equals(created.get("apiKey"))).isTrue();
		assertThat(body.getSecretKey().equals(created.get("secretKey"))).isTrue();
		assertThat(body.getSecretKey().equals(created.get("apiKeyMask"))).isFalse();

		AiSecret stored = new AiSecret();
		stored.setId(1L);
		stored.setSecretPrefix("r1");
		stored.setSecretKey("k1");
		when(mapper.selectOneById(1L)).thenReturn(stored);
		AiSecret edit = new AiSecret();
		edit.setId(1L);
		edit.setDescription("v2");
		edit.setSecretKey("v1");
		edit.setApiKeyMask("s1");
		var updated = TenantContext.execute("t1", () -> controller.submit(edit).getData());
		assertThat(updated).containsEntry("id", 1L).containsEntry("createdOnce", false)
			.containsEntry("apiKeyMask", "r1******").doesNotContainKeys("apiKey", "secretKey");
		assertThat(stored.getSecretKey()).isEqualTo("k1");
	}

	@Test
	void pageMasksStoredKeysIncludingMissingPrefix() {
		AiSecret row = new AiSecret();
		row.setSecretPrefix("r1");
		row.setSecretKey("k1");
		AiSecret legacy = new AiSecret();
		legacy.setSecretKey("k2");
		// 即使后续增加详情视图或漏调 mask，存储实体本身也不能序列化出明文。
		assertThat(TestJson.prodJsonMapper().writeValueAsString(row)).doesNotContain("k1", "secretKey");
		Page<AiSecret> page = new Page<>();
		page.setRecords(List.of(row, legacy));
		when(mapper.paginate(eq(1L), eq(20L), any(QueryWrapper.class))).thenReturn(page);
		var records = controller.page(1, 20).getData().getRecords();
		assertThat(records).extracting(AiSecret::getApiKeyMask).containsExactly("r1******", "***");
		assertThat(records).extracting(AiSecret::getSecretKey).containsOnlyNulls();
		String json = TestJson.prodJsonMapper().writeValueAsString(records);
		assertThat(json).contains("apiKeyMask").doesNotContain("k1", "k2", "\"apiKey\"");
	}
}
