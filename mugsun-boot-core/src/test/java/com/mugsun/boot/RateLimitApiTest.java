package com.mugsun.boot;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.http.ResponseEntity;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 动态限流规则与触发日志端到端集成测试：
 * 配置入库 → 实时生效拦截（429 + Retry-After）→ 异步落触发日志 → 停用立即放行 → 自保护拒绝锁死管理路径。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RateLimitApiTest extends AbstractIntegrationTest {

	private static final String TS = String.valueOf(System.currentTimeMillis());
	private String adminToken;

	@BeforeAll
	void setup() {
		adminToken = loginAdmin();
	}

	@Test
	@DisplayName("未登录访问限流规则列表返回 401")
	void unauthenticatedReturns401() {
		ResponseEntity<String> resp = get("/system/rate-limit/page?pageNum=1&pageSize=10", null);
		assertThat(resp.getStatusCode().value()).isEqualTo(401);
	}

	@Test
	@DisplayName("新增规则即时生效拦截 429、记触发日志、停用即恢复、自保护拒绝限流管理路径")
	void dynamicRateLimitLifecycle() throws Exception {
		// 1) 自保护：禁止对 /system/rate-limit/** 自身配置限流
		Map<String, Object> selfRule = new HashMap<>();
		selfRule.put("ruleName", "非法自限流-" + TS);
		selfRule.put("ruleCode", "rl_self_" + TS);
		selfRule.put("pathPattern", "/system/rate-limit/**");
		selfRule.put("httpMethod", "ALL");
		selfRule.put("limitType", "GLOBAL");
		selfRule.put("limitCount", 1);
		selfRule.put("windowSeconds", 60);
		JsonNode selfResp = readBody(post("/system/rate-limit/submit", selfRule, adminToken));
		assertThat(selfResp.path("code").asInt()).isNotEqualTo(200);

		// 2) 创建针对 /ping 的限流规则（每 30 秒最多 2 次）
		String code = "rl_ping_" + TS;
		Map<String, Object> rule = new HashMap<>();
		rule.put("ruleName", "Ping限流测试-" + TS);
		rule.put("ruleCode", code);
		rule.put("pathPattern", "/ping");
		rule.put("httpMethod", "GET");
		rule.put("limitType", "IP");
		rule.put("limitCount", 2);
		rule.put("windowSeconds", 30);
		rule.put("status", 1);
		rule.put("remark", "集成测试");
		long ruleId = -1;
		try {
			JsonNode saved = readBody(post("/system/rate-limit/submit", rule, adminToken));
			assertThat(saved.path("code").asInt()).as("保存规则：" + saved).isEqualTo(200);

			// 重复编码拒绝
			JsonNode dup = readBody(post("/system/rate-limit/submit", rule, adminToken));
			assertThat(dup.path("code").asInt()).isNotEqualTo(200);

			JsonNode page = readBody(get("/system/rate-limit/page?pageNum=1&pageSize=20&name=Ping限流测试-" + TS, adminToken));
			assertThat(page.path("code").asInt()).isEqualTo(200);
			for (JsonNode row : page.path("data").path("records")) {
				if (code.equals(row.path("ruleCode").asText())) {
					ruleId = row.path("id").asLong();
					break;
				}
			}
			assertThat(ruleId).isPositive();

			// 3) 连续调用 /ping：前 2 次 200，第 3 次 429 且带 Retry-After
			assertThat(get("/ping", null).getStatusCode().value()).isEqualTo(200);
			assertThat(get("/ping", null).getStatusCode().value()).isEqualTo(200);
			ResponseEntity<String> blocked = get("/ping", null);
			assertThat(blocked.getStatusCode().value()).isEqualTo(429);
			assertThat(blocked.getHeaders().getFirst("Retry-After")).isNotBlank();
			assertThat(readBody(blocked).path("code").asInt()).isEqualTo(429);

			// 4) 轮询等待异步触发日志落库
			boolean foundLog = false;
			for (int i = 0; i < 20; i++) {
				JsonNode logs = readBody(get("/system/rate-limit/log/page?pageNum=1&pageSize=10&ruleCode=" + code, adminToken));
				if (logs.path("data").path("totalRow").asLong() > 0) {
					foundLog = true;
					break;
				}
				Thread.sleep(100);
			}
			assertThat(foundLog).as("应异步记录限流触发日志").isTrue();

			// 5) 停用后立即放行
			JsonNode disabled = readBody(post("/system/rate-limit/disable/" + ruleId, Map.of(), adminToken));
			assertThat(disabled.path("code").asInt()).isEqualTo(200);
			assertThat(get("/ping", null).getStatusCode().value()).isEqualTo(200);
		} finally {
			if (ruleId > 0) {
				post("/system/rate-limit/remove", List.of(ruleId), adminToken);
			}
			post("/system/rate-limit/log/clear", Map.of(), adminToken);
		}
	}
}
