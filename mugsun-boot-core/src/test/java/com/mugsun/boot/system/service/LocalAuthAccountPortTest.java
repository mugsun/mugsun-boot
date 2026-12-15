package com.mugsun.boot.system.service;

import com.mugsun.boot.auth.spi.AuthAccount;
import com.mugsun.boot.system.entity.SysUser;
import com.mugsun.boot.system.mapper.SysRoleMapper;
import com.mugsun.boot.system.mapper.SysUserMapper;
import com.mugsun.boot.system.mapper.SysUserRoleMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * B1 回归：第三方登录自助建号必须给 is_leader 显式赋值。
 * sys_user.is_leader 非空、ORM insert 写显式 NULL 会撞约束整单失败；
 * createSocialUser 曾漏赋该字段，导致模拟第三方登录新建用户必失败。
 */
class LocalAuthAccountPortTest {

	@Test
	void createSocialUserAssignsLeaderFlagAndDefaults() {
		SysUserMapper userMapper = mock(SysUserMapper.class);
		LocalAuthAccountPort port = new LocalAuthAccountPort(
			userMapper, mock(SysRoleMapper.class), mock(SysUserRoleMapper.class));

		AuthAccount account = port.createSocialUser("000000", "mock_open-1", "模拟用户", "encoded-pwd");

		ArgumentCaptor<SysUser> captor = ArgumentCaptor.forClass(SysUser.class);
		verify(userMapper).insert(captor.capture());
		SysUser saved = captor.getValue();
		assertThat(saved.getIsLeader()).as("is_leader 必须显式赋 0（非空列，漏赋撞约束）").isEqualTo(0);
		assertThat(saved.getStatus()).isEqualTo(1);
		assertThat(saved.getMustChangePassword()).isEqualTo(0);
		assertThat(saved.getUsername()).isEqualTo("mock_open-1");
		assertThat(saved.getTenantId()).isEqualTo("000000");
		assertThat(account.username()).isEqualTo("mock_open-1");
	}

	@Test
	void registerUserWithRoleKeepsLeaderFlagDefault() {
		SysUserMapper userMapper = mock(SysUserMapper.class);
		LocalAuthAccountPort port = new LocalAuthAccountPort(
			userMapper, mock(SysRoleMapper.class), mock(SysUserRoleMapper.class));

		port.registerUserWithRole("000000", "tester1", "测试用户", "encoded-pwd", null, null);

		ArgumentCaptor<SysUser> captor = ArgumentCaptor.forClass(SysUser.class);
		verify(userMapper).insert(captor.capture());
		assertThat(captor.getValue().getIsLeader()).isEqualTo(0);
	}
}
