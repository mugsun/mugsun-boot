package com.mugsun.boot.system;

import com.mugsun.boot.support.TestJson;
import com.mugsun.boot.system.entity.SysUser;
import com.mugsun.core.web.jackson.Views;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 守卫 {@link SysUser#getPassword()} 序列化防泄漏边界：
 * 对外 JSON 输出绝不包含 {@code password} 键，同时入站请求仍可反序列化写入口令。
 */
class SysUserPasswordJsonTest {

	private final JsonMapper mapper = TestJson.prodObjectMapper();

	@Test
	void serializationOmitsPasswordFieldWhileKeepingOtherFields() throws Exception {
		SysUser user = new SysUser();
		user.setId(1001L);
		user.setUsername("alice");
		user.setNickname("Alice");
		user.setPassword("PlainOrBcryptSecret#1");

		String json = mapper.writeValueAsString(user);
		JsonNode tree = mapper.readTree(json);

		assertThat(tree.has("password")).isFalse();
		assertThat(json).doesNotContain("PlainOrBcryptSecret#1");
		assertThat(tree.get("username").asText()).isEqualTo("alice");
		assertThat(tree.get("nickname").asText()).isEqualTo("Alice");

		String detailJson = mapper.writerWithView(Views.Detail.class).writeValueAsString(user);
		assertThat(mapper.readTree(detailJson).has("password")).isFalse();
	}

	@Test
	void deserializationStillReadsPasswordAndReserializationDropsIt() throws Exception {
		String incoming = """
			{"username":"bob","nickname":"Bob","password":"IncomingPassword@9"}
			""";

		SysUser parsed = mapper.readValue(incoming, SysUser.class);

		assertThat(parsed.getUsername()).isEqualTo("bob");
		assertThat(parsed.getPassword()).isEqualTo("IncomingPassword@9");

		String outgoing = mapper.writeValueAsString(parsed);
		assertThat(mapper.readTree(outgoing).has("password")).isFalse();
		assertThat(outgoing).doesNotContain("IncomingPassword@9");
	}
}
