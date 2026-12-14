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
 * 节假日与工作日日历端到端集成测试：
 * 内置 2026 法定节假日校验、调休补班识别、工作日区间统计、顺延 N 个工作日、按年幂等导入及增删改缓存失效。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HolidayApiTest extends AbstractIntegrationTest {

	private String adminToken;

	@BeforeAll
	void setup() {
		adminToken = loginAdmin();
	}

	@Test
	@DisplayName("未登录查询节假日返回 401")
	void unauthenticatedReturns401() {
		ResponseEntity<String> resp = get("/system/holiday/check?date=2026-10-01", null);
		assertThat(resp.getStatusCode().value()).isEqualTo(401);
	}

	@Test
	@DisplayName("2026 法定节假日、调休补班、区间工作日统计与顺延计算准确")
	void statutory2026AndWorkdayArithmetic() {
		// 2026-10-01 国庆节 -> HOLIDAY, workday=false
		JsonNode nationalDay = readBody(get("/system/holiday/check?date=2026-10-01", adminToken)).path("data");
		assertThat(nationalDay.path("dayType").asText()).isEqualTo("HOLIDAY");
		assertThat(nationalDay.path("workday").asBoolean()).isFalse();
		assertThat(nationalDay.path("holidayName").asText()).isEqualTo("国庆节");

		// 2026-10-10 周六国庆调休补班 -> ADJUSTED_WORKDAY, workday=true
		JsonNode adjusted = readBody(get("/system/holiday/check?date=2026-10-10", adminToken)).path("data");
		assertThat(adjusted.path("dayType").asText()).isEqualTo("ADJUSTED_WORKDAY");
		assertThat(adjusted.path("workday").asBoolean()).isTrue();

		// 2026-10-17 普通周六 -> WEEKEND, workday=false
		JsonNode weekend = readBody(get("/system/holiday/check?date=2026-10-17", adminToken)).path("data");
		assertThat(weekend.path("dayType").asText()).isEqualTo("WEEKEND");
		assertThat(weekend.path("workday").asBoolean()).isFalse();

		// 区间统计：2026-09-30(三) 到 2026-10-12(一) 共 13 天
		// 工作日：9/30、10/8、10/9、10/10(补班)、10/12 = 5 天；法定节假日：10/1~10/7 = 7 天；普通周末：10/11 = 1 天
		JsonNode range = readBody(get("/system/holiday/workdays?start=2026-09-30&end=2026-10-12", adminToken)).path("data");
		assertThat(range.path("totalDays").asLong()).isEqualTo(13L);
		assertThat(range.path("workdayCount").asLong()).isEqualTo(5L);
		assertThat(range.path("holidayCount").asLong()).isEqualTo(7L);
		assertThat(range.path("restDayCount").asLong()).isEqualTo(8L);

		// 从 2026-09-30 顺延 3 个工作日：10/8(1)、10/9(2)、10/10 补班(3) -> 2026-10-10
		JsonNode added = readBody(get("/system/holiday/add-workdays?start=2026-09-30&days=3", adminToken)).path("data");
		assertThat(added.path("targetDate").asText()).isEqualTo("2026-10-10");

		// 月度日历：2026 年 10 月共 31 天
		JsonNode cal = readBody(get("/system/holiday/calendar?year=2026&month=10", adminToken)).path("data");
		assertThat(cal.size()).isEqualTo(31);
	}

	@Test
	@DisplayName("新增自定义节假日立即生效并失效缓存，重复日期被拒，删除后恢复工作日")
	void crudAndCacheInvalidation() {
		// 2029-05-18 是周五（普通工作日）
		String targetDate = "2029-05-18";
		assertThat(readBody(get("/system/holiday/check?date=" + targetDate, adminToken))
			.path("data").path("workday").asBoolean()).isTrue();

		long id = -1;
		try {
			Map<String, Object> body = new HashMap<>();
			body.put("holidayDate", targetDate);
			body.put("holidayName", "司庆放假日");
			body.put("dayType", "HOLIDAY");
			body.put("remark", "集成测试");
			JsonNode save = readBody(post("/system/holiday/submit", body, adminToken));
			assertThat(save.path("code").asInt()).as("保存：" + save).isEqualTo(200);

			// 重复日期拒绝
			JsonNode dup = readBody(post("/system/holiday/submit", body, adminToken));
			assertThat(dup.path("code").asInt()).isNotEqualTo(200);

			// 立即校验缓存失效：现在是非工作日
			JsonNode after = readBody(get("/system/holiday/check?date=" + targetDate, adminToken)).path("data");
			assertThat(after.path("workday").asBoolean()).isFalse();
			assertThat(after.path("dayType").asText()).isEqualTo("HOLIDAY");
			assertThat(after.path("holidayName").asText()).isEqualTo("司庆放假日");

			// 查 ID 并删除
			JsonNode page = readBody(get("/system/holiday/page?pageNum=1&pageSize=20&year=2029", adminToken));
			for (JsonNode row : page.path("data").path("records")) {
				if (targetDate.equals(row.path("holidayDate").asText())) {
					id = row.path("id").asLong();
					break;
				}
			}
			assertThat(id).isPositive();

			JsonNode removed = readBody(post("/system/holiday/remove", List.of(id), adminToken));
			assertThat(removed.path("code").asInt()).isEqualTo(200);
			id = -1;

			// 删除后缓存失效，恢复为工作日
			assertThat(readBody(get("/system/holiday/check?date=" + targetDate, adminToken))
				.path("data").path("workday").asBoolean()).isTrue();
		} finally {
			if (id > 0) {
				post("/system/holiday/remove", List.of(id), adminToken);
			}
		}

		// 按年导入 2025 成功；对已完整内置的 2026 执行导入幂等返回 inserted=0
		JsonNode init2025 = readBody(post("/system/holiday/init-year?year=2025", Map.of(), adminToken));
		assertThat(init2025.path("code").asInt()).isEqualTo(200);
		assertThat(init2025.path("data").path("inserted").asInt()).isPositive();
		JsonNode init2026 = readBody(post("/system/holiday/init-year?year=2026", Map.of(), adminToken));
		assertThat(init2026.path("code").asInt()).isEqualTo(200);
		assertThat(init2026.path("data").path("inserted").asInt()).isEqualTo(0);
	}
}
