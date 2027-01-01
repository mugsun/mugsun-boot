package com.mugsun.boot.log;

import com.mugsun.boot.common.mask.FieldMaskContext;
import com.mugsun.boot.log.spi.DataAuditEntry;
import com.mugsun.boot.log.spi.DataAuditSink;
import com.mugsun.boot.system.entity.SysApiKey;
import com.mugsun.boot.system.entity.SysDept;
import com.mugsun.boot.system.entity.SysOss;
import com.mugsun.boot.system.entity.SysParam;
import com.mugsun.boot.system.entity.SysRole;
import com.mugsun.boot.system.entity.SysTenant;
import com.mugsun.boot.system.entity.SysUser;
import com.mugsun.boot.system.service.DictService;
import com.mugsun.boot.support.TestJson;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 声明式 {@link DataRecord} 实体变更审计监听器测试。
 */
class DataRecordEntityListenerTest {

	@Test
	@DisplayName("7 个核心业务实体均已声明 @DataRecord")
	void allCoreEntitiesAnnotatedWithDataRecord() {
		for (Class<?> entity : List.of(
			SysUser.class, SysRole.class, SysDept.class, SysTenant.class,
			SysParam.class, SysOss.class, SysApiKey.class)) {
			assertThat(entity.isAnnotationPresent(DataRecord.class))
				.as("%s 应标注 @DataRecord", entity.getSimpleName())
				.isTrue();
		}
	}

	@Test
	@DisplayName("onInsert 与 onUpdate 自动生成字段级 diff 落库，且严格剥离密钥与敏感参数明文")
	void insertAndUpdatePersistMaskedDiffWithoutLeakingSecrets() {
		DataAuditSink sink = mock(DataAuditSink.class);
		DictService dict = mock(DictService.class);
		when(dict.translate(anyString(), anyString())).thenAnswer(inv -> inv.getArgument(1));
		AuditDiffService diffService = new AuditDiffService(dict);
		AuditService auditService = new AuditService(sink, TestJson.prodObjectMapper(), diffService);

		SysOss beforeOss = new SysOss();
		beforeOss.setId(501L);
		beforeOss.setName("旧存储");
		beforeOss.setOssCode("rustfs-1");
		beforeOss.setCategory("rustfs");
		beforeOss.setEndpoint("https://old.example.com");
		beforeOss.setAccessKey("AK_OLD_SECRET");
		beforeOss.setSecretKey("SK_OLD_SECRET");

		DataRecordEntityListener listener = new DataRecordEntityListener(
			auditService, diffService,
			(table, clazz, id) -> beforeOss,
			() -> "1001"
		);

		SysOss updatePatch = new SysOss();
		updatePatch.setId(501L);
		updatePatch.setName("新存储");
		updatePatch.setRegion("cn-north-4");
		updatePatch.setAccessKey("AK_NEW_SECRET");
		updatePatch.setSecretKey("SK_NEW_SECRET");

		listener.onUpdate(updatePatch);

		ArgumentCaptor<DataAuditEntry> cap = ArgumentCaptor.forClass(DataAuditEntry.class);
		verify(sink).record(cap.capture());
		DataAuditEntry entry = cap.getValue();
		assertThat(entry.bizTable()).isEqualTo("sys_oss");
		assertThat(entry.bizId()).isEqualTo("501");
		assertThat(entry.action()).isEqualTo("update");
		assertThat(entry.operator()).isEqualTo("1001");
		assertThat(entry.changeContent()).contains("旧存储").contains("新存储").contains("cn-north-4");
		assertThat(entry.beforeData()).doesNotContain("AK_OLD_SECRET").doesNotContain("SK_OLD_SECRET");
		assertThat(entry.afterData()).doesNotContain("AK_NEW_SECRET").doesNotContain("SK_NEW_SECRET");
		assertThat(entry.changeContent()).doesNotContain("AK_NEW_SECRET").doesNotContain("SK_NEW_SECRET");

		// 敏感 SysParam 值自动掩码，不落明文
		DataAuditSink paramSink = mock(DataAuditSink.class);
		DataRecordEntityListener paramListener = new DataRecordEntityListener(
			new AuditService(paramSink, TestJson.prodObjectMapper(), diffService),
			diffService,
			(t, c, id) -> null,
			() -> "1001"
		);
		SysParam secretParam = new SysParam();
		secretParam.setId(9L);
		secretParam.setParamName("外部 API 密钥");
		secretParam.setParamKey("third.party.api_secret");
		secretParam.setParamValue("plain-super-secret-value");
		paramListener.onInsert(secretParam);

		ArgumentCaptor<DataAuditEntry> paramCap = ArgumentCaptor.forClass(DataAuditEntry.class);
		verify(paramSink).record(paramCap.capture());
		assertThat(paramCap.getValue().afterData()).doesNotContain("plain-super-secret-value").contains("***");
		assertThat(paramCap.getValue().changeContent()).doesNotContain("plain-super-secret-value");
	}

