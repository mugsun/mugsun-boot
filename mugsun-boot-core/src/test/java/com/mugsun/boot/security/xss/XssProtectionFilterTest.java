package com.mugsun.boot.security.xss;

import tools.jackson.databind.ObjectMapper;
import com.mugsun.boot.security.CachedBodyRequestWrapper;
import com.mugsun.boot.support.TestJson;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class XssProtectionFilterTest {

	private final ObjectMapper objectMapper = TestJson.prodObjectMapper();

	@SuppressWarnings("unchecked")
	private XssProtectionFilter filterOf(XssProperties props, RequestMappingHandlerMapping mapping) {
		ObjectProvider<RequestMappingHandlerMapping> provider = mock(ObjectProvider.class);
		when(provider.getIfAvailable()).thenReturn(mapping);
		return new XssProtectionFilter(props, objectMapper, provider);
	}

	@Test
	@DisplayName("默认关闭时原样放行")
	void disabledPassesThrough() throws Exception {
		XssProperties props = new XssProperties();
		XssProtectionFilter filter = filterOf(props, null);
		MockHttpServletRequest req = new MockHttpServletRequest("GET", "/system/notice/page");
		req.setParameter("title", "<script>alert(1)</script>");
		MockHttpServletResponse resp = new MockHttpServletResponse();
		AtomicReference<String> seen = new AtomicReference<>();

		filter.doFilter(req, resp, (r, s) -> seen.set(r.getParameter("title")));
		assertThat(seen.get()).isEqualTo("<script>alert(1)</script>");
	}

	@Test
	@DisplayName("REJECT 模式拦截 Query 和 JSON 中的恶意脚本并返回 400")
	void rejectModeBlocksQueryAndJson() throws Exception {
		XssProperties props = new XssProperties();
		props.setEnabled(true);
		props.setMode(XssMode.REJECT);
		XssProtectionFilter filter = filterOf(props, null);

		MockHttpServletRequest queryReq = new MockHttpServletRequest("GET", "/system/param/page");
		queryReq.setParameter("name", "<img src=x onerror=alert(1)>");
		MockHttpServletResponse queryResp = new MockHttpServletResponse();
		filter.doFilter(queryReq, queryResp, (r, s) -> {
			throw new AssertionError("should have been blocked");
		});
		assertThat(queryResp.getStatus()).isEqualTo(400);
		assertThat(queryResp.getContentAsString()).contains("\"code\":400");

		MockHttpServletRequest jsonReq = new MockHttpServletRequest("POST", "/system/param/submit");
		jsonReq.setContentType("application/json");
		jsonReq.setContent("{\"paramName\":\"<script>alert(1)</script>\",\"paramValue\":\"ok\"}".getBytes(StandardCharsets.UTF_8));
		MockHttpServletResponse jsonResp = new MockHttpServletResponse();
		filter.doFilter(new CachedBodyRequestWrapper(jsonReq), jsonResp, (r, s) -> {
			throw new AssertionError("should have been blocked");
		});
		assertThat(jsonResp.getStatus()).isEqualTo(400);
	}

	@Test
	@DisplayName("CLEAN 模式清洗 JSON 中的脚本但保留安全字段与比较符号")
	void cleanModeSanitizesJson() throws Exception {
		XssProperties props = new XssProperties();
		props.setEnabled(true);
		props.setMode(XssMode.CLEAN);
		XssProtectionFilter filter = filterOf(props, null);

		MockHttpServletRequest req = new MockHttpServletRequest("POST", "/system/param/submit");
		req.setContentType("application/json");
		req.setContent("{\"name\":\"正常<script>alert(1)</script>标题\",\"expr\":\"a < 10 && b > 5\"}".getBytes(StandardCharsets.UTF_8));
		MockHttpServletResponse resp = new MockHttpServletResponse();
		AtomicReference<String> receivedBody = new AtomicReference<>();

		FilterChain chain = (r, s) -> receivedBody.set(new String(r.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
		filter.doFilter(new CachedBodyRequestWrapper(req), resp, chain);

		assertThat(resp.getStatus()).isEqualTo(200);
		var node = objectMapper.readTree(receivedBody.get());
		assertThat(node.path("name").asText()).isEqualTo("正常标题");
		assertThat(node.path("expr").asText()).isEqualTo("a < 10 && b > 5");
	}

	@Test
	@DisplayName("@XssIgnore 与 skipPaths 豁免拦截")
	void xssIgnoreAndSkipPathsBypass() throws Exception {
		XssProperties props = new XssProperties();
		props.setEnabled(true);
		props.setMode(XssMode.REJECT);

		// 1) skipPaths
		XssProtectionFilter skipFilter = filterOf(props, null);
		MockHttpServletRequest skipReq = new MockHttpServletRequest("POST", "/track/collect");
		skipReq.setContentType("application/json");
		skipReq.setContent("{\"html\":\"<script>x</script>\"}".getBytes(StandardCharsets.UTF_8));
		MockHttpServletResponse skipResp = new MockHttpServletResponse();
		AtomicReference<Boolean> passed = new AtomicReference<>(false);
		skipFilter.doFilter(new CachedBodyRequestWrapper(skipReq), skipResp, (r, s) -> passed.set(true));
		assertThat(passed.get()).isTrue();

		// 2) @XssIgnore
		RequestMappingHandlerMapping mapping = mock(RequestMappingHandlerMapping.class);
		HandlerMethod hm = new HandlerMethod(new DummyController(), DummyController.class.getMethod("ignored"));
		when(mapping.getHandler(any(HttpServletRequest.class))).thenReturn(new HandlerExecutionChain(hm));
		XssProtectionFilter ignoreFilter = filterOf(props, mapping);

		MockHttpServletRequest ignoreReq = new MockHttpServletRequest("POST", "/system/rich/save");
		ignoreReq.setContentType("application/json");
		ignoreReq.setContent("{\"content\":\"<script>1</script>\"}".getBytes(StandardCharsets.UTF_8));
		MockHttpServletResponse ignoreResp = new MockHttpServletResponse();
		passed.set(false);
		ignoreFilter.doFilter(new CachedBodyRequestWrapper(ignoreReq), ignoreResp, (r, s) -> passed.set(true));
		assertThat(passed.get()).isTrue();
	}

	@Test
	@DisplayName("开关打开时 /inner 内部接口整段跳过：正文与参数原样透传（架构第 7 项）")
	void innerPathBypassesEvenWhenEnabledStrict() throws Exception {
		XssProperties props = new XssProperties();
		props.setEnabled(true);
		props.setMode(XssMode.REJECT);
		XssProtectionFilter filter = filterOf(props, null);

		String body = "{\"html\":\"<script>alert(1)</script>\",\"expr\":\"a < 10\"}";
		MockHttpServletRequest req = new MockHttpServletRequest("POST", "/inner/ai/flow/approval");
		req.setContentType("application/json");
		req.setContent(body.getBytes(StandardCharsets.UTF_8));
		req.setParameter("q", "<img src=x onerror=alert(1)>");
		MockHttpServletResponse resp = new MockHttpServletResponse();
		AtomicReference<Object> seenRequest = new AtomicReference<>();
		AtomicReference<String> seenBody = new AtomicReference<>();
		AtomicReference<String> seenParam = new AtomicReference<>();

		// 跳过路径不包装请求、直接原样放行：内部调用正文先过验签、再按原文给业务方，改写会让两者不一致
		filter.doFilter(req, resp, (r, s) -> {
			seenRequest.set(r);
			seenBody.set(new String(r.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
			seenParam.set(r.getParameter("q"));
		});

		assertThat(resp.getStatus()).isEqualTo(200);
		assertThat(seenRequest.get()).isSameAs(req);
		assertThat(seenBody.get()).isEqualTo(body);
		assertThat(seenParam.get()).isEqualTo("<img src=x onerror=alert(1)>");
	}

	@Test
	@DisplayName("默认形态：开关关闭，且默认跳过清单包含 /inner/**")
	void defaultsAreDisabledAndSkipInner() {
		XssProperties props = new XssProperties();
		assertThat(props.isEnabled()).isFalse();
		assertThat(props.getSkipPaths()).contains("/inner/**");
	}

	static class DummyController {
		@XssIgnore
		public void ignored() {
		}
	}
}
