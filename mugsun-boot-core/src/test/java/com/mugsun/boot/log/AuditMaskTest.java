package com.mugsun.boot.log;

import com.mugsun.boot.common.constant.FieldMaskConstants;
import com.mugsun.boot.common.mask.FieldMaskContext;
import com.mugsun.boot.support.TestJson;
import com.mugsun.boot.system.entity.SysUser;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 操作日志脱敏：AI 应用导入的整份 body（含字符串形态的 dsl）里不能留下 apiKey、secret 明文 */
class AuditMaskTest {

	@Test
	void userEmailMaskIsPermissionAwareAndAuditSnapshotIsAlwaysMasked() {
		var user = new SysUser();
		user.setEmail("user@example.test");
		try {
			assertThat(om.valueToTree(user).path("email").isNull()).isTrue();
			FieldMaskContext.resolve(List.of(FieldMaskConstants.PERM_USER_EMAIL));
			assertThat(om.valueToTree(user).path("email").asString()).isEqualTo("u***@example.test");
			FieldMaskContext.resolve(List.of("*"));
			assertThat(om.valueToTree(user).path("email").asString()).isEqualTo("user@example.test");
			var snapshot = (SysUser) DataRecordEntityListener.auditSnapshot(user);
			assertThat(snapshot.getEmail()).isEqualTo("u***@example.test");
			assertThat(user.getEmail()).isEqualTo("user@example.test");
		} finally {
			FieldMaskContext.clear();
		}
	}

	private final ObjectMapper om = TestJson.prodJsonMapper();

	@Test
	void cachedSerializerBindsRulesPerFieldAndPermissionsPerWrite() {
		var user = new SysUser();
		String phone = "138" + "0".repeat(4) + "5678";
		String card = "1".repeat(18);
		user.setPhone(phone);
		user.setIdCard(card);
		try {
			var hidden = om.valueToTree(user);
			assertThat(hidden.path("phone").isNull()).isTrue();
			assertThat(hidden.path("idCard").isNull()).isTrue();
			FieldMaskContext.resolve(List.of(FieldMaskConstants.PERM_USER_PHONE_PLAIN));
			assertThat(om.valueToTree(user).path("phone").isNull()).isTrue();
			FieldMaskContext.resolve(List.of(FieldMaskConstants.PERM_USER_PHONE, FieldMaskConstants.PERM_USER_ID_CARD));
			var masked = om.valueToTree(user);
			assertThat(masked.path("phone").asString()).isEqualTo("138****5678");
			assertThat(masked.path("idCard").asString()).contains("*").isNotEqualTo(card);
			FieldMaskContext.resolve(List.of("*"));
			var audit = FieldMaskContext.maskedRead(() -> om.valueToTree(user));
			assertThat(audit).isEqualTo(masked);
			var plain = om.valueToTree(user);
			assertThat(plain.path("phone").asString()).isEqualTo(phone);
			assertThat(plain.path("idCard").asString()).isEqualTo(card);
			assertThat(om.treeToValue(plain, SysUser.class).getPhone()).isEqualTo(phone);
			assertThat(AuditMask.maskAndTruncate(om, new Object[]{user})).doesNotContain(phone, card);
		} finally {
			FieldMaskContext.clear();
		}
		assertThat(om.valueToTree(user).path("phone").isNull()).isTrue();
		assertThat(user.getPhone()).isEqualTo(phone);
		assertThat(user.getIdCard()).isEqualTo(card);
	}

	@Test
	void aiAppImportBodyMasksKeysInNestedAndStringDsl() {
		Map<String, Object> body = Map.of(
			"name", "demo",
			"appType", "chat",
			"config", Map.of("apiKey", "sk-plain-111", "secret", "sec-plain-222"),
			"dsl", "{\"model\":{\"api_key\":\"sk-plain-333\",\"appSecret\":\"sec-plain-444\"},\"note\":\"ok\"}");
		String logged = AuditMask.maskAndTruncate(om, new Object[]{body});
		assertThat(logged).doesNotContain("sk-plain-111", "sec-plain-222", "sk-plain-333", "sec-plain-444");
		assertThat(logged).contains("demo", "ok");
	}

	@Test
	void malformedJsonWithSensitiveKeyIsRedacted() {
		var result = om.readTree(AuditMask.maskAndTruncate(om, Map.of("dsl", "{\"pAssWord\":42,")));
		assertThat(result.path("dsl").asString()).isEqualTo("***");
	}

	@ParameterizedTest
	@ValueSource(strings = {"[Notice] update title", "{draft} v1", "\"unfinished", "  [Notice] v1  "})
	void harmlessMalformedJsonIsPreservedVerbatim(String text) {
		var result = om.readTree(AuditMask.maskAndTruncate(om, Map.of("title", text)));
		assertThat(result.path("title").asString()).isEqualTo(text);
	}

	@ParameterizedTest
	@ValueSource(strings = {"\"v1\"", "42", "false", "[1,2]", "{\"name\":\"v1\"}", "null"})
	void sensitiveValuesAreMaskedInTreeAndEscapedJson(String literal) {
		String json = "{\"PassWord\":" + literal + ",\"name\":\"ok\"}";
		var result = om.readTree(AuditMask.maskAndTruncate(om, Map.of("body", om.readTree(json), "dsl", json)));
		for (var tree : List.of(result.path("body"), om.readTree(result.path("dsl").asString()))) {
			assertThat(tree.path("PassWord").asString()).isEqualTo("***");
			assertThat(tree.path("name").asString()).isEqualTo("ok");
		}
	}

	@Test
	void nestedObjectsArraysAndEmbeddedLiteralsAreMaskedRegardlessOfType() {
		var data = om.readTree("""
			{"args":[{"PASSWORD":42,"credential":{"v":"v1"},"api_key":["v1"],"code":null,"token":false}],"name":"ok"}
			""");
		String raw = om.writeValueAsString(data);
		var result = om.readTree(AuditMask.maskAndTruncate(om, Map.of("body", data, "dsl", raw)));
		for (var tree : List.of(result.path("body"), om.readTree(result.path("dsl").asString()))) {
			assertThat(tree.path("name").asString()).isEqualTo("ok");
			for (var key : List.of("PASSWORD", "credential", "api_key", "code", "token")) {
				assertThat(tree.path("args").path(0).path(key).asString()).isEqualTo("***");
			}
		}
		assertThat(om.writeValueAsString(data)).isEqualTo(raw);
	}

	@Test
	void aiChannelWebhookAddressIsMasked() {
		Map<String, Object> body = Map.of("alias", "发布通知群", "channelCode", "wecom",
			"paramsSample", "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=plain-key-666");
		String logged = AuditMask.maskAndTruncate(om, new Object[]{body});
		assertThat(logged).doesNotContain("plain-key-666", "qyapi.weixin.qq.com");
		assertThat(logged).contains("发布通知群", "wecom");
	}

	@Test
	void escapedValueWithInnerEscapesIsFullyMasked() {
		String dsl = "{\"apiKey\":\"a\\\\b-sk-plain-555\"}";
		String logged = AuditMask.maskAndTruncate(om, new Object[]{Map.of("dsl", dsl)});
		assertThat(logged).doesNotContain("sk-plain-555");
	}
}