	@Test
	void userSnapshotsAndDiffStayMaskedEvenForAdminAndNeverChangeSource() {
		var sink = mock(DataAuditSink.class);
		var diff = new AuditDiffService(mock(DictService.class));
		var audit = new AuditService(sink, TestJson.prodJsonMapper(), diff);
		var before = new SysUser();
		before.setId(7L);
		before.setPhone("1".repeat(11));
		before.setIdCard("2".repeat(18));
		before.setPassword("v1");
		var patch = new SysUser();
		patch.setId(7L);
		patch.setPhone("3".repeat(11));
		var listener = new DataRecordEntityListener(audit, diff, (t, c, id) -> before, () -> "u");
		try {
			FieldMaskContext.resolve(List.of("*"));
			listener.onUpdate(patch);
			var cap = ArgumentCaptor.forClass(DataAuditEntry.class);
			verify(sink).record(cap.capture());
			var entry = cap.getValue();
			assertThat(entry.beforeData()).contains("111****1111").doesNotContain("v1");
			assertThat(entry.afterData()).contains("333****3333");
			assertThat(entry.changeContent()).contains("111****1111", "333****3333");
			assertThat(entry.beforeData() + entry.afterData() + entry.changeContent())
				.doesNotContain(before.getPhone(), before.getIdCard(), patch.getPhone());
			assertThat(before.getPhone()).isEqualTo("1".repeat(11));
			assertThat(patch.getPhone()).isEqualTo("3".repeat(11));
			assertThat(FieldMaskContext.isMaskOnly()).isFalse();
		} finally {
			FieldMaskContext.clear();
		}
		audit.record("sys_user", "7", DataRecordEntityListener.auditSnapshot(before),
			DataRecordEntityListener.auditSnapshot(patch), "u");
		var explicit = ArgumentCaptor.forClass(DataAuditEntry.class);
		verify(sink, org.mockito.Mockito.times(2)).record(explicit.capture());
		assertThat(explicit.getValue().afterData()).contains("333****3333");
		assertThat(explicit.getValue().changeContent()).doesNotContain(before.getPhone(), patch.getPhone());
	}

	@Test
	void serializationFailureNeverFallsBackToObjectText() {
		var sink = mock(DataAuditSink.class);
		var json = mock(tools.jackson.databind.ObjectMapper.class);
		var user = new SysUser() {
			@Override
			public String toString() {
				throw new AssertionError("禁止回退到原始实体文本");
			}
		};
		when(json.writeValueAsString(user)).thenThrow(new IllegalStateException("v1"));
		new AuditService(sink, json, mock(AuditDiffService.class)).record("sys_user", "7", user, null, "u");
		var entry = ArgumentCaptor.forClass(DataAuditEntry.class);
		verify(sink).record(entry.capture());
		assertThat(entry.getValue().beforeData()).isNull();
	}

	@Test
	@DisplayName("runSuppressed 抑制监听，避免与显式手工审计重复落库")
	void suppressedBlockSkipsDeclarativeAudit() {
		DataAuditSink sink = mock(DataAuditSink.class);
		AuditDiffService diffService = new AuditDiffService(mock(DictService.class));
		DataRecordEntityListener listener = new DataRecordEntityListener(
			new AuditService(sink, TestJson.prodObjectMapper(), diffService),
			diffService, (t, c, id) -> null, () -> "1"
		);

		SysRole role = new SysRole();
		role.setId(1L);
		role.setRoleName("审计员");

		DataRecordEntityListener.runSuppressed(() -> listener.onInsert(role));
		verify(sink, never()).record(org.mockito.ArgumentMatchers.any());
	}
}
