package com.mugsun.boot.common.crypto;

import cn.hutool.crypto.SmUtil;
import com.mugsun.boot.system.entity.SysUser;
import com.mugsun.boot.support.TestJson;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SM4-GCM 认证加密（淘汰 ECB）与 HMAC-SM3 盲索引单元测试。
 */
class Sm4GcmAndBlindIndexTest {

	private static final String MASTER_HEX = "00112233445566778899aabbccddeeff";
	private static final String INDEX_HEX = "ffeeddccbbaa99887766554433221100aabbccddeeff00112233445566778899";

	@BeforeEach
	void initSm4() {
		Sm4Util.init(MASTER_HEX);
	}

	@AfterEach
	void restoreSm4() {
		Sm4TestKeys.useIntegrationKey();
	}

	@Test
	@DisplayName("SM4-GCM 写入非确定性密文（零 ECB），篡改标签 fail-closed，兼容解密历史 ECB 密文")
	void sm4GcmNonDeterministicAndBackwardCompatibleWithEcb() throws Exception {
		String plain = "110101199001011234";
		String c1 = Sm4Util.encryptGcm(plain);
		String c2 = Sm4Util.encrypt(plain);

		assertThat(c1).startsWith(Sm4Util.GCM_PREFIX);
		assertThat(c2).startsWith(Sm4Util.GCM_PREFIX);
		assertThat(c1).isNotEqualTo(c2);
		assertThat(Sm4Util.looksLikeCipher(c1)).isTrue();
		assertThat(Sm4Util.canDecrypt(c1)).isTrue();
		assertThat(Sm4Util.decrypt(c1)).isEqualTo(plain);
		assertThat(Sm4Util.decrypt(c2)).isEqualTo(plain);

		// 篡改密文末字节 → GCM 认证标签校验失败，fail-closed 返回 null
		String tampered = c1.substring(0, c1.length() - 2) + (c1.endsWith("AA") ? "BB" : "AA");
		long beforeFail = Sm4Util.decryptFailures();
		assertThat(Sm4Util.decrypt(tampered)).isNull();
		assertThat(Sm4Util.decryptFailures()).isGreaterThan(beforeFail);

		// 历史 SM4-ECB 密文仍能无缝解密
		String legacyEcb = SmUtil.sm4(Sm4Util.parseKey(MASTER_HEX)).encryptBase64(plain);
		assertThat(legacyEcb).doesNotStartWith(Sm4Util.GCM_PREFIX);
		assertThat(Sm4Util.canDecrypt(legacyEcb)).isTrue();
		assertThat(Sm4Util.decrypt(legacyEcb)).isEqualTo(plain);

		// Sm4GcmTypeHandler 入库写 gcm: 密文、查询解密 GCM 与历史 ECB
		Sm4GcmTypeHandler handler = new Sm4GcmTypeHandler();
		PreparedStatement ps = mock(PreparedStatement.class);
		handler.setNonNullParameter(ps, 1, plain, null);
		var cap = org.mockito.ArgumentCaptor.forClass(String.class);
		verify(ps).setString(eq(1), cap.capture());
		assertThat(cap.getValue()).startsWith(Sm4Util.GCM_PREFIX);
		assertThat(Sm4Util.decrypt(cap.getValue())).isEqualTo(plain);

		ResultSet rs = mock(ResultSet.class);
		when(rs.getString("id_card")).thenReturn(cap.getValue(), legacyEcb);
		assertThat(handler.getNullableResult(rs, "id_card")).isEqualTo(plain);
		assertThat(handler.getNullableResult(rs, "id_card")).isEqualTo(plain);
	}

	@Test
	@DisplayName("BlindIndexService 强制索引密钥与主密钥分离，支持精确哈希与 3-gram 模糊检索且不暴露明文/JSON 泄漏")
	void blindIndexKeySeparationAndSearchableFieldPopulation() throws Exception {
		byte[] master = Sm4Util.parseKey(MASTER_HEX);
		byte[] index = BlindIndexService.parseIndexKeyMaterial(INDEX_HEX);

		assertThatThrownBy(() -> new BlindIndexService(master, master))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("MUGSUN_SM4_INDEX_KEY");

		BlindIndexService service = new BlindIndexService(index, master);
		assertThat(service.exactKeySnapshotForTest()).isNotEqualTo(master);

		SysUser user = new SysUser();
		user.setUsername("alice");
		user.setPhone("13800138000");
		user.setIdCard("110101199001011234");

		service.populateEntity(user);

		assertThat(user.getIdCardHash()).hasSize(64).doesNotContain("110101");
		assertThat(user.getIdCardBidx()).startsWith(" ").endsWith(" ").doesNotContain("110101");
		assertThat(user.getPhoneHash()).hasSize(64).doesNotContain("13800");
		assertThat(user.getPhoneBidx()).startsWith(" ").endsWith(" ").doesNotContain("13800");

		// 精确哈希可稳定命中（忽略前后空格/大小写），且与存量 HKDF-SM3 向量逐位兼容
		assertThat(user.getIdCardHash())
			.isEqualTo("e2066331ab76dcdcab15ea9e3ccade8bf18578684cdf8cab80ac9cfa27140070");
		assertThat(user.getIdCardBidx())
			.isEqualTo(" 444113cbd1468bdf ceeb188d00209551 b9d3d22208df7e25 1424e36ac0de513f"
				+ " 080575a03e768cda 958437326c495118 fc56e6c7d19bea1e 498945c118bd5353"
				+ " 4e6f00314095bfbf 84d78d40b1067359 08fae34b0ddb9da1 c0ecafbdf2ba8c52 ");
		assertThat(service.exactHash(" 110101199001011234 ")).isEqualTo(user.getIdCardHash());
		assertThat(service.exactHash("110101199001019999")).isNotEqualTo(user.getIdCardHash());

		// 3-gram 模糊检索：子串 "199001" 的全部 3-gram 令牌均命中 idCardBidx
		List<String> fuzzyTokens = service.queryNgramTokens("199001", 3);
		assertThat(fuzzyTokens).isNotEmpty();
		for (String token : fuzzyTokens) {
			assertThat(user.getIdCardBidx()).contains(token);
		}
		List<String> phoneTokens = service.queryNgramTokens("13800", 3);
		assertThat(phoneTokens).isNotEmpty();
		for (String token : phoneTokens) {
			assertThat(user.getPhoneBidx()).contains(token);
		}
		// 非匹配子串不会全部命中
		List<String> nonMatch = service.queryNgramTokens("999999", 3);
		assertThat(nonMatch).anyMatch(t -> !user.getIdCardBidx().contains(t));

		// @JsonIgnore 保证盲索引列永不序列化到 API 响应
		String json = TestJson.prodObjectMapper().writeValueAsString(user);
		assertThat(json)
			.doesNotContain("idCardHash")
			.doesNotContain("idCardBidx")
			.doesNotContain("phoneHash")
			.doesNotContain("phoneBidx");
	}
}
