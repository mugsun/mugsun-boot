package com.mugsun.boot.auth;

import com.mugsun.boot.auth.spi.AuthAccount;
import com.mugsun.boot.auth.spi.SessionEpochPort;
import com.mugsun.boot.auth.spi.AuthAccountPort;
import com.mugsun.boot.tenant.TenantValidator;
import com.mugsun.core.tool.exception.ServiceException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;

/** 预留期间旧记录保持有效，只有提交成功后才回收上一终端。 */
@Service
public class AuthTokenSessionService implements SessionEpochPort {
	private static final Logger log = LoggerFactory.getLogger(AuthTokenSessionService.class);
	public static final long ACCESS_TIMEOUT_DEFAULT = 7200L;
	public static final long ACCESS_TIMEOUT_MIN = 60L;
	public static final long ACCESS_TIMEOUT_MAX = 7200L;
	public static final long ACTIVE_TIMEOUT_SECONDS = 1800L;
	public static final long REFRESH_TTL_SECONDS = 2592000L;
	public static final long ROTATE_GRACE_SECONDS = 60L;
	public static final long ROTATED_TOMBSTONE_SECONDS = 600L;
	public static final String EXPIRED_MESSAGE = "登录已失效，请重新登录";

	private static final String CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
	private static final SecureRandom RANDOM = new SecureRandom();
	private static final int MAX_PENDING_RETIREMENTS = 4096;
	private static final int RETIREMENT_BATCH = 128;
	private static final Pattern FORMAT = Pattern.compile("[A-Za-z0-9]{" + RefreshFamilyStore.REFRESH_LENGTH + "}");

	private final RefreshFamilyStore store;
	private final AuthAccountPort accounts;
	private final TenantValidator tenants;
	private final SaAccessSessions sessions;
	private final LinkedHashSet<String> pendingRetirements = new LinkedHashSet<>();

	AuthTokenSessionService(RefreshFamilyStore store, AuthAccountPort accounts, TenantValidator tenants,
							SaAccessSessions sessions) {
		this.store = store;
		this.accounts = accounts;
		this.tenants = tenants;
		this.sessions = sessions;
	}

	public static long clampAccessTimeout(Integer requested) {
		if (requested == null) {
			return ACCESS_TIMEOUT_DEFAULT;
		}
		if (requested < ACCESS_TIMEOUT_MIN) {
			return ACCESS_TIMEOUT_MIN;
		}
		return Math.min(requested.longValue(), ACCESS_TIMEOUT_MAX);
	}

	/** 一对令牌签发结果（access + 轮换后的新 refresh + access 有效期秒数） */
	public record TokenPair(String token, String refreshToken, long expiresIn) {
	}

	@Override
	public long currentEpoch(Long uid) {
		try {
			Long cached = store.cachedEpoch(uid);
			if (cached != null) {
				return cached;
			}
		} catch (RuntimeException unavailable) {
			return databaseEpoch(uid);
		}
		long epoch = databaseEpoch(uid);
		try {
			return store.publish(uid, epoch);
		} catch (RuntimeException unavailable) {
			return epoch;
		}
	}

	private long databaseEpoch(Long uid) {
		AuthAccount account = accounts.findById(uid);
		if (account == null || account.sessionEpoch() < 1) {
			throw expired();
		}
		return account.sessionEpoch();
	}

	public String issueRefresh(Long userId, String tenant, String client, String access, long timeout, long epoch) {
		String id = randomStr(RefreshFamilyStore.FAMILY_LENGTH);
		String refresh = id + randomStr(48);
		try {
			long current = currentEpoch(userId);
			if (epoch > current) {
				current = store.publish(userId, epoch);
			}
			if (epoch < 1 || epoch != current) {
				throw expired();
			}
			store.index(userId, id, access);
			if (!store.create(id, userId, tenant, client, access, timeout, epoch, refresh)
				|| epoch != currentEpoch(userId) || !store.current(id, refresh)) {
				throw expired();
			}
			return refresh;
		} catch (RuntimeException ex) {
			try {
				store.revoke(id, refresh, null, 0);
			} catch (RuntimeException cleanup) {
				log.warn("撤销未完成的刷新会话失败 errorType={}", cleanup.getClass().getSimpleName());
			} finally {
				retire(access);
			}
			throw ex;
		}
	}

