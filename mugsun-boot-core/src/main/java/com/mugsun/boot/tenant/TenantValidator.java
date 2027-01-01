package com.mugsun.boot.tenant;

import com.mugsun.boot.cache.ReplicaInvalidations;
import com.mugsun.boot.cache.ReplicaInvalidations.Topic;
import org.springframework.beans.factory.annotation.Autowired;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.mugsun.boot.common.constant.TenantConstants;
import com.mugsun.boot.tenant.spi.TenantLookupPort;
import com.mugsun.boot.tenant.spi.TenantSnapshot;
import com.mugsun.core.i18n.message.I18n;
import com.mugsun.boot.common.tx.TransactionLocks;
import com.mugsun.core.lock.template.LockTemplate;
import com.mugsun.core.tool.exception.ServiceException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 租户生命周期校验器：状态/过期/配额/套餐的统一落点，供登录层与请求层拦截器复用。
 *
 * <p>缓存刻意采用「租户上下文无关」的本地 TTL 缓存（60s）而非 JetCache：租户与套餐是<b>平台级全局</b>数据
 * （sys_tenant 无 tenant_id），而全局 keyConvertor 会给缓存键叠加「当前租户」前缀——那会导致同一租户信息按
 * 请求方租户重复缓存，且超管在 000000 上下文的清缓存命中不到租户方上下文写入的键。故此处用不受租户前缀影响的
 * 显式缓存，写侧变更即时 evict 生效、TTL 兜底。
 *
 * <p>平台租户 {@code 000000} 永远有效、不限额、不受套餐限制（超管所属，短路豁免）。
 */
@Service
public class TenantValidator {

	/** 缓存 TTL：60 秒兜底 */
	private static final long TTL_MILLIS = 60_000L;

	private final TenantLookupPort tenantLookup;
	private final LockTemplate lockTemplate;

	private final Cache<String, TenantSnapshot> tenantCache = Caffeine.newBuilder()
		.maximumSize(10_000).expireAfterWrite(TTL_MILLIS, TimeUnit.MILLISECONDS).build();
	private final Cache<Long, Optional<Set<String>>> packageCache = Caffeine.newBuilder()
		.maximumSize(2_048).expireAfterWrite(TTL_MILLIS, TimeUnit.MILLISECONDS).build();

	private final ReplicaInvalidations invalidations;

	public TenantValidator(TenantLookupPort tenantLookup, LockTemplate lockTemplate) {
		this(tenantLookup, lockTemplate, ReplicaInvalidations.local());
	}

	@Autowired
	public TenantValidator(TenantLookupPort tenantLookup, LockTemplate lockTemplate,
			ReplicaInvalidations invalidations) {
		this.invalidations = invalidations;
		this.tenantLookup = tenantLookup;
		this.lockTemplate = lockTemplate;
		invalidations.subscribe(this::invalidate);
	}

	/** 按编号加载租户快照（本地缓存 60s，不缓存 null）。 */
	public TenantSnapshot loadTenant(String code) {
		return tenantCache.get(code, tenantLookup::findByCode);
	}

	/** 是否存在未删除的该编号租户。不走缓存：用于写入前校验（如新建租户数据源），删除后立即生效 */
	public boolean activeTenantExists(String code) {
		if (code == null || code.isBlank()) {
			return false;
		}
		return tenantLookup.activeTenantExists(code);
	}

	public void evict(String code) {
		invalidations.publish(Topic.TENANT, code);
	}

	private void invalidate(Topic topic, String id) {
		switch (topic) {
			case TENANT -> tenantCache.invalidate(id);
			case PACKAGE -> packageCache.invalidate(Long.valueOf(id));
			case CATCH_UP -> {
				tenantCache.invalidateAll();
				packageCache.invalidateAll();
			}
			default -> { }
		}
	}

	/**
	 * 加载套餐允许的前端路由 name 集合。本地缓存 60s。
	 * 返回 null = 套餐不存在或已停用（不可用）；空集 = 套餐启用但一个菜单都没勾（无授权）；
	 * 调用方不得把 null/空集当「不限」——不限只属于未绑套餐（packageId 为 null，调用方根本不调本方法）。
	 */
	public Set<String> loadPackageKeys(Long packageId) {
		return packageCache.get(packageId, id -> Optional.ofNullable(tenantLookup.findPackageMenuKeys(id)))
			.orElse(null);
	}

