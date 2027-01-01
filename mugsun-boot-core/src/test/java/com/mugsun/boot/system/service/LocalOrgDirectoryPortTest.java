package com.mugsun.boot.system.service;

import com.mugsun.boot.common.constant.FieldMaskConstants;
import com.mugsun.boot.common.mask.FieldMaskContext;
import com.mugsun.boot.system.entity.SysUser;
import com.mugsun.boot.system.mapper.SysUserMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LocalOrgDirectoryPortTest {

	@Test
	void directoryMasksBothProjectionsAndKeepsEntityAndEmailIntact() {
		var user = new SysUser();
		user.setId(7L);
		user.setPhone("1".repeat(11));
		user.setEmail("e");
		var mapper = mock(SysUserMapper.class);
		when(mapper.selectOneById(7L)).thenReturn(user);
		when(mapper.selectListByIds(List.of(7L))).thenReturn(List.of(user));
		var directory = new LocalOrgDirectoryPort(mapper, null, null, null);
		try {
			assertThat(directory.findUserById(7L).phone()).isNull();
			FieldMaskContext.resolve(List.of(FieldMaskConstants.PERM_USER_PHONE_PLAIN));
			assertThat(directory.findUsersByIds(List.of(7L)).get(7L).phone()).isNull();
			FieldMaskContext.resolve(List.of(FieldMaskConstants.PERM_USER_PHONE));
			var profile = directory.findUserById(7L);
			assertThat(profile.phone()).isEqualTo("111****1111");
			assertThat(profile.email()).isEqualTo("e");
			assertThat(directory.findUsersByIds(List.of(7L)).get(7L)).isEqualTo(profile);
			FieldMaskContext.resolve(List.of("*"));
			assertThat(directory.findUserById(7L).phone()).isEqualTo("1".repeat(11));
			assertThat(user.getPhone()).isEqualTo("1".repeat(11));
		} finally {
			FieldMaskContext.clear();
		}
	}
}
