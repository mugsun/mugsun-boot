package com.mugsun.boot.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link RequestBodyCacheFilter} 完整边界测试：
 * WS 升级直通、multipart 大小写直通、白名单前缀直通、常规 JSON 请求体可重复读取、超 2MB 请求体直接 413 拒绝。
 */
class RequestBodyCacheFilterTest {

	private final RequestBodyCacheFilter filter = new RequestBodyCacheFilter();

	@Test
	void webSocketUpgradeOnNonExcludedPathPassesThroughUnwrapped() throws Exception {
		// 刻意使用非白名单路径，单独验证 Upgrade: websocket 判定本身生效
		MockHttpServletRequest req = new MockHttpServletRequest("GET", "/system/custom-stream");
		req.addHeader("Upgrade", "WebSocket");
		req.addHeader("Connection", "Upgrade");
		MockHttpServletResponse res = new MockHttpServletResponse();

		AtomicReference<Object> seen = new AtomicReference<>();
		filter.doFilter(req, res, (r, s) -> seen.set(r));

		assertThat(seen.get()).isSameAs(req);
	}

	@Test
	void multipartContentTypeCaseInsensitivePassesThroughUnwrapped() throws Exception {
		MockHttpServletRequest req = new MockHttpServletRequest("POST", "/system/notice/save");
		req.setContentType("MULTIPART/form-data; boundary=---abc");
		MockHttpServletResponse res = new MockHttpServletResponse();

		AtomicReference<Object> seen = new AtomicReference<>();
		filter.doFilter(req, res, (r, s) -> seen.set(r));

		assertThat(seen.get()).isSameAs(req);
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"/system/oss/upload", "/system/file/put", "/ws/message", "/actuator/health",
		"/warm-flow/design", "/v3/api-docs/default", "/doc.html", "/swagger-ui/index.html"
	})
	void excludedPrefixesPassThroughUnwrapped(String uri) throws Exception {
		MockHttpServletRequest req = new MockHttpServletRequest("POST", uri);
		req.setContentType("application/json");
		req.setContent("{\"a\":1}".getBytes(StandardCharsets.UTF_8));
		MockHttpServletResponse res = new MockHttpServletResponse();

		AtomicReference<Object> seen = new AtomicReference<>();
		filter.doFilter(req, res, (r, s) -> seen.set(r));

		assertThat(seen.get()).isSameAs(req);
	}

	@Test
	void regularRequestIsWrappedAndBodyReadableMultipleTimes() throws Exception {
		MockHttpServletRequest req = new MockHttpServletRequest("POST", "/system/user/submit");
		req.setContentType("application/json");
		byte[] payload = "{\"username\":\"alice\"}".getBytes(StandardCharsets.UTF_8);
		req.setContent(payload);
		MockHttpServletResponse res = new MockHttpServletResponse();

		AtomicReference<HttpServletRequest> seen = new AtomicReference<>();
		AtomicReference<String> firstRead = new AtomicReference<>();
		AtomicReference<String> secondRead = new AtomicReference<>();
		FilterChain chain = (r, s) -> {
			HttpServletRequest hr = (HttpServletRequest) r;
			seen.set(hr);
			firstRead.set(new String(hr.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
			secondRead.set(new String(hr.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
		};
		filter.doFilter(req, res, chain);

		assertThat(seen.get()).isInstanceOf(CachedBodyRequestWrapper.class);
		assertThat(firstRead.get()).isEqualTo("{\"username\":\"alice\"}");
		assertThat(secondRead.get()).isEqualTo("{\"username\":\"alice\"}");
	}

	@Test
	void nullContentTypeNonExcludedRequestIsStillWrapped() throws Exception {
		MockHttpServletRequest req = new MockHttpServletRequest("POST", "/system/dict/submit");
		req.setContent("hello".getBytes(StandardCharsets.UTF_8));
		MockHttpServletResponse res = new MockHttpServletResponse();

		AtomicReference<Object> seen = new AtomicReference<>();
		filter.doFilter(req, res, (r, s) -> seen.set(r));

		assertThat(seen.get()).isInstanceOf(CachedBodyRequestWrapper.class);
	}

	@Test
	void nullUriIsNotExcluded() {
		assertThat(RequestBodyCacheFilter.isExcluded(null)).isFalse();
	}

	@Test
	void oversizedBodyReturns413JsonAndSkipsDownstreamChain() throws Exception {
		MockHttpServletRequest req = new MockHttpServletRequest("POST", "/system/user/submit");
		req.setContentType("application/json");
		req.setContent(new byte[2 * 1024 * 1024 + 1]);
		MockHttpServletResponse res = new MockHttpServletResponse();

		AtomicBoolean chainInvoked = new AtomicBoolean(false);
		filter.doFilter(req, res, (r, s) -> chainInvoked.set(true));

		assertThat(chainInvoked.get()).isFalse();
		assertThat(res.getStatus()).isEqualTo(413);
		assertThat(res.getContentType()).isEqualTo("application/json;charset=UTF-8");
		assertThat(res.getContentAsString())
			.contains("\"code\":413")
			.contains("\"success\":false")
			.contains("请求体过大")
			.contains("\"data\":null");
	}
}
