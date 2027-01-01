package com.mugsun.boot.common.mask;

import com.mugsun.boot.common.constant.FieldMaskConstants;
import com.mybatisflex.core.mask.MaskManager;
import com.mybatisflex.core.mask.MaskProcessor;
import com.mybatisflex.core.mask.Masks;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** 仅在输出边界解析字段权限。复用 Flex 内置算法，绝不向 ORM 注册业务处理器。 */
@Configuration
public class FieldMaskConfig implements WebMvcConfigurer {

	public static final RoleAwareMaskProcessor USER_EMAIL = new RoleAwareMaskProcessor(
		FieldMaskConstants.PERM_USER_EMAIL, FieldMaskConstants.PERM_USER_EMAIL_PLAIN,
		value -> ContactMask.email((String) value));

	public static final RoleAwareMaskProcessor USER_PHONE = new RoleAwareMaskProcessor(
		FieldMaskConstants.PERM_USER_PHONE, FieldMaskConstants.PERM_USER_PHONE_PLAIN, builtin(Masks.MOBILE));

	private static final RoleAwareMaskProcessor USER_ID_CARD = new RoleAwareMaskProcessor(
		FieldMaskConstants.PERM_USER_ID_CARD, FieldMaskConstants.PERM_USER_ID_CARD_PLAIN, builtin(Masks.ID_CARD_NUMBER));

	public static RoleAwareMaskProcessor processor(String type) {
		return switch (type) {
			case FieldMaskConstants.TYPE_USER_EMAIL -> USER_EMAIL;
			case FieldMaskConstants.TYPE_USER_PHONE -> USER_PHONE;
			case FieldMaskConstants.TYPE_USER_ID_CARD -> USER_ID_CARD;
			default -> throw new IllegalArgumentException("未知脱敏类型：" + type);
		};
	}

	/** 取 Flex 内置脱敏算法作展示层委托，缺失即配置错误，启动即暴露 */
	private static MaskProcessor builtin(String type) {
		MaskProcessor processor = MaskManager.getProcessorMap().get(type);
		if (processor == null) {
			throw new IllegalStateException("缺少内置脱敏处理器：" + type);
		}
		return processor;
	}

	@Override
	public void addInterceptors(InterceptorRegistry registry) {
		registry.addInterceptor(new FieldMaskInterceptor())
			.addPathPatterns("/system/**", "/app/auth/me", "/app/home", "/auth/info")
			.order(Ordered.HIGHEST_PRECEDENCE + 30);
	}
}
