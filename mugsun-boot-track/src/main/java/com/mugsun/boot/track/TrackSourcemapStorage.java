package com.mugsun.boot.track;

import com.mugsun.boot.common.constant.OssConstants;
import com.mugsun.boot.common.constant.TrackConstants;
import org.dromara.x.file.storage.core.FileInfo;
import org.dromara.x.file.storage.core.FileStorageService;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.nio.file.Path;
import org.dromara.x.file.storage.spring.SpringFileStorageProperties;

/**
 * sourcemap 对象存储通道（x-file-storage，私有存储语义照回放域 G100 先例）：
 * .map 本体原样落默认存储平台，绝不进数据库事实表。
 * <p><b>对象键</b>：{@code sourcemap/{app_key}/{release}/{uuid}.map}。每次上传独立存放，
 * 原文件名仅用于元数据匹配。新旧对象均按 storage_key 定位。
 * <p><b>登记纪律</b>：上传 attr 带 {@link OssConstants#ATTR_INTERNAL_OBJECT} 内部对象标记，
 * AttachFileRecorder 据此跳过 sys_attach 登记（sourcemap 非附件，元数据自管于 track_sourcemap）。
 * <p><b>平台坐标</b>：写入记录 platform + basePath 到元数据行，读取/删除按原坐标重建 FileInfo——
 * 默认平台配置日后切换不影响存量文件寻址。
 */
@Component
public class TrackSourcemapStorage {

	private final FileStorageService fileStorageService;

	private final SpringFileStorageProperties properties;

	public TrackSourcemapStorage(FileStorageService fileStorageService, SpringFileStorageProperties properties) {
		this.fileStorageService = fileStorageService;
		this.properties = properties;
	}

	/** 对象路径（x-file-storage path 段，不含 basePath；尾带 /） */
	public static String pathOf(String appKey, String release) {
		return TrackConstants.SOURCEMAP_PATH_PREFIX + appKey + "/" + release + "/";
	}

	/** 完整对象键（含 basePath 前缀）：{@code basePath + path + filename}，与 FileInfo 落库口径一致 */
	public static String fullKey(String basePath, String path, String filename) {
		return (basePath == null ? "" : basePath) + path + filename;
	}

	FileInfo plan(String appKey, String release) {
		String platform = fileStorageService.getDefaultPlatform();
		String base = TrackStoragePaths.basePath(fileStorageService, properties, platform);
		return toFileInfo(platform, base, fullKey(base, pathOf(appKey, release), UUID.randomUUID() + ".map"));
	}

	/** 上传文件流，回执的对象坐标必须等于上传前持久登记的坐标。 */
	void save(FileInfo plan, String filename, Path file) {
		FileInfo stored = fileStorageService.of(file.toFile())
			.setPlatform(plan.getPlatform())
			.setPath(plan.getPath())
			.setOriginalFilename(filename)
			.setSaveFilename(plan.getFilename())
			.setContentType(TrackConstants.SOURCEMAP_CONTENT_TYPE)
			.putAttr(OssConstants.ATTR_INTERNAL_OBJECT, OssConstants.INTERNAL_OBJECT_TRACK_SOURCEMAP)
			.upload();
		if (stored == null || !plan.getPlatform().equals(stored.getPlatform())
				|| !plan.getPath().equals(stored.getPath()) || !plan.getFilename().equals(stored.getFilename())
				|| !plan.getBasePath().equals(java.util.Objects.toString(stored.getBasePath(), ""))) {
			throw new IllegalStateException("符号表上传回执与预留坐标不符");
		}
	}

	/** 读取文件字节（按元数据行记录的平台坐标重建 FileInfo；对象不存在/平台下线抛异常由调用方转 400） */
	public byte[] load(String platform, String basePath, String storageKey) {
		return fileStorageService.download(toFileInfo(platform, basePath, storageKey)).bytes();
	}

	/** 删除文件（按元数据行记录的平台坐标重建 FileInfo） */
	public boolean delete(String platform, String basePath, String storageKey) {
		FileInfo info = toFileInfo(platform, basePath, storageKey);
		return fileStorageService.delete(info) || !fileStorageService.exists(info);
	}

	/** 由存储坐标 + 完整对象键重建 FileInfo（path/filename 段由键纯推导）。
	 *  url 一并回填（对象键口径）：delete 链路按 url 级联销登记，recorder 据此识别内部对象静默跳过 */
	private FileInfo toFileInfo(String platform, String basePath, String storageKey) {
		String bp = basePath == null ? "" : basePath;
		String path = storageKey.substring(bp.length(), storageKey.lastIndexOf('/') + 1);
		String filename = storageKey.substring(storageKey.lastIndexOf('/') + 1);
		FileInfo info = new FileInfo();
		info.setPlatform(platform);
		info.setBasePath(bp);
		info.setPath(path);
		info.setFilename(filename);
		info.setUrl(storageKey);
		return info;
	}
}
