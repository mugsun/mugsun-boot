package com.mugsun.boot.security;

import com.mugsun.boot.gen.GenDatasourceService;
import com.mugsun.boot.gen.GenService;
import com.mugsun.boot.gen.mapper.GenDatasourceMapper;
import com.mugsun.core.tool.exception.ServiceException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import java.net.InetAddress;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link JdbcUrlValidator} 全分支安全回归测试：
 * 覆盖格式校验、内嵌库封禁、高危 RCE 参数、多层百分号编码绕过、多方言主机提取与 IPv4/IPv6 云元数据 SSRF 阻断。
 */
class JdbcUrlValidatorTest {

	@Test
	void rejectsNullBlankAndNonJdbcPrefix() {
		assertThatThrownBy(() -> JdbcUrlValidator.validate(null))
			.isInstanceOf(ServiceException.class).hasMessageContaining("不能为空");
		assertThatThrownBy(() -> JdbcUrlValidator.validate("   "))
			.isInstanceOf(ServiceException.class).hasMessageContaining("不能为空");
		assertThatThrownBy(() -> JdbcUrlValidator.validate("http://127.0.0.1:5432/db"))
			.isInstanceOf(ServiceException.class).hasMessageContaining("须以 jdbc: 开头");
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"jdbc:h2:mem:test",
		"jdbc:h2",
		"jdbc:hsqldb:mem:test",
		"jdbc:derby:memory:test",
		"jdbc:sqlite::memory:",
		"jdbc:log4jdbc:postgresql://127.0.0.1:5432/db"
	})
	void rejectsBannedEmbeddedSchemes(String url) {
		assertThatThrownBy(() -> JdbcUrlValidator.validate(url))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("禁止使用内嵌库连接串");
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"jdbc:mysql://127.0.0.1:3306/db?autoDeserialize=true",
		"jdbc:mysql://127.0.0.1:3306/db?allowLoadLocalInfile=true",
		"jdbc:mysql://127.0.0.1:3306/db?autoDeserialize",
		"jdbc:postgresql://127.0.0.1:5432/db?socketFactory=org.springframework.context.support.ClassPathXmlApplicationContext",
		"jdbc:postgresql://127.0.0.1:5432/db?loggerFile=/tmp/pwn",
		"jdbc:postgresql://127.0.0.1:5432/db?sslfactory=org.example.Evil",
		"jdbc:dm://127.0.0.1:5236;init=RUNSCRIPT",
		"jdbc:dm://127.0.0.1:5236;sslfactory=org.example.Evil",
		"jdbc:dm://127.0.0.1:5236;myCustomInterceptor=evil",
		"jdbc:mysql://127.0.0.1:3306/db?foo=1&customDeserialMode=on",
		"jdbc:mysql://127.0.0.1:3306/db?=ignored&loggerFile=/tmp/pwn",
		// 单层、双层与三层百分号编码绕过黑名单
		"jdbc:mysql://127.0.0.1:3306/db?%61utoDeserialize=true",
		"jdbc:mysql://127.0.0.1:3306/db?%2561utoDeserialize=true",
		"jdbc:mysql://127.0.0.1:3306/db?%252561utoDeserialize=true"
	})
	void rejectsDangerousDriverParametersIncludingMultiLayerEncoding(String url) {
		assertThatThrownBy(() -> JdbcUrlValidator.validate(url))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("高危参数");
	}

	@Test
	void decodeStopsAfterThreeRoundsAndHandlesMalformedPercentSafely() {
		assertThat(JdbcUrlValidator.decode("plain")).isEqualTo("plain");
		assertThat(JdbcUrlValidator.decode("%61")).isEqualTo("a");
		assertThat(JdbcUrlValidator.decode("%2561")).isEqualTo("a");
		assertThat(JdbcUrlValidator.decode("%252561")).isEqualTo("a");
		// 第 4 层编码到达 3 轮上限停止，防嵌套编码 DoS
		assertThat(JdbcUrlValidator.decode("%25252561")).isEqualTo("%61");
		// 解码后结果仍含字面 % 但不再变化时提前 break；非合法 %ZZ 容错返回原串
		assertThat(JdbcUrlValidator.decode("a%25b")).isEqualTo("a%b");
		assertThat(JdbcUrlValidator.decode("note=%ZZ")).isEqualTo("note=%ZZ");
		assertThat(JdbcUrlValidator.validate("jdbc:postgresql://127.0.0.1:5432/db?note=%ZZ"))
			.isEqualTo("jdbc:postgresql://127.0.0.1:5432/db?note=%ZZ");
		// 无冒号但合法 scheme 亦返回去空白原串
		assertThat(JdbcUrlValidator.validate("  jdbc:postgresql  ")).isEqualTo("jdbc:postgresql");
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"jdbc:postgresql://169.254.169.254:5432/app",
		"jdbc:postgresql://169.254.170.2:5432/app",
		"jdbc:postgresql://169.254.169.254",
		"jdbc:postgresql://user:pass@169.254.169.254:5432/app",
		"jdbc:postgresql://169.254.169.254?sslmode=disable",
		"jdbc:postgresql://169.254.169.254;sslmode=disable",
		"jdbc:mysql://100.100.100.200:3306/app",
		"jdbc:postgresql://[fd00:ec2::254]:5432/app",
		"jdbc:postgresql://[::ffff:169.254.169.254]:5432/app",
		"jdbc:postgresql://[::ffff:100.100.100.200]:5432/app",
		"jdbc:postgresql://[::169.254.169.254]:5432/app",
		"jdbc:postgresql://[64:ff9b::169.254.169.254]:5432/app",
		"jdbc:postgresql://[2002:a9fe:a9fe::1]:5432/app",
		"jdbc:postgresql://metadata.google.internal:5432/app",
		"jdbc:postgresql://metadata.aws.internal:5432/app",
		"jdbc:postgresql://metadata.azure.internal:5432/app",
		"jdbc:postgresql://instance-data:5432/app",
		"jdbc:postgresql://db.example.com:5432,169.254.169.254:5432/app",
		"jdbc:dm://169.254.169.254:5236",
		"jdbc:oracle:thin:@169.254.169.254:1521:orcl",
		"jdbc:oracle:thin:@169.254.169.254",
		"jdbc:oracle:thin:@a.local:1521,169.254.169.254:1521;foo=1",
		"jdbc:oracle:thin:@//169.254.169.254:1521/orcl",
		"jdbc:oracle:thin:@(DESCRIPTION=(ADDRESS=(PROTOCOL=TCP)(HOST=169.254.169.254)(PORT=1521)))",
		"jdbc:oracle:thin:@(DESCRIPTION=(ADDRESS=(PROTOCOL=TCP)(HOST=[fd00:ec2::254])(PORT=1521)))"
	})
	void cloudMetadataJdbcUrlsAreRejected(String url) {
		assertThatThrownBy(() -> JdbcUrlValidator.validate(url))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("云元数据");
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"jdbc:postgresql://127.0.0.1:5432/mugsun",
		"jdbc:postgresql://10.0.1.25:5432/mugsun?sslmode=require&connectTimeout=5",
		"jdbc:postgresql://169.253.169.254:5432/mugsun",
		"jdbc:postgresql://100.100.100.201:5432/mugsun",
		"jdbc:postgresql://[::1]:5432/mugsun",
		"jdbc:postgresql://[2001:db8::1]:5432/mugsun",
		"jdbc:postgresql://[::]:5432/mugsun",
		"jdbc:postgresql://localhost:5432/mugsun",
		"jdbc:postgresql://db-internal.nonexistent.invalid:5432/mugsun",
		"jdbc:postgresql://127.0.0.1:5432/mugsun;schema=public?a=1&",
		"jdbc:dm://192.168.1.50:5236",
		"jdbc:oracle:thin:@//10.0.1.25:1521/orcl"
	})
	void legitimateDatabaseUrlsAreAllowedAndReturnedTrimmed(String url) {
		assertThat(JdbcUrlValidator.validate("  " + url + "  ")).isEqualTo(url);
	}

	@Test
	void isCloudMetadataCoversAllIpv6EmbeddingVariantsAndNearMisses() throws Exception {
		// 命中的全部 IPv4 / IPv6 形态
		assertThat(JdbcUrlValidator.isCloudMetadata(InetAddress.getByName("169.254.169.254"))).isTrue();
		assertThat(JdbcUrlValidator.isCloudMetadata(InetAddress.getByName("100.100.100.200"))).isTrue();
		assertThat(JdbcUrlValidator.isCloudMetadata(InetAddress.getByName("fd00:ec2::254"))).isTrue();
		assertThat(JdbcUrlValidator.isCloudMetadata(InetAddress.getByAddress(
			new byte[]{0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff, (byte) 169, (byte) 254, (byte) 169, (byte) 254}))).isTrue();
		assertThat(JdbcUrlValidator.isCloudMetadata(InetAddress.getByAddress(
			new byte[]{0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 169, (byte) 254, 0, 1}))).isTrue();
		assertThat(JdbcUrlValidator.isCloudMetadata(InetAddress.getByAddress(
			new byte[]{0, 0x64, (byte) 0xff, (byte) 0x9b, 0, 0, 0, 0, 0, 0, 0, 0, 100, 100, 100, (byte) 200}))).isTrue();
		assertThat(JdbcUrlValidator.isCloudMetadata(InetAddress.getByAddress(
			new byte[]{0x20, 0x02, (byte) 169, (byte) 254, (byte) 169, (byte) 254, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1}))).isTrue();

		// 边界非元数据地址（防止条件变异误伤）
		assertThat(JdbcUrlValidator.isCloudMetadata(InetAddress.getByName("169.253.169.254"))).isFalse();
		assertThat(JdbcUrlValidator.isCloudMetadata(InetAddress.getByName("168.254.169.254"))).isFalse();
		assertThat(JdbcUrlValidator.isCloudMetadata(InetAddress.getByName("100.100.100.201"))).isFalse();
		assertThat(JdbcUrlValidator.isCloudMetadata(InetAddress.getByName("100.100.101.200"))).isFalse();
		assertThat(JdbcUrlValidator.isCloudMetadata(InetAddress.getByName("100.101.100.200"))).isFalse();
		assertThat(JdbcUrlValidator.isCloudMetadata(InetAddress.getByName("101.100.100.200"))).isFalse();
		assertThat(JdbcUrlValidator.isCloudMetadata(InetAddress.getByName("::"))).isFalse();
		assertThat(JdbcUrlValidator.isCloudMetadata(InetAddress.getByName("::1"))).isFalse();
		assertThat(JdbcUrlValidator.isCloudMetadata(InetAddress.getByName("2001:db8::1"))).isFalse();
		// NAT64 非零中间字节不命中
		assertThat(JdbcUrlValidator.isCloudMetadata(InetAddress.getByAddress(
			new byte[]{0, 0x64, (byte) 0xff, (byte) 0x9b, 0, 1, 0, 0, 0, 0, 0, 0, (byte) 169, (byte) 254, (byte) 169, (byte) 254}))).isFalse();
	}

	@Test
	void genDatasourceSaveRejectsMetadataUrlBeforeProbingOrWriting() {
		GenDatasourceMapper mapper = Mockito.mock(GenDatasourceMapper.class);
		GenDatasourceService service = new GenDatasourceService(mapper, Mockito.mock(GenService.class));

		assertThatThrownBy(() -> service.save(
			null, "元数据探测", "jdbc:postgresql://169.254.169.254:5432/app", "reader", "secret", ""))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("云元数据");

		Mockito.verifyNoInteractions(mapper);
	}

	@Test
	void extractHostsCoversMultiHostDelimitersBracketsAndEdgeCases() {
		assertThat(JdbcUrlValidator.extractHosts("jdbc:postgresql://a.local:5432,b.local:5433/db"))
			.containsExactly("a.local", "b.local");
		assertThat(JdbcUrlValidator.extractHosts("jdbc:postgresql://user:pwd@c.local:5432?k=v/x;z=1"))
			.containsExactly("c.local");
		assertThat(JdbcUrlValidator.extractHosts("jdbc:postgresql://d.local;p=1/x?k=v"))
			.containsExactly("d.local");
		assertThat(JdbcUrlValidator.extractHosts("jdbc:postgresql://e.local/db?k=v;p=1"))
			.containsExactly("e.local");
		assertThat(JdbcUrlValidator.extractHosts("jdbc:postgresql:///localdb")).isEmpty();
		assertThat(JdbcUrlValidator.extractHosts("jdbc:postgresql://@10.0.0.9:5432/db"))
			.containsExactly("10.0.0.9");
		assertThat(JdbcUrlValidator.extractHosts("jdbc:oracle:thin:@/orcl")).isEmpty();
		assertThat(JdbcUrlValidator.extractHosts("jdbc:postgresql://[a]:5432,[]:5432,[unclosed,:5432,,[fe80::1]/db"))
			.containsExactly("a", "fe80::1");
		assertThat(JdbcUrlValidator.extractHosts("jdbc:oracle:thin:@(DESCRIPTION=(ADDRESS=(HOST=[10.1.2.3])(PORT=1521)))"))
			.containsExactly("10.1.2.3");
		assertThat(JdbcUrlValidator.extractHosts("jdbc:oracle:thin:@10.2.3.4:1521/orcl"))
			.containsExactly("10.2.3.4");
		assertThat(JdbcUrlValidator.extractHosts("jdbc:oracle:thin:@10.2.3.5"))
			.containsExactly("10.2.3.5");
		assertThat(JdbcUrlValidator.extractHosts("jdbc:postgresql:no-slash-no-at")).isEmpty();
	}
}
