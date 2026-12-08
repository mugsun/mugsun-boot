package com.mugsun.boot.app;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.app.dto.AppUserVO;
import com.mugsun.boot.system.spi.OrgDirectoryPort;
import com.mugsun.boot.system.spi.UserProfile;
import org.springframework.stereotype.Service;

/**
 * 手机端「我是谁」：当前登录用户的编号、账号和显示名（没填昵称的显示账号）。
 *
 * <p>登录那组接口（{@link AppAuthController} 的 {@code /app/auth/me}）和首页（{@link AppHomeService}）都要这三样。
 * 单独成一个类，经 {@link OrgDirectoryPort} 读取用户基础信息，不直连用户表。
 */
@Service
public class AppUserReader {

	private final OrgDirectoryPort orgDirectory;

	public AppUserReader(OrgDirectoryPort orgDirectory) {
		this.orgDirectory = orgDirectory;
	}

	public AppUserVO me() {
		UserProfile user = orgDirectory.findUserById(StpUtil.getLoginIdAsLong());
		return new AppUserVO(user.id(), user.username(), user.displayName());
	}
}
