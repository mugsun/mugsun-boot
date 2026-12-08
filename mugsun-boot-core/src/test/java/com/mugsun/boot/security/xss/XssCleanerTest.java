package com.mugsun.boot.security.xss;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class XssCleanerTest {

	@Test
	@DisplayName("普通文本含比较符、引号和常见英文词不误伤")
	void safePlainTextPassesThrough() {
		String math = "库存 < 10 且销量 > 5, A&B \"quoted\", online = true";
		assertThat(XssCleaner.containsDangerousXss(math)).isFalse();
		assertThat(XssCleaner.process("q", math, XssMode.CLEAN)).isEqualTo(math);
		assertThat(XssCleaner.process("q", math, XssMode.REJECT)).isEqualTo(math);
		assertThat(XssCleaner.process("q", math, XssMode.ESCAPE)).contains("&lt;", "&gt;", "&amp;");
	}

	@Test
	@DisplayName("REJECT 模式拦截脚本标签、事件属性、危险协议与实体编码绕过")
	void rejectModeBlocksMaliciousPayloads() {
		String[] payloads = {
			"<script>alert(1)</script>",
			"<img src=x onerror=alert(1)>",
			"<svg/onload=alert(1)>",
			"<iframe src=\"https://evil.example\"></iframe>",
			"javascript:alert(1)",
			"&#x6A;avascript:alert(1)",
			"<a href=\"JaVaScRiPt:alert(1)\">click</a>",
			"<div style=\"width: expression(alert(1))\">x</div>"
		};
		for (String payload : payloads) {
			assertThat(XssCleaner.containsDangerousXss(payload)).as(payload).isTrue();
			assertThatThrownBy(() -> XssCleaner.process("field", payload, XssMode.REJECT))
				.as(payload)
				.isInstanceOf(XssViolationException.class);
		}
	}

	@Test
	@DisplayName("CLEAN 模式剥离脚本标签和事件属性并保留安全正文")
	void cleanModeStripsScriptsAndKeepsSafeText() {
		assertThat(XssCleaner.clean("你好<script>alert(1)</script>世界")).isEqualTo("你好世界");
		assertThat(XssCleaner.clean("<img src=x onerror=alert(1)>标题")).isEqualTo("标题");
		assertThat(XssCleaner.clean("prefix <scr<script>ipt>alert(1)</script> suffix"))
			.doesNotContain("script")
			.doesNotContain("alert(");
		assertThat(XssCleaner.clean("javascript:alert(1)")).doesNotContainIgnoringCase("javascript:");
	}
}
