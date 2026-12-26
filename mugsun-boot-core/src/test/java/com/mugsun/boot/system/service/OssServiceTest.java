package com.mugsun.boot.system.service;

import com.mugsun.boot.common.constant.OssConstants;
import com.mugsun.boot.system.entity.SysOss;
import com.mugsun.boot.system.mapper.SysOssMapper;
import com.mugsun.core.tool.api.ResultCode;
import com.mugsun.core.tool.exception.ServiceException;
import org.dromara.x.file.storage.core.FileStorageService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * {@link OssService#probe(SysOss)} SSRF 防护单元测试。
 */
class OssServiceTest {

	@Test
	@DisplayName("probe 拦截 127.0.0.1 回环地址，不建立任何 TCP 连接")
	void probeBlocksLoopbackWithoutOpeningSocket() throws Exception {
		AtomicBoolean accepted = new AtomicBoolean(false);
		try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
			Thread listener = Thread.ofVirtual().start(() -> {
				try (var ignored = server.accept()) {
					accepted.set(true);
				} catch (Exception ignored) {
					// 关闭 server 时正常退出
				}
			});
			OssService service = new OssService(mock(FileStorageService.class), mock(SysOssMapper.class));
			SysOss oss = minio("http://127.0.0.1:" + server.getLocalPort());

			assertThatThrownBy(() -> service.probe(oss))
				.isInstanceOfSatisfying(ServiceException.class, ex -> {
					assertThat(ex.getResultCode()).isEqualTo(ResultCode.FAILURE);
					assertThat(ex.getResultCode().getCode()).isEqualTo(400);
					assertThat(ex.getMessage()).contains("禁止访问");
				});
			server.close();
			listener.join(1000);
			assertThat(accepted.get()).as("拦截前不得向 127.0.0.1 发起 socket 连接").isFalse();
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"http://169.254.169.254",
		"http://169.254.169.254:80",
		"169.254.169.254",
		"http://100.100.100.200",
		"http://metadata.google.internal",
		"http://[fd00:ec2::254]"
	})
	@DisplayName("probe 拦截云元数据地址（169.254.169.254 等）")
	void probeBlocksCloudMetadata(String endpoint) {
		OssService service = new OssService(mock(FileStorageService.class), mock(SysOssMapper.class));
		SysOss oss = minio(endpoint);

		assertThatThrownBy(() -> service.probe(oss))
			.isInstanceOfSatisfying(ServiceException.class, ex -> {
				assertThat(ex.getResultCode()).isEqualTo(ResultCode.FAILURE);
				assertThat(ex.getResultCode().getCode()).isEqualTo(400);
				assertThat(ex.getMessage()).contains("云元数据");
			});
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"http://10.0.0.1:9000",
		"10.0.0.1:9000",
		"http://172.16.0.1:9000",
		"http://192.168.1.1:9000",
		"http://localhost:9000",
		"http://[::1]:9000"
	})
	@DisplayName("probe 默认拦截私网与回环地址（10.0.0.1 等）")
	void probeBlocksPrivateAndLoopbackAddresses(String endpoint) {
		OssService service = new OssService(mock(FileStorageService.class), mock(SysOssMapper.class));
		SysOss oss = minio(endpoint);

		assertThatThrownBy(() -> service.probe(oss))
			.isInstanceOfSatisfying(ServiceException.class, ex -> {
				assertThat(ex.getResultCode()).isEqualTo(ResultCode.FAILURE);
				assertThat(ex.getResultCode().getCode()).isEqualTo(400);
				assertThat(ex.getMessage()).contains("禁止访问");
			});
	}

	@Test
	@DisplayName("probe 拦截解析为私网或云元数据 IP 的域名（防 DNS 绕过）")
	void probeBlocksDomainResolvingToPrivateOrMetadataIp() {
		OssService privateDnsService = new OssService(
			mock(FileStorageService.class), mock(SysOssMapper.class), List.of(),
			host -> new InetAddress[]{InetAddress.getByName("10.0.0.1")});
		assertThatThrownBy(() -> privateDnsService.probe(minio("https://minio.evil.example")))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("禁止访问");

		OssService metadataDnsService = new OssService(
			mock(FileStorageService.class), mock(SysOssMapper.class), List.of("minio.evil.example"),
			host -> new InetAddress[]{InetAddress.getByName("169.254.169.254")});
		assertThatThrownBy(() -> metadataDnsService.probe(minio("https://minio.evil.example")))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("云元数据");
	}

	@Test
	@DisplayName("显式加入白名单的内网地址可探测通过，但云元数据即便入白名单仍被无条件阻断")
	void probeAllowsAllowlistedPrivateHostButNeverMetadata() throws Exception {
		try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
			Thread listener = Thread.ofVirtual().start(() -> {
				try (var ignored = server.accept()) {
					// 模拟存储服务端接受连接
				} catch (Exception ignored) {
				}
			});
			OssService service = new OssService(
				mock(FileStorageService.class), mock(SysOssMapper.class),
				List.of("127.0.0.1", "169.254.169.254", "metadata.google.internal"));

			String msg = service.probe(minio("http://127.0.0.1:" + server.getLocalPort()));
			assertThat(msg).contains("测试通过");
			listener.join(1000);

			assertThatThrownBy(() -> service.probe(minio("http://169.254.169.254")))
				.isInstanceOf(ServiceException.class)
				.hasMessageContaining("云元数据");
			assertThatThrownBy(() -> service.probe(minio("http://metadata.google.internal")))
				.isInstanceOf(ServiceException.class)
				.hasMessageContaining("云元数据");
		}
	}

	@Test
	@DisplayName("probe 拒绝非 http/https 协议")
	void probeRejectsNonHttpScheme() {
		OssService service = new OssService(mock(FileStorageService.class), mock(SysOssMapper.class));
		assertThatThrownBy(() -> service.probe(minio("ftp://s3.example.com:21")))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("仅支持 http 或 https");
	}

	private static SysOss minio(String endpoint) {
		SysOss oss = new SysOss();
		oss.setOssCode("minio-ssrf-test");
		oss.setCategory(OssConstants.CATEGORY_MINIO);
		oss.setEndpoint(endpoint);
		oss.setBucketName("demo-bucket");
		oss.setAccessKey("ak-demo");
		oss.setSecretKey("sk-demo");
		return oss;
	}
}
