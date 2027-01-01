package com.mugsun.boot.auth;

import com.mugsun.boot.common.mask.ContactMask;
import cn.hutool.crypto.digest.DigestUtil;

import com.mugsun.boot.auth.lock.LoginLockStore;
import com.mugsun.boot.security.SecurityPolicyService;
import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.tool.exception.ServiceException;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 登录锁定：按用户名维度累计失败次数，达阈值后锁定一段时间（防暴力破解与账号枚举）。
 * 失败计数与锁定标记默认落 Redis——重启不清零、多实例共享；开发态缺 Redis 时可降级为进程内存储。
 * 阈值/时长取自安全策略参数（后台可改、即时生效）。
 */
@Service
public class LoginLockService implements com.mugsun.boot.auth.spi.LoginLockPort {

	@org.springframework.beans.factory.annotation.Value("${mugsun.demo.enabled:false}")
	private boolean demoMode;

	private static final int MAX_REASON = 200;
	private static final int MAX_MINUTES = 30 * 24 * 60;
	/** 演示模式下密码登录的锁键在账号后面带的来源地址后缀 */
	private static final String IP_SUFFIX = "@ip:";

	private final SecurityPolicyService securityPolicyService;
	private final LoginLockStore store;

	public LoginLockService(SecurityPolicyService securityPolicyService, LoginLockStore store) {
		this.securityPolicyService = securityPolicyService;
		this.store = store;
	}

	/** 校验未锁定。没有过期时间的锁一直有效，直到管理员解锁。 */
	public void assertNotLocked(String username) {
		if (!store.hasLock(username)) {
			return;
		}
		Long ttl = store.getLockTtlSeconds(username);
		String reason = reasonOf(username);
		boolean hasReason = reason != null && !reason.isBlank();
		if (ttl == null || ttl < 0) {
			throw new ServiceException(hasReason ? I18n.get("账号已锁定：{0}。请联系管理员解锁", I18n.translate(reason)) : "账号已锁定，请联系管理员解锁");
		}
		long minutes = Math.max(1, (ttl + 59) / 60);
		if (hasReason) {
			throw new ServiceException(I18n.get("账号已锁定：{0}。请 {1} 分钟后再试，或联系管理员解锁", I18n.translate(reason), minutes));
		}
		throw new ServiceException(I18n.get("账号已锁定，请 {0} 分钟后再试", minutes));
	}

	/** 组装锁键：租户维度 + 账号——多租户同名账号（如各租户 admin）独立计数，防跨租户连锁锁定与针对性锁死 */
	public String keyOf(String tenantId, String username) {
		return "phone".equals(tenantId) || ContactMask.phoneLike(username)
			? tenantId + ":~" + DigestUtil.sha256Hex(tenantId + ":" + username)
			: tenantId + ":" + username;
	}

	/**
	 * 密码登录用的锁键。只读演示模式下演示账号密码公开，按「租户+账号+来源 IP」锁定：
	 * 一个 IP 输错只锁住它自己，不能把公开账号锁死给所有访客。非 demo 同 {@link #keyOf}。
	 */
	public String keyForLogin(String tenantId, String username, String clientIp) {
		String key = keyOf(tenantId, username);
		if (!demoMode) {
			return key;
		}
		String scoped = key + IP_SUFFIX + (clientIp == null ? "-" : clientIp);
		return ContactMask.phoneLike(username) ? tenantId + ":~" + DigestUtil.sha256Hex(scoped) : scoped;
	}

	/**
	 * 从锁键取出账号：去掉「租户:」前缀和演示模式下的「@ip:来源地址」后缀，与 {@link #keyOf}、{@link #keyForLogin} 对应。
	 * 锁键里没有冒号时返回 null。
	 */
	public String usernameOf(String lockKey) {
		int colon = lockKey == null ? -1 : lockKey.indexOf(':');
		if (colon < 0) {
			return null;
		}
		String username = lockKey.substring(colon + 1);
		int ip = username.indexOf(IP_SUFFIX);
		return ip < 0 ? username : username.substring(0, ip);
	}

	/** 记录一次失败，达阈值则锁定；计数窗口 = 锁定时长，滑动刷新，落锁路径走 store 原子方法。 */
	public void recordFail(String username) {
		int lockMinutes = securityPolicyService.getLockMinutes();
		Duration ttl = Duration.ofMinutes(lockMinutes);
		store.recordFailOrLock(username, ttl, securityPolicyService.getLoginFailMax(),
			"fail", "连续登录失败次数过多", ttl);
	}

	/**
	 * 管理员锁定。minutes 为空或小于等于 0 时一直锁定，直到解锁。
	 */
	public void manualLock(String lockKey, String reason, Integer minutes, String operator) {
		if (reason == null || reason.isBlank()) {
			throw new ServiceException("请填写锁定原因");
		}
		String text = reason.trim();
		if (text.length() > MAX_REASON) {
			throw new ServiceException("锁定原因请控制在 200 字以内");
		}
		String meta = text + "" + (operator == null ? "" : operator);
		Duration ttl = null;
		if (minutes != null && minutes > 0) {
			if (minutes > MAX_MINUTES) {
				throw new ServiceException("锁定时长不能超过 30 天，留空则一直锁定到管理员解锁");
			}
			ttl = Duration.ofMinutes(minutes);
		}
		store.setLock(lockKey, "manual", ttl);
		store.setMeta(lockKey, meta, ttl);
		store.addIndex(lockKey, ttl);
	}

	/** 当前租户仍在锁定中的账号。过期项会从索引里清掉。 */
	public List<Map<String, Object>> list(String tenantId) {
		Set<String> members = store.indexMembers();
		List<Map<String, Object>> rows = new ArrayList<>();
		String prefix = tenantId + ":";
		for (String member : members) {
			if (member == null || !member.startsWith(prefix)) {
				continue;
			}
			if (!store.hasLock(member)) {
				store.removeIndex(member);
				store.deleteMeta(member);
				continue;
			}
			Long ttl = store.getLockTtlSeconds(member);
			String raw = store.getMeta(member);
			String reason = raw;
			String operator = "";
			if (raw != null && raw.contains("")) {
				int split = raw.indexOf('');
				reason = raw.substring(0, split);
				operator = raw.substring(split + 1);
			}
			Map<String, Object> row = new LinkedHashMap<>();
			row.put("lockKey", member);
			row.put("username", member.substring(prefix.length()));
			row.put("reason", reason == null ? "" : reason);
			row.put("operator", operator);
			boolean permanent = ttl == null || ttl < 0;
			row.put("permanent", permanent);
			row.put("remainMinutes", permanent ? null : Math.max(1, (ttl + 59) / 60));
			rows.add(row);
		}
		return rows;
	}

	/** 登录成功或管理员解锁后清除计数与锁定 */
	public void clear(String username) {
		store.deleteFail(username);
		store.deleteLock(username);
		store.deleteMeta(username);
		store.removeIndex(username);
	}

	private String reasonOf(String username) {
		String raw = store.getMeta(username);
		if (raw == null) {
			return null;
		}
		int split = raw.indexOf('');
		return split < 0 ? raw : raw.substring(0, split);
	}

	/** 账号是否处于锁定中（锁键存在即锁定；登录日志页「解锁」按钮显隐依据） */
	public boolean isLocked(String username) {
		return store.hasLock(username);
	}

	/** 批量查询一组锁键中当前处于锁定中的子集（列表页单次 MGET 消 N+1 Redis 往返） */
	public Set<String> findLockedKeys(Collection<String> lockKeys) {
		return store.findLockedKeys(lockKeys);
	}
}