	public void evictPackage(Long packageId) {
		invalidations.publish(Topic.PACKAGE, packageId.toString());
	}

	/** 校验租户可用性，返回不可用原因（{@code null}=正常）。平台租户短路放行。 */
	public String validateFresh(String code) {
		if (code == null || code.isBlank()) {
			return "当前会话缺少租户上下文，请重新登录";
		}
		if (TenantConstants.DEFAULT_TENANT_ID.equals(code)) {
			return null;
		}
		tenantCache.invalidate(code);
		return invalidReason(tenantLookup.findByCode(code));
	}

	public String validate(String code) {
		if (code == null || TenantConstants.DEFAULT_TENANT_ID.equals(code)) {
			return null;
		}
		return invalidReason(loadTenant(code));
	}

	/**
	 * 校验租户可用性及套餐对该路径的模块授权，返回拒绝原因（{@code null}=允许）。
	 * 供 {@code /api/mcp}、{@code /v1/**} 等非 Sa-Token 自鉴权入口与 {@link TenantGuardInterceptor} 统一执行。
	 */
	public String validateForPath(String code, String path) {
		if (code == null || code.isBlank()) {
			return "当前会话缺少租户上下文，请重新登录";
		}
		if (TenantConstants.DEFAULT_TENANT_ID.equals(code)) {
			return null;
		}
		TenantSnapshot tenant = loadTenant(code);
		String reason = invalidReason(tenant);
		if (reason != null) {
			return reason;
		}
		return validatePackage(tenant, path);
	}

	/** 校验已加载租户快照的套餐是否授权访问 {@code path}（停用/不存在或空菜单集均 fail-closed）。 */
	public String validatePackage(TenantSnapshot tenant, String path) {
		return validateRoutes(tenant, TenantPackageModules.gatedRouteNames(path));
	}

	public String validateMenuPackage(TenantSnapshot tenant, String path) {
		return validateRoutes(tenant, TenantPackageModules.gatedMenuRouteNames(path));
	}

	private String validateRoutes(TenantSnapshot tenant, Set<String> required) {
		if (tenant == null || tenant.packageId() == null || required == null) {
			return null;
		}
		Set<String> allowed = loadPackageKeys(tenant.packageId());
		if (allowed == null) {
			return "您的套餐已停用或不存在，请联系管理员";
		}
		if (allowed.isEmpty() || Collections.disjoint(required, allowed)) {
			return "该功能不在您的套餐内，请联系管理员开通";
		}
		return null;
	}

	/** 纯校验：由已加载的租户快照判定不可用原因（供拦截器复用缓存对象，避免重复查询）。 */
	public static String invalidReason(TenantSnapshot tenant) {
		if (tenant == null) {
			return "租户不存在";
		}
		if (Integer.valueOf(0).equals(tenant.status())) {
			return "租户已停用";
		}
		if (tenant.expireTime() != null && tenant.expireTime().isBefore(LocalDateTime.now())) {
			return "租户已过期";
		}
		return null;
	}

	/**
	 * 建用户前的账号配额校验：统计租户下活跃用户数与 account_count 比较，超额抛异常。
	 * 平台租户与未设上限（&lt;0）不限制；并发安全由 {@link #quotaLocked} 保证，本方法只负责判定。
	 */
	public void assertAccountQuota(String code) {
		if (code == null || TenantConstants.DEFAULT_TENANT_ID.equals(code)) {
			return;
		}
		TenantSnapshot tenant = tenantLookup.findByCode(code);
		if (tenant == null || tenant.accountCount() == null || tenant.accountCount() < 0) {
			return;
		}
		long used = tenantLookup.countUsers(code);
		if (used >= tenant.accountCount()) {
			throw new ServiceException(I18n.get("租户账号数已达上限（{0}），请联系管理员开通", tenant.accountCount()));
		}
	}

	/**
	 * 租户级互斥执行（分布式锁，集群安全）：配额「检查+插入」等读-改-写序列在同一锁内串行，
	 * 杜绝并发 TOCTOU 超额。平台租户无需锁直接执行。抢不到不等，直接拒绝。
	 */
	public <T> T quotaLocked(String code, java.util.function.Supplier<T> action) {
		if (code == null || TenantConstants.DEFAULT_TENANT_ID.equals(code)) {
			return action.get();
		}
		return TransactionLocks.execute(lockTemplate, "quota:lock:" + code,
			() -> new ServiceException("该租户正在创建账号，请稍后重试"), action);
	}
}
