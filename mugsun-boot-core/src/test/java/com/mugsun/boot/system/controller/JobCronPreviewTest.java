package com.mugsun.boot.system.controller;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.mugsun.boot.support.TestJson;
import com.mugsun.boot.system.service.JobServerRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.context.ApplicationContext;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class JobCronPreviewTest {

	private final JobServerRegistry registry = mock(JobServerRegistry.class);
	private final JobController controller = new JobController(mock(ApplicationContext.class), registry);

	@Test
	void defaultPreviewIsLocalAndChronological() throws Exception {
		assertThat(JobController.class.getMethod("cronPreview", String.class, int.class)
			.getAnnotation(SaCheckPermission.class).value()).containsExactly("sys:job:list");
		var mvc = MockMvcBuilders.standaloneSetup(controller).build();
		LocalDateTime before = LocalDateTime.now();
		var response = mvc.perform(get("/system/job/cron-preview").param("expression", "  0 */5 * * * ?  "))
			.andExpect(status().isOk()).andReturn().getResponse();
		var body = TestJson.prodJsonMapper().readTree(response.getContentAsByteArray());
		assertThat(body.path("code").asInt()).isEqualTo(200);
		var data = body.path("data");
		assertThat(data.path("valid").asBoolean()).isTrue();
		assertThat(data.path("expression").asText()).isEqualTo("0 */5 * * * ?");
		assertThat(data.path("error").asText()).isEmpty();
		assertThat(data.path("nextFireTimes")).hasSize(5);
		LocalDateTime previous = null;
		for (var value : data.path("nextFireTimes")) {
			var time = LocalDateTime.parse(value.asText(), DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
			assertThat(time).isAfter(before);
			if (previous != null) {
				assertThat(time).isEqualTo(previous.plusMinutes(5));
			}
			previous = time;
		}
		verifyNoInteractions(registry);
	}

	@Test
	void missingExpressionReturnsStructuredValidationError() throws Exception {
		var response = MockMvcBuilders.standaloneSetup(controller).build()
			.perform(get("/system/job/cron-preview")).andExpect(status().isOk()).andReturn().getResponse();
		var body = TestJson.prodJsonMapper().readTree(response.getContentAsByteArray());
		assertThat(body.path("code").asInt()).isEqualTo(200);
		var data = body.path("data");
		assertThat(data.path("valid").asBoolean(true)).isFalse();
		assertThat(data.path("error").asText()).isNotBlank();
		assertThat(data.path("nextFireTimes")).isEmpty();
		verifyNoInteractions(registry);
	}

	@Test
	void clampsBothBounds() {
		assertThat(controller.cronPreview("0 0 2 * * ?", Integer.MIN_VALUE).getData().nextFireTimes()).hasSize(1);
		assertThat(controller.cronPreview("0 0 2 * * ?", Integer.MAX_VALUE).getData().nextFireTimes()).hasSize(10);
	}

	@Test
	@Timeout(5)
	void rejectsInvalidYearImpossibleDateAndOversizeExpressionsAsFormErrors() {
		for (String expression : List.of(" ", "bad", "0 0 2 * * ? 2030", "0 0 0 31 2 ?", "0 0 25 * * ?",
				"*/2147483647 * * * * *", "*".repeat(257))) {
			var response = controller.cronPreview(expression, 1);
			assertThat(response.isSuccess()).isTrue();
			assertThat(response.getData().valid()).as(expression).isFalse();
			assertThat(response.getData().nextFireTimes()).isEmpty();
			assertThat(response.getData().error()).isNotBlank();
		}
		verifyNoInteractions(registry);
	}
}
