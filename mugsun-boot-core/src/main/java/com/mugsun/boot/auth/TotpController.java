package com.mugsun.boot.auth;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.auth.spi.AuthAccount;
import com.mugsun.boot.auth.spi.AuthAccountPort;
import com.mugsun.boot.common.repeat.RepeatSubmit;
import com.mugsun.boot.log.OperationLog;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.tool.api.R;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 个人 RFC 6238 TOTP 双因子认证管理入口：发起绑定、确认启用（签发一次性恢复码）与停用。
 */
@RestController
@RequestMapping("/auth/2fa/totp")
@SaCheckLogin
public class TotpController {

	private final TotpService totpService;
	private final AuthAccountPort authAccountPort;

	public TotpController(TotpService totpService, AuthAccountPort authAccountPort) {
		this.totpService = totpService;
		this.authAccountPort = authAccountPort;
	}

	@GetMapping("/status")
	public R<Map<String, Object>> status() {
		return R.data(totpService.status(StpUtil.getLoginIdAsLong()));
	}

	@PostMapping("/setup")
	@RepeatSubmit
	@OperationLog("初始化 TOTP 双因子认证")
	public R<Map<String, Object>> setup() {
		long userId = StpUtil.getLoginIdAsLong();
		AuthAccount account = authAccountPort.findById(userId);
		String username = account != null && account.username() != null ? account.username() : String.valueOf(userId);
		String tenantId = account != null && account.tenantId() != null ? account.tenantId() : TenantContext.current();
		return R.data(totpService.setup(userId, tenantId, username));
	}

	@PostMapping("/confirm")
	@RepeatSubmit
	@OperationLog("确认启用 TOTP 双因子认证")
	public R<Map<String, Object>> confirm(@RequestBody Map<String, String> body) {
		String code = body == null ? null : body.get("code");
		return R.data(totpService.confirm(StpUtil.getLoginIdAsLong(), code));
	}

	@PostMapping("/disable")
	@RepeatSubmit
	@OperationLog("停用 TOTP 双因子认证")
	public R<Void> disable(@RequestBody Map<String, String> body) {
		String code = body == null ? null : body.get("code");
		totpService.disable(StpUtil.getLoginIdAsLong(), code);
		return R.success("已停用 TOTP 双因子认证");
	}
}
