package com.mugsun.boot.auth;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.session.SaSession;
import com.mugsun.boot.common.tx.AfterCommit;
import cn.dev33.satoken.session.SaTerminalInfo;
import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.auth.spi.AuthAccount;
import com.mugsun.boot.auth.spi.AuthAccountPort;
import com.mugsun.boot.common.repeat.RepeatSubmit;
import com.mugsun.boot.log.OperationLog;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.cache.RedisScanSupport;
import com.mugsun.boot.common.constant.MonitorConstants;
import com.mugsun.boot.websocket.WsMessageSender;
import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.exception.ServiceException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 在线会话管理：枚举当前所有在线终端（多端登录各占一行），支持强制下线
 * （按 token 踢单端 / 按账号踢全部端）。会话落 Redis 后重启不失效，列表在重启后仍反映真实在线状态。
 */
@RestController
@RequestMapping("/system/online")
@SaCheckLogin
public class OnlineController {

	private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

	private static final Logger log = LoggerFactory.getLogger(OnlineController.class);

	/** 强制下线帧携带的提示语 */
	private static final String FORCE_OFFLINE_REASON = "您的账号已被管理员强制下线";

	/** 在线会话查询权限码：列表按终端展开（仅 tokenMask 展示，明文令牌永不下发），持码管理员可见，独立于在线表单域前缀 */
	private static final String PERM_LIST = "sys:session:list";

	private static final int MAX_SESSIONS = 2_000;

	/** 强制下线权限码：显式声明替代兜底派生码，与查询同域管理 */
	private static final String PERM_KICKOUT = "sys:session:kickout";

	private final AuthAccountPort authAccountPort;
	private final WsMessageSender wsMessageSender;
	private final StringRedisTemplate redisTemplate;

	@Value("${sa-token.token-name:Authorization}")
	private String tokenName;

	public OnlineController(AuthAccountPort authAccountPort, WsMessageSender wsMessageSender,
		StringRedisTemplate redisTemplate) {
		this.authAccountPort = authAccountPort;
		this.wsMessageSender = wsMessageSender;
		this.redisTemplate = redisTemplate;
	}

	/**
	 * 在线会话列表：遍历所有账号会话，展开每个终端为一行。
	 * 安全红线：tokenValue 永不明文下发（明文即会话凭据，泄露=会话冒用），踢单端由前端回传 loginId+deviceType+tokenMask 服务端解析。
	 * <p>用户已删/不存在时仍列出终端，并标 {@code stale=true}（账号/昵称不再用裸「-」误导运维）。
	 */
	@GetMapping("/list")
	@SaCheckPermission(PERM_LIST)
	public R<List<Map<String, Object>>> list() {
		TenantContext.requirePlatformSuperAdmin();
		List<SaSession> sessions = loadSessions();
		Map<Long, AuthAccount> users = loadUsers(sessions);
		List<Map<String, Object>> rows = new ArrayList<>();
		for (SaSession session : sessions) {
			Object loginId = session.getLoginId();
			Long uid = parseLoginId(loginId);
			AuthAccount user = uid == null ? null : users.get(uid);
			boolean stale = user == null;
			for (SaTerminalInfo terminal : session.terminalListCopy()) {
				Map<String, Object> row = new LinkedHashMap<>();
				row.put("loginId", loginId == null ? null : loginId.toString());
				row.put("stale", stale);
				if (stale) {
					// 失效会话：展示 loginId 便于定位，昵称标明已失效（e2e/删户残留常见）
					row.put("username", loginId == null ? "-" : loginId.toString());
					row.put("nickname", I18n.translate("账号已失效"));
				} else {
					row.put("username", user.username());
					row.put("nickname", user.nickname() == null ? user.username() : user.nickname());
				}
				row.put("tokenMask", mask(terminal.getTokenValue()));
				row.put("deviceType", terminal.getDeviceType());
				// 登录时经 SaLoginParameter.terminalExtra 落终端的 IP/UA（G90 补展示，机制不动）
				Object ip = terminal.getExtra(MonitorConstants.TERMINAL_EXTRA_IP);
				Object ua = terminal.getExtra(MonitorConstants.TERMINAL_EXTRA_UA);
				row.put("ip", ip == null ? "-" : ip.toString());
				row.put("userAgent", ua == null ? "-" : ua.toString());
				row.put("loginTime", format(terminal.getCreateTime()));
				rows.add(row);
			}
		}
		return R.data(rows);
	}

