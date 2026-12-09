package com.mugsun.boot.system.service;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.security.spi.PermissionLookupPort;
import org.dromara.warm.flow.core.handler.PermissionHandler;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * warm-flow 办理人权限处理器（单例 @Component，引擎自动装配）：
 * <ul><li>{@link #getHandler()}：当前操作人唯一标识（用户 id）</li>
 * <li>{@link #permissions()}：当前用户可匹配的办理标识集（用户 id + 角色码，经 {@link PermissionLookupPort} 获取，零跨库 SQL）</li>
 * <li>{@link #convertPermissions}：落 flow_user 前把 role:/dept:/post:/user: 前缀解析成用户 id（上下文无关部分）；
 * 发起人/部门负责人占位交 assignment 监听器解析</li></ul>
 */
@Component
public class MugsunPermissionHandler implements PermissionHandler {

	private final HandlerSelectService selectService;
	private final PermissionLookupPort permissionLookup;

	public MugsunPermissionHandler(HandlerSelectService selectService, PermissionLookupPort permissionLookup) {
		this.selectService = selectService;
		this.permissionLookup = permissionLookup;
	}

	@Override
	public String getHandler() {
		return StpUtil.isLogin() ? StpUtil.getLoginIdAsString() : null;
	}

	@Override
	public List<String> permissions() {
		if (!StpUtil.isLogin()) {
			return Collections.emptyList();
		}
		List<String> flags = new ArrayList<>();
		flags.add(StpUtil.getLoginIdAsString());
		flags.addAll(permissionLookup.findRoles(StpUtil.getLoginIdAsLong()));
		return flags;
	}

	@Override
	public List<String> convertPermissions(List<String> flags) {
		// 空输入（如无办理人的开始/结束节点）不加兜底，避免给非任务节点塞人
		if (flags == null || flags.isEmpty()) {
			return flags;
		}
		// 静态前缀→用户 id；发起人/部门负责人占位透传，最终空/==发起人兜底在 assignment 监听器统一处理
		return selectService.resolveStatic(flags);
	}
}
