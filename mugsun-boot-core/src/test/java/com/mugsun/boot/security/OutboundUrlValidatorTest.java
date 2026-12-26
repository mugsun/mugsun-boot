package com.mugsun.boot.security;

import com.mugsun.core.tool.exception.ServiceException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link OutboundUrlValidator} 单元测试：验证 SSRF 阻断、云元数据无条件拦截、白名单与 DNS 钉 IP。
 */
class OutboundUrlValidatorTest {

	@Test
	@DisplayName("公网 IP 与解析为公网 IP 的域名正常通过并返回钉定地址")
	void publicAddressesPassAndPinResolvedIp() throws Exception {
		InetAddress publicIp = InetAddress.getByName("93.184.216.34");
		OutboundUrlValidator.ResolvedEndpoint resolved = OutboundUrlValidator.resolveSafe(
			"https://oss.example.com/bucket", List.of(), host -> new InetAddress[]{publicIp});

		assertThat(resolved.primaryAddress()).isEqualTo(publicIp);
		assertThat(resolved.port()).isEqualTo(443);
		assertThat(resolved.addresses()).containsExactly(publicIp);
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"http://127.0.0.1:9000",
		"http://10.0.0.1:9000",
		"http://172.16.0.1:9000",
		"http://192.168.1.10:9000",
		"http://100.64.0.1:9000",
		"http://0.0.0.0:9000",
		"http://[::1]:9000",
		"http://[fc00::1]:9000",
		"http://[::ffff:10.0.0.1]:9000",
		"http://[64:ff9b::10.0.0.1]:9000",
		"http://[2002:0a00:0001::1]:9000",
		"http://localhost:9000",
		"http://minio.local:9000",
		"http://minio.internal:9000"
	})
	@DisplayName("默认拒绝全部回环、私网、CGNAT 与内网域名")
	void blocksPrivateAndLoopbackTargets(String url) {
		assertThatThrownBy(() -> OutboundUrlValidator.resolveSafe(url))
			.isInstanceOf(ServiceException.class);
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"http://169.254.169.254/latest/meta-data/",
		"http://169.254.170.2/",
		"http://100.100.100.200/latest/meta-data/",
		"http://[fd00:ec2::254]/",
		"http://[::ffff:169.254.169.254]/",
		"http://[64:ff9b::169.254.169.254]/",
		"http://metadata.google.internal/",
		"http://metadata.aws.internal/",
		"http://metadata.azure.internal/",
		"http://instance-data/"
	})
	@DisplayName("云元数据地址即使命中白名单也无条件阻断")
	void blocksCloudMetadataEvenWhenAllowlisted(String url) {
		List<String> allowAll = List.of(
			"169.254.169.254", "169.254.170.2", "100.100.100.200", "fd00:ec2::254",
			"::ffff:169.254.169.254", "64:ff9b::169.254.169.254",
			"metadata.google.internal", "metadata.aws.internal", "metadata.azure.internal", "instance-data");
		assertThatThrownBy(() -> OutboundUrlValidator.resolveSafe(url, allowAll, OutboundUrlValidator.SYSTEM_RESOLVER))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("云元数据");
	}

	@Test
	@DisplayName("精确主机与通配子域白名单可放行内网服务，非匹配子域仍被阻断")
	void allowlistSupportsExactAndWildcardSubdomain() throws Exception {
		InetAddress lanIp = InetAddress.getByName("10.10.0.5");
		OutboundUrlValidator.ResolvedEndpoint ok = OutboundUrlValidator.resolveSafe(
			"http://minio.corp.example:9000", List.of("*.corp.example"), host -> new InetAddress[]{lanIp});
		assertThat(ok.primaryAddress()).isEqualTo(lanIp);
		assertThat(ok.port()).isEqualTo(9000);

		assertThatThrownBy(() -> OutboundUrlValidator.resolveSafe(
			"http://corp.example:9000", List.of("*.corp.example"), host -> new InetAddress[]{lanIp}))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("禁止访问");
	}

	@Test
	@DisplayName("空地址、非法协议、缺主机或 DNS 解析失败均抛 ServiceException")
	void rejectsMalformedAndUnresolvableTargets() {
		assertThatThrownBy(() -> OutboundUrlValidator.resolveSafe(" "))
			.isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> OutboundUrlValidator.resolveSafe("file:///etc/passwd"))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("仅支持 http 或 https");
		assertThatThrownBy(() -> OutboundUrlValidator.resolveSafe("http:///no-host"))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("缺少主机名");
		assertThatThrownBy(() -> OutboundUrlValidator.resolveSafe(
			"https://missing.example", List.of(), host -> {
				throw new UnknownHostException(host);
			}))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("主机解析失败");
	}
}
