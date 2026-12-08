package com.mugsun.boot.mail.spi;

import java.util.Map;

/**
 * 模板邮件发送扩展点：单体版直连本地邮件服务，微服务版委托 system 服务发送。
 */
public interface MailSendPort {

	/** 邮件通道是否已配置可用 */
	boolean isConfigured();

	/** 按模板编码发送邮件，返回邮件主题或空串 */
	String sendByTemplate(String to, String code, Map<String, String> params);
}
