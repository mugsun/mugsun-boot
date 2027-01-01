package com.mugsun.boot.app;

import com.mugsun.boot.app.dto.AppUserVO;
import com.mugsun.boot.auth.CurrentUserProfile;
import com.mugsun.boot.auth.spi.AuthAccountPort;
import org.springframework.stereotype.Service;

/** App 个人资料与首页共用，角色、权限与字段脱敏和 Web 端保持一致。 */
@Service
public class AppUserReader {

	private final AuthAccountPort accounts;

	public AppUserReader(AuthAccountPort accounts) {
		this.accounts = accounts;
	}

	public AppUserVO me() {
		CurrentUserProfile user = CurrentUserProfile.load(accounts);
		String name = user.nickname() == null || user.nickname().isBlank() ? user.username() : user.nickname();
		return new AppUserVO(user.id(), user.username(), name, user.roles(), user.permissions(),
			user.avatar(), user.phone(), user.tenantId());
	}
}
