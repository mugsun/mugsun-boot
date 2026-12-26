package com.mugsun.boot.mail;

import com.mugsun.boot.common.resilience.ExternalCallResilience;
import com.mugsun.boot.mail.entity.SysMailTemplate;
import com.mugsun.boot.mail.mapper.SysMailTemplateMapper;
import com.mugsun.boot.notify.NotifyTemplateRenderer;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.query.QueryWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;

import java.util.Map;

/**
 * 邮件发送：按模板 ${key} 占位渲染后发送；通道未配置/下发异常即抛错（显式降级，同短信 sendText 语义）。
 * <p>渲染收编统一渲染器 {@link NotifyTemplateRenderer}（缺参 fail-fast，取代原"未提供占位原样保留"）。
 */
@Service
public class MailService implements com.mugsun.boot.mail.spi.MailSendPort {

	private static final org.slf4j.Logger DEMO_LOG = org.slf4j.LoggerFactory.getLogger(MailService.class);

	@org.springframework.beans.factory.annotation.Value("${mugsun.demo.enabled:false}")
	private boolean demoMode;

	private static final Logger log = LoggerFactory.getLogger(MailService.class);

	private final JavaMailSender mailSender;
	private final SysMailTemplateMapper templateMapper;
	private final NotifyTemplateRenderer renderer;
	private final ExternalCallResilience resilience;

	@Value("${spring.mail.username:noreply@mugsun.com}")
	private String from;
	@Value("${spring.mail.host:}")
	private String host;
	@Value("${spring.mail.password:}")
	private String password;

	public MailService(JavaMailSender mailSender, SysMailTemplateMapper templateMapper,
					   NotifyTemplateRenderer renderer) {
		this(mailSender, templateMapper, renderer, (ExternalCallResilience) null);
	}

	@org.springframework.beans.factory.annotation.Autowired
	public MailService(JavaMailSender mailSender, SysMailTemplateMapper templateMapper,
					   NotifyTemplateRenderer renderer,
					   org.springframework.beans.factory.ObjectProvider<ExternalCallResilience> resilienceProvider) {
		this(mailSender, templateMapper, renderer, resilienceProvider == null ? null : resilienceProvider.getIfAvailable());
	}

	MailService(JavaMailSender mailSender, SysMailTemplateMapper templateMapper,
				NotifyTemplateRenderer renderer, ExternalCallResilience resilience) {
		this.mailSender = mailSender;
		this.templateMapper = templateMapper;
		this.renderer = renderer;
		this.resilience = resilience;
	}

	/**
	 * 通道健康检查：host/password 已填且非 application.yml 占位符才算已配置
	 * （占位 smtp.example.com/placeholder 仅供本地起服，不构成可用通道）。
	 */
	public boolean isConfigured() {
		return host != null && !host.isBlank() && !"smtp.example.com".equals(host)
			&& password != null && !password.isBlank() && !"placeholder".equals(password);
	}

	/** 按模板发送，返回渲染后内容（便于调试回显） */
	public String sendByTemplate(String to, String code, Map<String, String> params) {
		if (demoMode) {
			// 只读演示模式：不发任何短信/邮件/通知
			DEMO_LOG.info("[demo] 跳过对外发送：MailService");
			return "演示环境不发送邮件";
		}
		SysMailTemplate tpl = templateMapper.selectOneByQuery(QueryWrapper.create().eq("code", code));
		if (tpl == null) {
			throw new ServiceException("邮件模板不存在，请刷新列表核对编码后重试");
		}
		if (tpl.getStatus() != null && tpl.getStatus() == 0) {
			throw new ServiceException("这个模板已停用。请先启用，再发送测试或正式邮件");
		}
		String content;
		try {
			content = renderer.render(tpl.getContent(), params);
		} catch (ServiceException ex) {
			throw new ServiceException("邮件主题或正文包含未支持的占位符，当前仅支持 ${code}，请修正后重试");
		}
		String subject;
		try {
			subject = renderer.render(tpl.getSubject(), params);
		} catch (ServiceException ex) {
			throw new ServiceException("邮件主题或正文包含未支持的占位符，当前仅支持 ${code}，请修正后重试");
		}
		send(to, subject, content);
		return content;
	}

	/** 发送纯文本邮件；通道未配置/下发异常即明确报错（显式降级，不再静默吞错假成功） */
	public void send(String to, String subject, String content) {
		if (demoMode) {
			// 只读演示模式：不发任何短信/邮件/通知
			DEMO_LOG.info("[demo] 跳过对外发送：MailService");
			return;
		}
		if (!isConfigured()) {
			throw new ServiceException("邮件通道尚未完成配置，请先填写 SMTP 服务器、账号与密码后再发送");
		}
		try {
			SimpleMailMessage msg = new SimpleMailMessage();
			msg.setFrom(from);
			msg.setTo(to);
			msg.setSubject(subject);
			msg.setText(content);
			if (resilience == null) {
				mailSender.send(msg);
			} else {
				resilience.executeVoid(ExternalCallResilience.MAIL, () -> mailSender.send(msg));
			}
			log.info("邮件已发送 to={} subject={}", to, subject);
		} catch (ServiceException e) {
			throw e;
		} catch (Exception e) {
			log.warn("邮件发送失败 to={} {}", to, e.toString());
			throw new ServiceException("邮件发送失败，请核对 SMTP 服务器、账号与密码后重试");
		}
	}
}
