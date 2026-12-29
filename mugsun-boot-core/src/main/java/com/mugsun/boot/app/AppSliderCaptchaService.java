package com.mugsun.boot.app;

import com.mugsun.boot.app.dto.AppSliderCheckDTO;
import com.mugsun.boot.app.dto.AppSliderGenerateVO;
import com.mugsun.boot.app.dto.AppSliderTrackPoint;
import com.mugsun.boot.captcha.CaptchaCodes;
import com.mugsun.boot.captcha.CaptchaException;
import com.mugsun.boot.captcha.SliderCaptchaService;
import com.mugsun.core.tool.exception.ServiceException;
import com.mugsun.boot.captcha.dto.ChallengeVO;
import com.mugsun.boot.captcha.dto.TrackPoint;
import com.mugsun.boot.captcha.dto.VerifyRequest;
import com.mugsun.boot.common.constant.ClientConstants;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Set;

/**
 * App 拼图滑块（/app/captcha，接口形状保持兼容）：内部委托统一的 {@link SliderCaptchaService}。
 * moveX 视为底图原始像素；ticket 即一次性 captchaToken，按场景（{@code app-login} / {@code app-sms}）严格隔离防串用。
 */
@Service
public class AppSliderCaptchaService {

	public static final String SCENE_LOGIN = "app-login";
	public static final String SCENE_SMS = "app-sms";
	static final String SCENE = SCENE_LOGIN;
	private static final Set<String> ALLOWED_SCENES = Set.of(SCENE_LOGIN, SCENE_SMS);
	/** App 登录前不知道租户，ticket 绑定固定占位 */
	static final String ANY_TENANT = "-";

	private final SliderCaptchaService engine;

	public AppSliderCaptchaService(SliderCaptchaService engine) {
		this.engine = engine;
	}

	/** 规范化并校验 App 验证码场景（空/缺省回落 app-login，白名单之外拒绝） */
	public static String normalizeScene(String scene) {
		if (scene == null || scene.isBlank()) {
			return SCENE_LOGIN;
		}
		String trimmed = scene.trim();
		if (!ALLOWED_SCENES.contains(trimmed)) {
			throw new ServiceException("不支持的验证码场景");
		}
		return trimmed;
	}

	public AppSliderGenerateVO generate(String clientIp) {
		return generate(SCENE_LOGIN, clientIp);
	}

	public AppSliderGenerateVO generate(String scene, String clientIp) {
		String resolvedScene = normalizeScene(scene);
		ChallengeVO c = engine.challenge(resolvedScene, ClientConstants.APP_CLIENT_ID, ANY_TENANT,
			SliderCaptchaService.MODE_POINTER, clientIp);
		return new AppSliderGenerateVO(c.captchaId(), c.background(), c.piece(), c.bgWidth(), c.bgHeight(), c.pieceWidth());
	}

	public String check(AppSliderCheckDTO dto, String clientIp, String userAgent) {
		if (dto == null) {
			throw new ServiceException("请完成滑动验证");
		}
		List<TrackPoint> track = dto.tracks() == null ? null : dto.tracks().stream()
			.map(p -> p == null ? null : toPoint(p)).toList();
		VerifyRequest req = new VerifyRequest(dto.captchaId(), SliderCaptchaService.MODE_POINTER,
			engineWidth(), dto.startTime(), dto.endTime(), track, new VerifyRequest.Answer((double) dto.moveX()), null);
		try {
			// 绑定 IP + UA（与管理端同口径），防止开启 bind-ua 时不同设备复用同一验证票据
			return engine.verify(req, clientIp, userAgent).captchaToken();
		} catch (CaptchaException e) {
			throw legacy(e, "请将滑块对齐缺口");
		}
	}

	/** 登录核销（默认 app-login 场景，保持向后兼容）：一次性、原子删除；IP + UA 必须与签发 ticket 时一致 */
	public void consumeTicket(String ticket, String clientIp, String userAgent) {
		consumeTicket(ticket, SCENE_LOGIN, clientIp, userAgent);
	}

	/** 按指定场景核销 ticket（严格隔离 app-login 与 app-sms，防跨场景串用） */
	public void consumeTicket(String ticket, String expectedScene, String clientIp, String userAgent) {
		String resolvedScene = normalizeScene(expectedScene);
		try {
			engine.consume(ticket, resolvedScene, ClientConstants.APP_CLIENT_ID, ANY_TENANT, clientIp, userAgent);
		} catch (CaptchaException e) {
			throw new ServiceException("请完成滑动验证");
		}
	}

	/** 集成测试读取缺口横坐标；未挂 HTTP。 */
	public int peekExpectedX(String captchaId) {
		return engine.peekAnswerX(captchaId);
	}

	/** App 端沿用旧约定（R.code=400 + 中文提示）；限流仍返回 40012 + retryAfter */
	private static ServiceException legacy(CaptchaException e, String failMsg) {
		if (e.getCode() == CaptchaCodes.RATE_LIMITED) {
			return e;
		}
		return new ServiceException(e.getCode() == CaptchaCodes.EXPIRED ? "验证已过期，请重试" : failMsg);
	}

	private static TrackPoint toPoint(AppSliderTrackPoint p) {
		return new TrackPoint((double) p.x(), (double) p.y(), p.t());
	}

	private int engineWidth() {
		return engine.bgWidth();
	}
}
