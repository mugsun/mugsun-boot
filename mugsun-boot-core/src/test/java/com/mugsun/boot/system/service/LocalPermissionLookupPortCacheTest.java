package com.mugsun.boot.system.service;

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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Bottleneck #3 回归测试：验证 {@link LocalPermissionLookupPort} 的 Caffeine 短 TTL 缓存
 * 按 {@code tenantId:userId} 隔离并消除单请求重复 RBAC 查库，且变更时立即驱逐生效。
 */
class LocalPermissionLookupPortCacheTest {

	private SysUserRoleMapper userRoleMapper;
	private SysRoleMapper roleMapper;
	private SysRoleMenuMapper roleMenuMapper;
	private SysMenuMapper menuMapper;
	private LocalPermissionLookupPort port;

	@BeforeEach
	void setUp() {
		userRoleMapper = mock(SysUserRoleMapper.class);
		roleMapper = mock(SysRoleMapper.class);
		roleMenuMapper = mock(SysRoleMenuMapper.class);
		menuMapper = mock(SysMenuMapper.class);
		port = new LocalPermissionLookupPort(userRoleMapper, roleMapper, roleMenuMapper, menuMapper);

		SysUserRole ur = new SysUserRole();
		ur.setUserId(100L);
		ur.setRoleId(10L);
		when(userRoleMapper.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(ur));

		SysRole role = new SysRole();
		role.setId(10L);
		role.setRoleCode("operator");
		when(roleMapper.selectListByIds(anyCollection())).thenReturn(List.of(role));

		SysRoleMenu rm = new SysRoleMenu();
		rm.setRoleId(10L);
		rm.setMenuId(1000L);
		when(roleMenuMapper.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(rm));

		SysMenu menu = new SysMenu();
		menu.setId(1000L);
		menu.setPermission("sys:user:list");
		when(menuMapper.selectListByIds(anyCollection())).thenReturn(List.of(menu));
	}

	@AfterEach
	void tearDown() {
		TenantContext.clear();
	}

	@Test
	@DisplayName("同一租户内连续查询权限与角色命中 Caffeine 缓存，不再重复打库")
	void cachesPermissionsAndRolesWithinTenant() {
		TenantContext.execute("100001", () -> {
			for (int i = 0; i < 5; i++) {
				assertThat(port.findPermissions(100L)).containsExactly("sys:user:list");
				assertThat(port.findRoles(100L)).containsExactly("operator");
			}
		});
		// 仅首次冷查各执行 1 次（perm 1 次 + role 1 次 = 2 次），而非 5×2 = 10 次
		verify(userRoleMapper, times(2)).selectListByQuery(any(QueryWrapper.class));
		verify(roleMenuMapper, times(1)).selectListByQuery(any(QueryWrapper.class));
		verify(menuMapper, times(1)).selectListByIds(anyCollection());
	}

	@Test
	@DisplayName("缓存键按 tenantId:userId 隔离，且 evictUser / evictTenant / evictAll 立即驱逐")
	void isolatesByTenantAndEvictsImmediately() {
		TenantContext.execute("100001", () -> assertThat(port.findPermissions(100L)).containsExactly("sys:user:list"));
		TenantContext.execute("200002", () -> assertThat(port.findPermissions(100L)).containsExactly("sys:user:list"));
		verify(menuMapper, times(2)).selectListByIds(anyCollection());

		// evictTenant 仅清 100001，不影响 200002
		port.evictTenant("100001");
		TenantContext.execute("200002", () -> assertThat(port.findPermissions(100L)).containsExactly("sys:user:list"));
		verify(menuMapper, times(2)).selectListByIds(anyCollection());
		TenantContext.execute("100001", () -> assertThat(port.findPermissions(100L)).containsExactly("sys:user:list"));
		verify(menuMapper, times(3)).selectListByIds(anyCollection());

		// evictUser 清除该用户权限缓存
		SysMenu updated = new SysMenu();
		updated.setId(1000L);
		updated.setPermission("sys:user:export");
		when(menuMapper.selectListByIds(anyCollection())).thenReturn(List.of(updated));
		port.evictUser(100L);
		TenantContext.execute("100001", () -> assertThat(port.findPermissions(100L)).containsExactly("sys:user:export"));

		// evictAll 清空全部缓存
		port.evictAll();
		TenantContext.execute("200002", () -> assertThat(port.findPermissions(100L)).containsExactly("sys:user:export"));
		verify(menuMapper, times(5)).selectListByIds(anyCollection());
	}

	@Test
	void invalidationDuringRoleReadCannotRepopulateOldRoles() throws Exception {
		var entered = new java.util.concurrent.CountDownLatch(1);
		var release = new java.util.concurrent.CountDownLatch(1);
		var old = new SysRole();
		old.setRoleCode("v1");
		when(roleMapper.selectListByIds(anyCollection())).thenAnswer(call -> {
			entered.countDown();
			if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError();
			return List.of(old);
		}).thenReturn(List.of());
		var reading = java.util.concurrent.CompletableFuture.supplyAsync(() ->
			TenantContext.execute("s1", () -> port.findRoles(1L)));
		try {
			assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
			port.evictUser(1L);
		} finally {
			release.countDown();
		}
		assertThat(reading.join()).containsExactly("v1");
		assertThat(TenantContext.execute("s1", () -> port.findRoles(1L))).isEmpty();
	}

	@Test
	void roleLookupBindsAtMostFiveHundredIdsPerQuery() {
		var associations = java.util.stream.LongStream.rangeClosed(1, 3001).mapToObj(id -> {
			var link = new SysUserRole();
			link.setRoleId(id);
			return link;
		}).toList();
		when(userRoleMapper.selectListByQuery(any(QueryWrapper.class))).thenReturn(associations);
		when(roleMapper.selectListByIds(anyCollection())).thenAnswer(call -> {
			java.util.Collection<Long> ids = call.getArgument(0);
			assertThat(ids).hasSizeBetween(1, 500);
			return ids.stream().map(id -> {
				var role = new SysRole();
				role.setRoleCode("v" + id);
				return role;
			}).toList();
		});
		assertThat(TenantContext.execute("s1", () -> port.findRoles(1L))).hasSize(3001);
		verify(roleMapper, times(7)).selectListByIds(anyCollection());
	}
}
