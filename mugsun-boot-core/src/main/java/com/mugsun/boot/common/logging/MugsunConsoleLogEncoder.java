package com.mugsun.boot.common.logging;

import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.encoder.Encoder;
import ch.qos.logback.core.encoder.EncoderBase;
import com.mugsun.core.observability.logging.LogSecrets;
import org.springframework.boot.logging.logback.StructuredLogEncoder;
import org.springframework.core.env.Environment;
import org.springframework.core.env.StandardEnvironment;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 控制台日志格式切换编码器（零 Janino、零 Jackson 2 依赖）：
 * 通过 {@code MUGSUN_LOG_FORMAT=json|plain}（对应 {@code mugsun.log.format}）在开发可读文本与
 * Spring Boot 4 原生 ECS JSON 结构化日志（{@link StructuredLogEncoder} / {@code JsonWriterStructuredLogFormatter}）
 * 之间一键切换，满足 Loki/ELK/云原生 stdout 采集需求。
 */
public class MugsunConsoleLogEncoder extends EncoderBase<ILoggingEvent> {

	private String format = "plain";
	private String pattern = "%d{yyyy-MM-dd HH:mm:ss.SSS} %5p [%X{traceId}] %logger{36} : %m%n";
	private Charset charset = StandardCharsets.UTF_8;
	private Encoder<ILoggingEvent> delegate;

	public void setFormat(String format) {
		this.format = format == null ? "plain" : format.trim();
	}

	public String getFormat() {
		return format;
	}

	public void setPattern(String pattern) {
		if (pattern != null && !pattern.isBlank()) {
			this.pattern = pattern;
		}
	}

	public void setCharset(Charset charset) {
		if (charset != null) {
			this.charset = charset;
		}
	}

	public boolean isJsonMode() {
		String normalized = format == null ? "plain" : format.trim().toLowerCase(Locale.ROOT);
		return "json".equals(normalized) || "ecs".equals(normalized) || "logstash".equals(normalized);
	}

	@Override
	public void start() {
		if (isJsonMode()) {
			// 早期 Logback 初始化或纯单测上下文尚未绑定 Spring Environment 时补默认 StandardEnvironment
			if (getContext() != null && getContext().getObject(Environment.class.getName()) == null) {
				getContext().putObject(Environment.class.getName(), new StandardEnvironment());
			}
			StructuredLogEncoder structured = new StructuredLogEncoder();
			structured.setContext(getContext());
			structured.setCharset(charset);
			String normalized = format.trim().toLowerCase(Locale.ROOT);
			structured.setFormat("logstash".equals(normalized) ? "logstash" : "ecs");
			structured.start();
			this.delegate = structured;
		} else {
			PatternLayoutEncoder plain = new PatternLayoutEncoder();
			plain.setContext(getContext());
			plain.setCharset(charset);
			plain.setPattern(pattern);
			plain.start();
			this.delegate = plain;
		}
		super.start();
	}

	@Override
	public void stop() {
		if (delegate != null) {
			delegate.stop();
		}
		super.stop();
	}

	@Override
	public byte[] headerBytes() {
		return delegate == null ? null : delegate.headerBytes();
	}

	@Override
	public byte[] encode(ILoggingEvent event) {
		byte[] raw = delegate.encode(event);
		if (raw == null || raw.length == 0) {
			return raw;
		}
		// 与 mugsun-starter-observability LogSecretsMasking 对齐：无论 plain 还是 ECS JSON 模式，兜底打码凭证
		String text = new String(raw, charset);
		String masked = LogSecrets.mask(text);
		return masked.equals(text) ? raw : masked.getBytes(charset);
	}

	@Override
	public byte[] footerBytes() {
		return delegate == null ? null : delegate.footerBytes();
	}
}
