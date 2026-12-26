package com.mugsun.boot.system.service;

import com.mugsun.boot.security.SecurityPolicyService;
import com.mugsun.boot.security.entity.SysPasswordLog;
import com.mugsun.boot.security.mapper.SysPasswordLogMapper;
import com.mugsun.boot.security.spi.PasswordPolicyPort;
import com.mugsun.boot.system.entity.SysUser;
import com.mugsun.boot.system.mapper.SysUserMapper;
import com.mugsun.boot.tenant.TenantContext;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 密码合规与历史防重本地查库实现：单体版与微服务 system 服务内生效。
 */
@Service
public class LocalPasswordPolicyPort implements PasswordPolicyPort {

	private final SysUserMapper userMapper;
	private final SysPasswordLogMapper passwordLogMapper;

	public LocalPasswordPolicyPort(SysUserMapper userMapper, SysPasswordLogMapper passwordLogMapper) {
		this.userMapper = userMapper;
		this.passwordLogMapper = passwordLogMapper;
	}

	@Override
	public boolean isMustChangePassword(Long userId) {
		if (userId == null) {
			return false;
		}
		SysUser user = TenantContext.ignore(() -> userMapper.selectOneById(userId));
		return user != null && SecurityPolicyService.isMustChangePassword(user.getMustChangePassword());
	}

	@Override
	public List<String> findRecentEncodedPasswords(Long userId, int limit) {
		if (userId == null || limit <= 0) {
			return List.of();
		}
		return passwordLogMapper.selectListByQuery(
				QueryWrapper.create().eq("user_id", userId).orderBy("create_time", false).limit(limit))
			.stream()
			.map(SysPasswordLog::getPassword)
			.filter(p -> p != null && !p.isEmpty())
			.toList();
	}

	@Override
	public void recordPassword(Long userId, String encodedPassword) {
		if (userId == null || encodedPassword == null) {
			return;
		}
		SysPasswordLog log = new SysPasswordLog();
		log.setUserId(userId);
		log.setPassword(encodedPassword);
		log.setCreateTime(LocalDateTime.now());
		passwordLogMapper.insert(log);
	}

	@Override
	public LocalDateTime findLatestPasswordTime(Long userId) {
		if (userId == null) {
			return null;
		}
		SysPasswordLog last = passwordLogMapper.selectOneByQuery(
			QueryWrapper.create().eq("user_id", userId).orderBy("create_time", false).limit(1));
		return last == null ? null : last.getCreateTime();
	}
}
