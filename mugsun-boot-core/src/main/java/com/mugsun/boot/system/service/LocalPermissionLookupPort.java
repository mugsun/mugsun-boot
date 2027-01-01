package com.mugsun.boot.system.service;

import com.mugsun.boot.cache.ReplicaInvalidations;
import com.mugsun.boot.cache.ReplicaInvalidations.Topic;
import org.springframework.beans.factory.annotation.Autowired;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.mugsun.boot.common.constant.RoleConstants;
import com.mugsun.boot.security.spi.PermissionLookupPort;
import com.mugsun.boot.system.entity.SysMenu;
import com.mugsun.boot.system.entity.SysRole;
import com.mugsun.boot.system.entity.SysRoleMenu;
import com.mugsun.boot.system.entity.SysUserRole;
import com.mugsun.boot.system.mapper.SysMenuMapper;
import com.mugsun.boot.system.mapper.SysRoleMapper;
import com.mugsun.boot.system.mapper.SysRoleMenuMapper;
import com.mugsun.boot.system.mapper.SysUserRoleMapper;
import com.mugsun.boot.tenant.TenantContext;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.util.function.SingletonSupplier;
import java.util.List;
import java.util.stream.Collectors;

/**
 * RBAC 权限与角色本地查库实现：单体版与微服务 system 服务内生效。
 * <p>内置按 {@code tenantId:userId} 隔离的短 TTL Caffeine 缓存（默认 30s，最多 10,000 条），
 * 消除 {@code FieldMaskInterceptor} 与 Sa-Token 鉴权在单次 {@code /system/**} 请求上的 2–8 次重复 RBAC 查库；
 * 角色/用户角色/菜单变更时主动立即驱逐对应缓存，TTL 兜底跨实例同步。
 */
@Service
public class LocalPermissionLookupPort implements PermissionLookupPort {

	static final Duration CACHE_TTL = Duration.ofSeconds(30);
	private static final long MAX_ENTRIES = 10_000L;

	private final SysUserRoleMapper userRoleMapper;
	private final SysRoleMapper roleMapper;
	private final SysRoleMenuMapper roleMenuMapper;
	private final SysMenuMapper menuMapper;

	private final Cache<String, Supplier<List<String>>> permCache = Caffeine.newBuilder()
		.maximumSize(MAX_ENTRIES)
		.expireAfterWrite(CACHE_TTL)
		.build();

	private final Cache<String, Supplier<List<String>>> roleCache = Caffeine.newBuilder()
		.maximumSize(MAX_ENTRIES)
		.expireAfterWrite(CACHE_TTL)
		.build();

	private final ReplicaInvalidations invalidations;

	public LocalPermissionLookupPort(SysUserRoleMapper userRoleMapper, SysRoleMapper roleMapper,
									 SysRoleMenuMapper roleMenuMapper, SysMenuMapper menuMapper) {
		this(userRoleMapper, roleMapper, roleMenuMapper, menuMapper, ReplicaInvalidations.local());
	}

	@Autowired
	public LocalPermissionLookupPort(SysUserRoleMapper userRoleMapper, SysRoleMapper roleMapper,
									 SysRoleMenuMapper roleMenuMapper, SysMenuMapper menuMapper,
			ReplicaInvalidations invalidations) {
		this.invalidations = invalidations;
		this.userRoleMapper = userRoleMapper;
		this.roleMapper = roleMapper;
		this.roleMenuMapper = roleMenuMapper;
		this.menuMapper = menuMapper;
		invalidations.subscribe(this::invalidate);
	}

	@Override
	public List<String> findPermissions(Long userId) {
		if (userId == null) {
			return Collections.emptyList();
		}
		// 先登记可驱逐的缓存项，再加载数据库。变更通知与加载交错时，旧结果不会重新入缓存。
		return permCache.get(cacheKey(userId), k -> SingletonSupplier.of(() -> loadPermissions(userId))).get();
	}

