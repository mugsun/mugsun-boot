package com.mugsun.boot.system.service;

import com.mugsun.boot.common.constant.OssConstants;
import com.mugsun.boot.system.entity.SysAttach;
import com.mugsun.boot.system.file.PendingObjectCleaner;
import com.mugsun.boot.system.file.UploadPolicy;
import com.mugsun.boot.system.mapper.SysAttachMapper;
import com.mugsun.boot.system.spi.AttachPort;
import com.mugsun.boot.system.spi.UserAvatarPort;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.tool.exception.ServiceException;
import org.dromara.x.file.storage.core.FileInfo;
import org.dromara.x.file.storage.core.FileStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 头像专用上传（B4）：登录用户上传自己的头像，无需 sys:file:public。
 * 对象上传后在短事务内登记附件并更新本人 sys_user.avatar。头像统一经匿名端点 {@link #RAW_PREFIX}{id} 输出（仅 public/avatar/ 范围），
 * 与存储平台（本地 enable-access 开关 / 自建本地 / MinIO / 阿里云桶 ACL）解耦。
 * 仅接受位图（png/jpg/jpeg/gif/webp；拒 svg 防 XSS），校验扩展名 + MIME + 文件头魔数，限 2MB，存公开区 public/avatar/。
 * 个人中心「改头像」的绑定只读写数据库，单独放在 {@link AvatarBinder}。
 */
@Service
public class AvatarUploadService {

	private static final Logger log = LoggerFactory.getLogger(AvatarUploadService.class);

	public static final long MAX_SIZE = 2L * 1024 * 1024;
	public static final String PATH_AVATAR = AttachPort.PATH_AVATAR;
	/** 头像对外 URL 前缀（相对后端根，前端按其它接口同样的 baseURL 拼接） */
	public static final String RAW_PREFIX = AttachPort.RAW_PREFIX;
	/** 扩展名 → 允许的 MIME */
	private static final Map<String, String> ALLOWED = Map.of(
		"png", "image/png", "jpg", "image/jpeg", "jpeg", "image/jpeg", "gif", "image/gif", "webp", "image/webp");

	private final FileStorageService fileStorageService;
	private final OssService ossService;
	private final SysAttachMapper attachMapper;
	private final UserAvatarPort avatarWriter;
	private final PendingObjectCleaner cleaner;
	private final TransactionTemplate transaction;

	public AvatarUploadService(FileStorageService fileStorageService, OssService ossService,
							   SysAttachMapper attachMapper, UserAvatarPort avatarWriter,
							   PendingObjectCleaner cleaner, PlatformTransactionManager txManager) {
		this.fileStorageService = fileStorageService;
		this.ossService = ossService;
		this.attachMapper = attachMapper;
		this.avatarWriter = avatarWriter;
		this.cleaner = cleaner;
		this.transaction = new TransactionTemplate(txManager);
	}

	/** 上传头像并更新本人 sys_user.avatar（登记 + 更新同一事务；返回的 url 即已落库的头像地址） */
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	public SysAttach upload(MultipartFile file, long userId) {
		validate(file);
		String ext = UploadPolicy.extOf(file.getOriginalFilename());
		FileInfo info;
		try {
			info = fileStorageService.of(file)
				.setPlatform(ossService.activePlatform())
				.setPath(PATH_AVATAR)
				.setSaveFilename(UploadPolicy.storedName(ext))
				// 跳过 AttachFileRecorder 自动登记，改在上传后的短事务中显式登记。
				.putAttr(OssConstants.ATTR_INTERNAL_OBJECT, "pending-avatar")
				.putAttr(OssConstants.ATTR_ACCESS, OssConstants.ACCESS_PUBLIC)
				.upload();
		} catch (RuntimeException ex) {
			log.warn("头像上传失败");
			throw new ServiceException("头像没有上传成功。请稍后再试，或联系管理员检查存储配置");
		}
		if (info == null) {
			throw new ServiceException("头像没有上传成功。请稍后再试，或联系管理员检查存储配置");
		}
		AtomicBoolean rolledBack = new AtomicBoolean();
		try {
			return transaction.execute(status -> {
				TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
					@Override
					public void afterCompletion(int completion) {
						rolledBack.set(completion == STATUS_ROLLED_BACK);
					}
				});
				return registerAndBind(info, userId);
			});
		} catch (RuntimeException | Error failure) {
			// 仅明确回滚时立即补偿。提交确认丢失时沿用直传的 60 秒宽限期，再由主库复核。
			if (rolledBack.get()) {
				cleaner.deleteOrEnqueue(info, true);
			} else {
				cleaner.enqueueFreshAfter(info, System.currentTimeMillis() + 60_000L);
			}
			throw failure;
		}
	}

	private SysAttach registerAndBind(FileInfo info, long userId) {
		SysAttach attach = new SysAttach();
		attach.sanitizeForInsert();
		attach.setCreateUser(userId);
		attach.setName(info.getOriginalFilename());
		attach.setUrl(info.getUrl());
		attach.setPath(info.getPath());
		attach.setFilename(info.getFilename());
		attach.setExt(info.getExt());
		attach.setContentType(info.getContentType());
		attach.setFileSize(info.getSize());
		attach.setPlatform(info.getPlatform());
		attach.setBasePath(info.getBasePath());
		attach.setAccessLevel(OssConstants.ACCESS_PUBLIC);
		if (attachMapper.insertSelective(attach) != 1 || attach.getId() == null) {
			throw new ServiceException("头像没有上传成功。请稍后再试，或联系管理员检查存储配置");
		}
		String url = RAW_PREFIX + attach.getId();
		attach.setUrl(url);
		avatarWriter.write(userId, url);
		return attach;
	}

	/** 匿名头像输出的范围裁决：仅 public 且位于 public/avatar/ 的附件 */
	public SysAttach requireServable(Long id) {
		SysAttach attach = id == null ? null : TenantContext.ignore(() -> attachMapper.selectOneById(id));
		if (attach == null || !AttachPort.isAvatarArea(attach.getAccessLevel(), attach.getPath())) {
			throw new ServiceException(com.mugsun.core.tool.api.ResultCode.NOT_FOUND);
		}
		return attach;
	}

	/** 扩展名 + 声明 MIME + 文件头魔数三重校验，限大小 */
	public void validate(MultipartFile file) {
		if (file == null || file.isEmpty()) {
			throw new ServiceException("请选择一张图片作为头像");
		}
		if (file.getSize() > MAX_SIZE) {
			throw new ServiceException("头像图片不能超过 2MB。请压缩后再上传");
		}
		String name = file.getOriginalFilename();
		int idx = name == null ? -1 : name.lastIndexOf('.');
		String ext = idx < 0 ? "" : name.substring(idx + 1).toLowerCase(Locale.ROOT);
		String expectedMime = ALLOWED.get(ext);
		String mime = file.getContentType() == null ? "" : file.getContentType().toLowerCase(Locale.ROOT);
		if (expectedMime == null || !expectedMime.equals(mime) || !magicMatches(file, ext)) {
			throw new ServiceException("头像只支持 png、jpg、gif、webp 图片。请换一张图片再上传");
		}
	}

	private static boolean magicMatches(MultipartFile file, String ext) {
		byte[] h = new byte[12];
		int n;
		try (InputStream in = file.getInputStream()) {
			n = in.readNBytes(h, 0, h.length);
		} catch (IOException e) {
			return false;
		}
		return switch (ext) {
			case "png" -> n >= 8 && (h[0] & 0xFF) == 0x89 && h[1] == 'P' && h[2] == 'N' && h[3] == 'G';
			case "jpg", "jpeg" -> n >= 3 && (h[0] & 0xFF) == 0xFF && (h[1] & 0xFF) == 0xD8 && (h[2] & 0xFF) == 0xFF;
			case "gif" -> n >= 6 && h[0] == 'G' && h[1] == 'I' && h[2] == 'F' && h[3] == '8';
			case "webp" -> n >= 12 && h[0] == 'R' && h[1] == 'I' && h[2] == 'F' && h[3] == 'F'
				&& h[8] == 'W' && h[9] == 'E' && h[10] == 'B' && h[11] == 'P';
			default -> false;
		};
	}
}
