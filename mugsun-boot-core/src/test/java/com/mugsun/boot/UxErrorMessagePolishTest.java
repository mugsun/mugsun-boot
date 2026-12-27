package com.mugsun.boot;

import com.mugsun.boot.auth.AuthController;
import com.mugsun.boot.auth.OnlineController;
import com.mugsun.boot.notify.api.NotifyReceiver;
import com.mugsun.boot.notify.channel.MailNotifyChannel;
import com.mugsun.boot.notify.channel.NotifyMessage;
import com.mugsun.boot.notify.entity.SysNotifyChannel;
import com.mugsun.boot.notify.mapper.SysNotifyChannelMapper;
import com.mugsun.boot.rule.RuleContext;
import com.mugsun.boot.rule.RuleController;
import com.mugsun.boot.security.SecurityPolicyService;
import com.mugsun.boot.security.spi.PasswordPolicyPort;
import com.mugsun.boot.social.SocialProperties;
import com.mugsun.boot.system.controller.SysRegionController;
import com.mugsun.boot.system.mapper.SysRegionMapper;
import com.mugsun.boot.system.service.ParamService;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.tool.exception.ServiceException;
import com.yomahub.liteflow.core.FlowExecutor;
import com.yomahub.liteflow.flow.LiteflowResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.io.IOException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * 后端用户可见错误文案与异常脱敏守卫：
 * <ul>
 *   <li>不向终端用户透传 Jackson / LiteFlow / IOException 等内部技术异常明细；</li>
 *   <li>不暴露原始英文字段名（redirect_uri、loginId）；</li>
 *   <li>短信发码提示语与场景一致，密码复杂度提示明确指出缺少的字符类别。</li>
 * </ul>
 */
class UxErrorMessagePolishTest {

	@Test
	@DisplayName("MailNotifyChannel 配置 JSON 非法时不透传 Jackson 解析细节")
	void mailNotifyChannelHidesRawJsonException() {
		SysNotifyChannelMapper mapper = mock(SysNotifyChannelMapper.class);
		SysNotifyChannel cfg = new SysNotifyChannel();
		cfg.setId(7L);
		cfg.setStatus(1);
		cfg.setConfig("{broken-json");
		when(mapper.selectOneByQuery(any())).thenReturn(cfg);

		MailNotifyChannel channel = new MailNotifyChannel(mapper);
		NotifyMessage message = new NotifyMessage(
			NotifyReceiver.of(1L, "测试", "a@example.com", null), "测试", "内容");

		assertThatThrownBy(() -> channel.send(message))
			.isInstanceOf(ServiceException.class)
			.hasMessage("邮件渠道配置 JSON 格式不正确，请检查配置后重试");
	}

	@Test
	@DisplayName("RuleController 规则链失败时不透传 LiteFlow 内部报错")
	void ruleControllerHidesRawLiteFlowMessage() {
		FlowExecutor executor = mock(FlowExecutor.class);
		LiteflowResponse response = mock(LiteflowResponse.class);
		when(response.isSuccess()).thenReturn(false);
		when(response.getMessage()).thenReturn("java.lang.NullPointerException: nodeX boom");
		when(executor.execute2Resp("tenantInitChain", null, RuleContext.class)).thenReturn(response);

		RuleController controller = new RuleController(executor);
		try (MockedStatic<TenantContext> tc = mockStatic(TenantContext.class)) {
			tc.when(TenantContext::requirePlatformSuperAdmin).thenAnswer(inv -> null);
			assertThatThrownBy(controller::tenantInit)
				.isInstanceOf(ServiceException.class)
				.hasMessage("规则链执行失败，请稍后重试或联系管理员查看日志");
		}
	}

	@Test
	@DisplayName("SysRegionController 导出 IO 异常时不透传底层 IOException 明细")
	void regionExportHidesRawIoException() throws Exception {
		SysRegionMapper mapper = mock(SysRegionMapper.class);
		when(mapper.selectCountByQuery(any())).thenReturn(0L);
		HttpServletResponse response = mock(HttpServletResponse.class);
		when(response.getOutputStream()).thenThrow(new IOException("Broken pipe /internal/path"));

		SysRegionController controller = new SysRegionController(mapper);
		assertThatThrownBy(() -> controller.export(response))
			.isInstanceOf(ServiceException.class)
			.hasMessage("Excel 导出失败，请稍后重试");
	}

	@Test
	@DisplayName("AuthController.smsCode 缺手机号时不再冗余提示“或登录”")
	void smsCodeBlankPhoneCopyIsFocused() {
		AuthController controller = new AuthController(
			null, null, null, null, null, null, null, null, null, null,
			null, new SocialProperties(), null, null, null, null, null, null, null, null);
		HttpServletRequest request = mock(HttpServletRequest.class);

		assertThatThrownBy(() -> controller.smsCode(Map.of(), request))
			.isInstanceOf(ServiceException.class)
			.hasMessage("手机号不能为空。请填上手机号后再获取验证码");
	}

	@Test
	@DisplayName("AuthController.socialMockAuthorize 回调地址不匹配时使用中文提示")
	void socialMockAuthorizeUsesChineseCallbackMessage() {
		SocialProperties props = new SocialProperties();
		props.setEnabled(true);
		props.setMockEnabled(true);
		SocialProperties.ClientConfig cfg = new SocialProperties.ClientConfig();
		cfg.setRedirectUri("https://example.com/callback");
		props.getType().put("mock", cfg);

		AuthController controller = new AuthController(
			null, null, null, null, null, null, null, null, null, null,
			null, props, null, null, null, null, null, null, null, null);
		HttpServletResponse response = mock(HttpServletResponse.class);

		assertThatThrownBy(() -> controller.socialMockAuthorize("https://evil.example/cb", "s1", response))
			.isInstanceOf(ServiceException.class)
			.hasMessage("回调地址不合法");
	}

	@Test
	@DisplayName("OnlineController.kickout 缺会话标识时使用中文提示")
	void onlineKickoutUsesChineseSessionLabel() {
		OnlineController controller = new OnlineController(null, null, null);
		try (MockedStatic<TenantContext> tc = mockStatic(TenantContext.class)) {
			tc.when(TenantContext::requirePlatformSuperAdmin).thenAnswer(inv -> null);
			assertThatThrownBy(() -> controller.kickout(Map.of()))
				.isInstanceOf(ServiceException.class)
				.hasMessage("缺少会话标识");
		}
	}

	@Test
	@DisplayName("SecurityPolicyService 密码复杂度校验明确指出缺少的字符类别")
	void passwordComplexityListsMissingCategories() {
		ParamService paramService = mock(ParamService.class);
		when(paramService.getValue("security.password.min-length")).thenReturn("8");
		when(paramService.getValue("security.password.complexity")).thenReturn("true");

		SecurityPolicyService service = new SecurityPolicyService(
			paramService, mock(PasswordEncoder.class), mock(PasswordPolicyPort.class));

		assertThatThrownBy(() -> service.validateComplexity("abcdef12"))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("大写字母")
			.hasMessageContaining("特殊字符");
	}
}