	@Override
	public List<String> findRoles(Long userId) {
		if (userId == null) {
			return Collections.emptyList();
		}
		return roleCache.get(cacheKey(userId), k -> SingletonSupplier.of(() -> loadRoles(userId))).get();
	}

	/** 驱逐指定用户的全部租户维度权限与角色缓存（用户授权/删用户/注册赋角色时调用）。 */
	public void evictUser(Long userId) {
		if (userId == null) {
			return;
		}
		invalidations.publish(Topic.USER, userId.toString());
	}

	private void invalidate(Topic topic, String id) {
		switch (topic) {
			case USER -> invalidateUser(id);
			case TENANT_ROLES -> invalidateTenant(id);
			case ROLES, CATCH_UP -> {
				permCache.invalidateAll();
				roleCache.invalidateAll();
			}
			default -> { }
		}
	}

	private void invalidateUser(String userId) {
		String suffix = ":" + userId;
		permCache.asMap().keySet().removeIf(k -> k.endsWith(suffix));
		roleCache.asMap().keySet().removeIf(k -> k.endsWith(suffix));
	}

	/** 驱逐指定租户的全部用户权限与角色缓存（删租户时调用）。 */
	public void evictTenant(String tenantId) {
		if (tenantId == null || tenantId.isBlank()) {
			return;
		}
		invalidations.publish(Topic.TENANT_ROLES, tenantId);
	}

	private void invalidateTenant(String tenantId) {
		String prefix = tenantId + ":";
		permCache.asMap().keySet().removeIf(k -> k.startsWith(prefix));
		roleCache.asMap().keySet().removeIf(k -> k.startsWith(prefix));
	}

	/** 清空全部 RBAC 缓存（角色授权/改角色/改删菜单时调用）。 */
	public void evictAll() {
		invalidations.publish(Topic.ROLES, "");
	}

	private static String cacheKey(Long userId) {
		String tenant = TenantContext.current();
		return (tenant == null || tenant.isBlank() ? "_" : tenant) + ":" + userId;
	}

	private List<String> loadPermissions(Long userId) {
		return TenantContext.ignore(() -> {
			List<Long> roleIds = roleIdsOf(userId);
			if (roleIds.isEmpty()) {
				return Collections.emptyList();
			}
			List<SysRole> roles = byIds(roleIds, roleMapper::selectListByIds);
			if (roles.stream().anyMatch(r -> RoleConstants.ADMIN.equals(r.getRoleCode()))) {
				return List.of("*");
			}
			List<Long> menuIds = byIds(roleIds, batch ->
				roleMenuMapper.selectListByQuery(QueryWrapper.create().in("role_id", batch)))
				.stream().map(SysRoleMenu::getMenuId).collect(Collectors.toList());
			if (menuIds.isEmpty()) {
				return Collections.emptyList();
			}
			return byIds(menuIds, menuMapper::selectListByIds).stream()
				.map(SysMenu::getPermission)
				.filter(p -> p != null && !p.isBlank())
				.toList();
		});
	}

	private List<String> loadRoles(Long userId) {
		return TenantContext.ignore(() -> {
			List<Long> roleIds = roleIdsOf(userId);
			if (roleIds.isEmpty()) {
				return Collections.emptyList();
			}
			return byIds(roleIds, roleMapper::selectListByIds).stream()
				.map(SysRole::getRoleCode)
				.toList();
		});
	}

	private static <T> List<T> byIds(List<Long> ids, Function<List<Long>, List<T>> query) {
		List<Long> unique = ids.stream().distinct().toList();
		List<T> results = new ArrayList<>();
		for (int start = 0; start < unique.size(); start += 500) {
			results.addAll(query.apply(unique.subList(start, Math.min(start + 500, unique.size()))));
		}
		return results;
	}

	private List<Long> roleIdsOf(Long userId) {
		return userRoleMapper.selectListByQuery(QueryWrapper.create().eq("user_id", userId))
			.stream().map(SysUserRole::getRoleId).collect(Collectors.toList());
	}
}
