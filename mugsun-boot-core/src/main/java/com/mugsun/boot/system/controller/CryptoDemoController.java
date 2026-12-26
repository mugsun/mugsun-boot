package com.mugsun.boot.system.controller;

import cn.dev33.satoken.annotation.SaCheckLogin;
import com.mugsun.boot.demo.DemoConstants;
import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.web.crypto.ApiDecrypt;
import com.mugsun.core.web.crypto.ApiEncrypt;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

/**
 * 接口国密加解密演示：请求体 SM4 解密（@ApiDecrypt）、响应 data SM4 加密（@ApiEncrypt）。
 * <p>只读演示模式（mugsun.demo.enabled=true）下不装配。
 */
@RestController
@ConditionalOnProperty(name = DemoConstants.ENABLED_PROPERTY, havingValue = "false", matchIfMissing = true)
@RequestMapping("/system/crypto")
@SaCheckLogin
public class CryptoDemoController {

	/** 回声：入参已由 @ApiDecrypt 解密为明文，返回值将由 @ApiEncrypt 加密为密文；附国密摘要（SM3/SHA-256 随开关） */
	@ApiDecrypt
	@ApiEncrypt
	@PostMapping("/echo")
	public R<Map<String, Object>> echo(@RequestBody(required = false) Map<String, Object> body) {
		Map<String, Object> result = new HashMap<>();
		Object raw = body == null ? null : body.get("text");
		String text = raw == null ? "" : String.valueOf(raw);
		result.put("received", raw);
		result.put("echo", I18n.get("服务端已解密收到并将加密返回：{0}", text));
		result.put("digest", com.mugsun.boot.common.crypto.GmDigestUtil.digest(text));
		result.put("digestAlgo", com.mugsun.boot.common.crypto.GmDigestUtil.algorithm());
		result.put("time", LocalDateTime.now().toString());
		return R.data(result);
	}
}