	/**
	 * 清理失效会话：用户已删或不存在于库中的 Redis 会话整账号踢出并断开推送。
	 * 返回清理的终端行数（便于前端提示）。
	 */
	@PostMapping("/cleanup-stale")
	@SaCheckPermission(PERM_KICKOUT)
	@RepeatSubmit
	@OperationLog("清理失效会话")
	public R<Integer> cleanupStale() {
		TenantContext.requirePlatformSuperAdmin();
		List<SaSession> sessions = loadSessions();
		Map<Long, AuthAccount> users = loadUsers(sessions);
		int terminals = 0;
		for (SaSession session : sessions) {
			Object loginId = session.getLoginId();
			Long uid = parseLoginId(loginId);
			if (uid != null && users.containsKey(uid)) {
				continue;
			}
			if (loginId == null) {
				continue;
			}
			terminals += session.terminalListCopy().size();
			StpUtil.kickout(loginId);
			closePushSessions(loginId.toString());
		}
		return R.data(terminals);
	}

	/** 强制下线：传 loginId+deviceType(+tokenMask) 踢单端（服务端按会话终端解析真实 token，前端从不持有明文）；
	 *  仅传 loginId 踢该账号全部端；踢人后同步断开实时推送连接 */
	@PostMapping("/kickout")
	@SaCheckPermission(PERM_KICKOUT)
	@RepeatSubmit
	@OperationLog("强制下线")
	public R<Void> kickout(@RequestBody Map<String, String> body) {
		TenantContext.requirePlatformSuperAdmin();
		String loginId = body == null ? null : body.get("loginId");
		String deviceType = body == null ? null : body.get("deviceType");
		String tokenMask = body == null ? null : body.get("tokenMask");
		if (loginId == null || loginId.isBlank()) {
			throw new ServiceException("缺少会话标识");
		}
		Long uid = parseLoginId(loginId);
		if (uid == null) {
			throw new ServiceException("缺少会话标识");
		}
		boolean byDevice = deviceType != null && !deviceType.isBlank();
		boolean byMask = tokenMask != null && !tokenMask.isBlank();
		if (!byDevice && !byMask) {
			authAccountPort.invalidateSessions(uid);
		} else {
			// 终端已离线或标识不唯一时，不能扩大下线范围。
			SaSession session = StpUtil.getSessionByLoginId(loginId, false);
			if (session != null) {
				List<String> matches = session.terminalListCopy().stream()
					.filter(t -> !byDevice || deviceType.equals(String.valueOf(t.getDeviceType())))
					.map(SaTerminalInfo::getTokenValue)
					.filter(t -> t != null && !t.isBlank() && (!byMask || tokenMask.equals(mask(t))))
					.distinct().limit(2).toList();
				if (matches.size() == 1) {
					// AuthTokenListener 同步回收该终端的刷新会话和推送连接。
					AfterCommit.execute(() -> StpUtil.kickoutByTokenValue(matches.getFirst()));
				}
			}
		}
		return R.success("已强制下线");
	}

	/** 断开该账号全部端的推送连接；loginId 非数字（非常规账号）或断开失败时跳过，不影响踢人主流程 */
	private void closePushSessions(String loginId) {
		try {
			wsMessageSender.closeUser(Long.valueOf(loginId), null, FORCE_OFFLINE_REASON);
		} catch (Exception e) {
			log.warn("断开推送连接失败 loginId={}", loginId, e);
		}
	}

	private List<SaSession> loadSessions() {
		List<SaSession> sessions = new ArrayList<>();
		String pattern = tokenName + ":" + StpUtil.getLoginType() + ":session:*";
		for (String sid : RedisScanSupport.scan(redisTemplate, pattern)) {
			if (sessions.size() >= MAX_SESSIONS) {
				break;
			}
			SaSession session = StpUtil.getSessionBySessionId(sid);
			if (session != null) {
				sessions.add(session);
			}
		}
		return sessions;
	}

	/** 批量解析会话用户（忽略租户 + 一次 IN 查询），避免按终端 N+1 */
	private Map<Long, AuthAccount> loadUsers(List<SaSession> sessions) {
		Set<Long> ids = new HashSet<>();
		for (SaSession session : sessions) {
			Long id = parseLoginId(session.getLoginId());
			if (id != null) {
				ids.add(id);
			}
		}
		if (ids.isEmpty()) {
			return Map.of();
		}
		return authAccountPort.findByIdsIgnoreTenant(ids);
	}

	private Long parseLoginId(Object loginId) {
		if (loginId == null) {
			return null;
		}
		try {
			return Long.valueOf(loginId.toString());
		} catch (NumberFormatException e) {
			return null;
		}
	}

	private String mask(String token) {
		if (token == null || token.length() <= 8) {
			return "****";
		}
		return token.substring(0, 4) + "****" + token.substring(token.length() - 4);
	}

	private String format(long epochMilli) {
		return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMilli), ZoneId.systemDefault()).format(FMT);
	}
}
