package com.mugsun.boot.system.service;

import com.mugsun.boot.log.DataRecordEntityListener.TypedBeforeSnapshotLoader;
import com.mugsun.boot.system.entity.SysUser;
import com.mugsun.boot.system.mapper.SysUserMapper;
import org.springframework.stereotype.Component;

/** 实体映射先由 Sm4GcmTypeHandler 解密，再交给审计监听器恒脱敏。 */
@Component
public class UserAuditSnapshotLoader implements TypedBeforeSnapshotLoader<SysUser> {

	private final SysUserMapper mapper;

	public UserAuditSnapshotLoader(SysUserMapper mapper) {
		this.mapper = mapper;
	}

	@Override
	public Class<SysUser> entityType() {
		return SysUser.class;
	}

	@Override
	public SysUser load(Long id) {
		return mapper.selectOneById(id);
	}
}
