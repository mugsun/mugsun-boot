package com.mugsun.boot.common.mask;

import cn.dev33.satoken.stp.StpUtil;
import com.mybatisflex.core.mask.MaskProcessor;

import java.util.List;
import java.util.function.UnaryOperator;

/**
 * 按角色决策的脱敏处理器：输出字段时按当前用户权限三级放行。
 * <ul>
 *   <li>无查看权 → 返回 null（该列对该角色不可见）</li>
 *   <li>有查看权、无明文权 → 委托内置脱敏算法（复用 Flex mobile/id_card_number 等，不重复造轮子）</li>
 *   <li>有明文权 → 返回原文</li>
 * </ul>
 * 决策绑权限码而非绑端点：同一字段在任意查询路径（列表/详情）表现一致。
 * 权限匹配复用 Sa-Token 官方通配语义（{@code StpLogic.hasElement}），基于请求维度快照，零嵌套查询。
 */
public final class RoleAwareMaskProcessor {

	private final String viewPermission;
	private final String plainPermission;
	private final MaskProcessor delegate;

	public RoleAwareMaskProcessor(String viewPermission, String plainPermission, MaskProcessor delegate) {
		this.viewPermission = viewPermission;
		this.plainPermission = plainPermission;
		this.delegate = delegate;
	}

	public String mask(String value) {
		return mask(value, FieldMaskContext.current());
	}

	/** 已读取权限快照的展示接口可直接传入快照，无需修改线程上下文。 */
	public String mask(String value, List<String> permissions) {
		return value == null ? null : resolve(permissions).apply(value);
	}

	/** 在请求线程一次性确定输出规则，延迟写出时不再访问权限列表或审计上下文。 */
	public UnaryOperator<String> snapshot() {
		return resolve(FieldMaskContext.current());
	}

	private UnaryOperator<String> resolve(List<String> permissions) {
		// 恒脱敏读（审计快照等内部读）：与角色无关地取脱敏值，不落明文、不置空
		if (FieldMaskContext.isMaskOnly()) {
			return this::masked;
		}
		// fail-closed：无上下文（未登录 / 非受控路径 / 异步内部读）一律不可见，杜绝明文外泄
		if (permissions == null || !StpUtil.getStpLogic().hasElement(permissions, viewPermission)) {
			return value -> null;
		}
		return StpUtil.getStpLogic().hasElement(permissions, plainPermission)
			? UnaryOperator.identity() : this::masked;
	}

	private String masked(String value) {
		if (value == null) {
			return null;
		}
		// Flex 对部分非标准号码会直接返回输入。历史数据、导入值及重复序列化也必须安全。
		if (value.length() < 8) {
			return "***";
		}
		String masked = (String) delegate.mask(value);
		if (masked != null && !masked.equals(value)) {
			return masked;
		}
		return switch (value.length()) {
			case 11, 15, 18 -> value.substring(0, 3) + "*".repeat(value.length() - 7)
				+ value.substring(value.length() - 4);
			default -> "***";
		};
	}
}
