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
	private final org.dromara.x.file.storage.core.FileStorageService fileStorageService;

	public AttachService(SysAttachMapper attachMapper,
						 org.dromara.x.file.storage.core.FileStorageService fileStorageService) {
		this.attachMapper = attachMapper;
		this.fileStorageService = fileStorageService;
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
		return new AttachSummary(a.getId(), a.getName(), a.getUrl(), a.getAccessLevel(), a.getPath(),
			a.getCreateUser(), a.getTenantId());
	}

	/**
	 * 删除附件：先删存储对象、成功后才删登记行（与 FileController.remove 同口径）；
	 * 头像区附件一律跳过——那是用户头像的存放区，登记行被删后授权下载按编号找不到、文件本体却还在。
	 * 存储删除失败保留登记行并抛错，由调用方决定是否已产生其他副作用（反馈删除先删附件再删反馈）。
	 */
	@Override
	public void deleteBatchByIds(Collection<Long> ids) {
		if (ids == null || ids.isEmpty()) {
			return;
		}
		List<Long> deletable = new java.util.ArrayList<>();
		List<Long> failed = new java.util.ArrayList<>();
		for (Long id : ids) {
			if (id == null) {
				continue;
			}
			SysAttach attach = attachMapper.selectOneById(id);
			if (attach == null) {
				continue;
			}
			if (AttachPort.isAvatarArea(attach.getAccessLevel(), attach.getPath())) {
				continue;
			}
			if (attach.getPath() != null && !deleteObject(attach)) {
				failed.add(id);
				continue;
			}
			deletable.add(id);
		}
		if (!deletable.isEmpty()) {
			attachMapper.deleteBatchByIds(deletable);
		}
		if (!failed.isEmpty()) {
			throw new ServiceException("有的附件没有从存储里删掉，登记仍保留。请确认存储还能用，然后再删一次");
		}
	}

	private boolean deleteObject(SysAttach attach) {
		org.dromara.x.file.storage.core.FileInfo fileInfo =
			new org.dromara.x.file.storage.core.FileInfo();
		fileInfo.setPlatform(attach.getPlatform());
		fileInfo.setBasePath(attach.getBasePath() == null ? "" : attach.getBasePath());
		fileInfo.setPath(attach.getPath());
		fileInfo.setFilename(attach.getFilename());
		fileInfo.setUrl(attach.getUrl());
		try {
			return fileStorageService.delete(fileInfo);
		} catch (Exception e) {
			return false;
		}
	}

	@Override
	public String resolveBindableAvatarUrl(String avatar, long userId, String tenantId) {
		String value = avatar == null ? "" : avatar.trim();
		if (value.isEmpty() || value.length() > 255) {
			throw invalidAvatar();
		}
		QueryWrapper query = QueryWrapper.create();
		Long id = AttachPort.rawIdOf(value);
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
			|| !OssConstants.ACCESS_PUBLIC.equals(attach.getAccessLevel())) {
			throw invalidAvatar();
		}
		return AttachPort.isAvatarArea(attach.getAccessLevel(), attach.getPath())
			? AttachPort.RAW_PREFIX + attach.getId()
			: attach.getUrl();
	}

	private static ServiceException invalidAvatar() {
		return new ServiceException("头像只能使用你自己上传的公开图片。请重新上传头像后再保存");
	}
}
