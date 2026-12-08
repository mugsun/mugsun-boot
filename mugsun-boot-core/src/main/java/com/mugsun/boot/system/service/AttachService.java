package com.mugsun.boot.system.service;

import com.mugsun.boot.common.constant.OssConstants;
import com.mugsun.boot.system.entity.SysAttach;
import com.mugsun.boot.system.mapper.SysAttachMapper;
import com.mugsun.boot.system.spi.AttachPort;
import com.mugsun.boot.system.spi.AttachSummary;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.List;

/**
 * 附件登记门面：跨域按 id 查删与头像附件归属校验，勿直连 {@link SysAttachMapper}。
 */
@Service
public class AttachService implements AttachPort {

	private final SysAttachMapper attachMapper;

	public AttachService(SysAttachMapper attachMapper) {
		this.attachMapper = attachMapper;
	}

	public SysAttach getById(Long id) {
		if (id == null) {
			return null;
		}
		return attachMapper.selectOneById(id);
	}

	@Override
	public AttachSummary findSummaryById(Long id) {
		SysAttach a = getById(id);
		if (a == null) {
			return null;
		}
		return new AttachSummary(a.getId(), a.getName(), a.getUrl(), a.getAccess(), a.getPath(),
			a.getCreateUser(), a.getTenantId());
	}

	@Override
	public void deleteBatchByIds(Collection<Long> ids) {
		if (ids == null || ids.isEmpty()) {
			return;
		}
		attachMapper.deleteBatchByIds(List.copyOf(ids));
	}

	@Override
	public String resolveBindableAvatarUrl(String avatar, long userId, String tenantId) {
		String value = avatar == null ? "" : avatar.trim();
		if (value.isEmpty() || value.length() > 255) {
			throw invalidAvatar();
		}
		QueryWrapper query = QueryWrapper.create();
		Long id = AvatarBinder.rawIdOf(value);
		if (id != null) {
			query.eq("id", id);
		} else {
			query.eq("url", value);
		}
		boolean scoped = tenantId != null && !TenantContext.ALL.equals(tenantId) && !TenantContext.IGNORE.equals(tenantId);
		if (scoped) {
			query.eq("tenant_id", tenantId);
		}
		SysAttach attach = attachMapper.selectOneByQuery(query);
		if (attach == null || (scoped && !tenantId.equals(attach.getTenantId()))
			|| attach.getCreateUser() == null || attach.getCreateUser() != userId
			|| !OssConstants.ACCESS_PUBLIC.equals(attach.getAccess())) {
			throw invalidAvatar();
		}
		return AvatarBinder.isAvatarArea(attach.getAccess(), attach.getPath())
			? AvatarBinder.RAW_PREFIX + attach.getId()
			: attach.getUrl();
	}

	private static ServiceException invalidAvatar() {
		return new ServiceException("头像只能使用你自己上传的公开图片。请重新上传头像后再保存");
	}
}
