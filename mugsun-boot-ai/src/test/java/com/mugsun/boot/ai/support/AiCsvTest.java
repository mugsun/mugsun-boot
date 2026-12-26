package com.mugsun.boot.ai.support;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AiCsvTest {

	@Test
	void writeEmitsRfc5987Utf8FilenameAndBomAndStripsCrlf() throws Exception {
		MockHttpServletResponse response = new MockHttpServletResponse();
		AiCsv.write(response, "对话记录\r\n2026.csv", "标题,内容", List.of(AiCsv.cell("=1+1") + "," + AiCsv.cell("正常")));

		String cd = response.getHeader("Content-Disposition");
		assertThat(cd)
			.contains("attachment;")
			.contains("filename*=UTF-8''")
			.doesNotContain("\r")
			.doesNotContain("\n");
		assertThat(cd).contains("%E5%AF%B9%E8%AF%9D%E8%AE%B0%E5%BD%95");

		byte[] bytes = response.getContentAsByteArray();
		assertThat(bytes[0]).isEqualTo((byte) 0xEF);
		assertThat(bytes[1]).isEqualTo((byte) 0xBB);
		assertThat(bytes[2]).isEqualTo((byte) 0xBF);
		String body = new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8);
		assertThat(body).contains("'=1+1,正常");
	}
}