	public TokenPair rotate(String presented, HttpServletRequest request) {
		String id = familyId(presented);
		if (id == null) {
			throw expired();
		}
		String owner = randomStr(32);
		var state = store.reserve(id, presented, owner);
		if (state == null) {
			throw expired();
		}
		boolean reserved = "reserved".equals(state.result());
		boolean committed = false;
		String access = null;
		try {
			if ("stale".equals(state.result())) {
				revokeFamily(id);
				throw expired();
			}
			AuthAccount user = requireUsableUser(id, state);
			if (!reserved) {
				long remaining = sessions.remaining(state.access(), user.id());
				if (!store.current(id, state.refresh())) {
					throw expired();
				}
				if (remaining <= 0) {
					revokeFamily(id);
					throw expired();
				}
				return new TokenPair(state.access(), state.refresh(), remaining);
			}

			String refresh = id + randomStr(48);
			access = randomStr(48);
			store.index(user.id(), id, access);
			sessions.login(access, user, state.tenant(), state.client(), state.timeout(), request);
			if (state.epoch() != currentEpoch(user.id())) {
				revokeFamily(id);
				throw expired();
			}
			try {
				committed = store.commit(id, state, owner, refresh, access);
			} catch (RuntimeException uncertain) {
				// 连接异常可能发生在脚本执行后，先核对已提交的版本。
				committed = store.current(id, refresh);
				if (!committed) {
					throw uncertain;
				}
			}
			if (!committed) {
				throw expired();
			}
			retire(state.access());
			if (!store.current(id, refresh)) {
				throw expired();
			}
			if (state.epoch() != currentEpoch(user.id())) {
				revokeFamily(id);
				throw expired();
			}
			return new TokenPair(access, refresh, state.timeout());
		} finally {
			if (reserved && !committed) {
				if (access != null) {
					retire(access);
				}
				try {
					store.release(id, owner);
				} catch (RuntimeException cleanup) {
					// 短租约会自动到期，清理异常不能覆盖原始登录异常。
					log.warn("释放轮换预留失败 errorType={}", cleanup.getClass().getSimpleName());
				}
			}
		}
	}

	private AuthAccount requireUsableUser(String id, RefreshFamilyStore.State state) {
		AuthAccount user = accounts.findById(state.userId());
		if (user != null && user.sessionEpoch() > state.epoch()) {
			store.publish(user.id(), user.sessionEpoch());
		}
		if (user == null || !Integer.valueOf(1).equals(user.status())
			|| !state.tenant().equals(user.tenantId()) || state.epoch() != user.sessionEpoch()
			|| state.epoch() != currentEpoch(state.userId()) || tenants.validateFresh(state.tenant()) != null) {
			revokeFamily(id);
			throw expired();
		}
		return user;
	}

	public void revokeByRefresh(String refresh) {
		String id = familyId(refresh);
		if (id != null) {
			finish(store.revoke(id, refresh, null, 0));
		}
	}

	public void revokeByAccessToken(String access) {
		if (access == null || access.isBlank()) {
			return;
		}
		String id = store.lookup(access);
		// 反向索引可能仍指向已轮换的家族，必须在撤销脚本内核对当前终端。
		if (id != null && store.revoke(id, "", null, 0, access) != null) {
			store.forget(access);
		}
	}

	public void revokeFamily(String id) {
		if (id != null && !id.isBlank()) {
			finish(store.revoke(id, "", null, 0));
		}
	}

	void revokeBefore(Long uid, long epoch) {
		long latest = store.publish(uid, epoch);
		for (String id : store.families(uid)) {
			finish(store.revoke(id, "", uid, latest));
		}
	}

	private void finish(RefreshFamilyStore.Revoked revoked) {
		if (revoked != null) {
			retire(revoked.access());
		}
	}

	private void retire(String access) {
		boolean marked = tryMarkRetired(access);
		if (!logoutAndForget(access) && !marked) {
			tryMarkRetired(access);
		}
	}

	private boolean tryMarkRetired(String access) {
		try {
			store.markRetired(access);
			return true;
		} catch (RuntimeException ex) {
			log.warn("标记终端退役失败 errorType={}", ex.getClass().getSimpleName());
			return false;
		}
	}

	/** 已退役的令牌即使再次注销失败也必须拒绝，标记保留至最长有效期。 */
	public boolean logoutIfRetired(String access) {
		if (access == null || access.isBlank()) {
			return false;
		}
		boolean pending;
		synchronized (pendingRetirements) {
			pending = pendingRetirements.contains(access);
		}
		if (!pending && !store.retired(access)) {
			return false;
		}
		logoutAndForget(access);
		return true;
	}

	private boolean logoutAndForget(String access) {
		try {
			sessions.logout(access);
			store.forget(access);
			synchronized (pendingRetirements) {
				pendingRetirements.remove(access);
			}
			return true;
		} catch (RuntimeException ex) {
			synchronized (pendingRetirements) {
				// 失败项移到队尾，避免长时间失败的终端占满每一批。
				pendingRetirements.addLast(access);
				if (pendingRetirements.size() > MAX_PENDING_RETIREMENTS) {
					pendingRetirements.removeFirst();
					log.warn("待回收终端达到上限，最早的终端由请求守卫重试");
				}
			}
			log.warn("回收终端会话失败 errorType={}", ex.getClass().getSimpleName());
			return false;
		}
	}

	@Scheduled(fixedDelay = 5000)
	public void retryPendingRetirements() {
		List<String> batch;
		synchronized (pendingRetirements) {
			batch = pendingRetirements.stream().limit(RETIREMENT_BATCH).toList();
		}
		// Redis 和 Sa-Token 调用都在锁外。轮换后的旧令牌只能清理自己的反向索引。
		batch.forEach(this::retire);
	}

	private static String familyId(String refresh) {
		return refresh != null && FORMAT.matcher(refresh).matches()
			? refresh.substring(0, RefreshFamilyStore.FAMILY_LENGTH) : null;
	}

	private static ServiceException expired() {
		return new ServiceException(EXPIRED_MESSAGE);
	}

	private String randomStr(int len) {
		StringBuilder sb = new StringBuilder(len);
		for (int i = 0; i < len; i++) {
			sb.append(CHARS.charAt(RANDOM.nextInt(CHARS.length())));
		}
		return sb.toString();
	}
}
