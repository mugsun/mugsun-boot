package com.mugsun.boot.track;

import com.mugsun.boot.common.constant.OssConstants;
import com.mugsun.boot.common.constant.TrackConstants;
import org.dromara.x.file.storage.core.FileInfo;
import org.dromara.x.file.storage.core.FileStorageService;
import org.dromara.x.file.storage.spring.SpringFileStorageProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

/**
 * 回放块对象存储通道（x-file-storage，私有桶语义照附件域 G41/G89 先例）：
 * 本体绝不进数据库事实表，gzip 字节原样落默认存储平台。
 * <p><b>对象键</b>：新写入分片使用不可变随机后缀 {@code replay/{app_key}/{yyyyMM}/{session_id}/[segmentId/]{seq}-{uuid12}.gz}，
 * 避免重试与延迟上传互相覆写；历史未登记存量块沿用 {@code {seq}.gz} 推导读取与清理。
 * 分片登记表保留每块的实际坐标，跨月也按原路径读取和清理。
 * <p><b>登记纪律</b>：上传 attr 带 {@link OssConstants#ATTR_INTERNAL_OBJECT} 内部对象标记，
 * AttachFileRecorder 据此跳过 sys_attach 登记（回放块非附件，元数据自管于 track_replay）。
 * <p><b>平台坐标</b>：写入记录 platform + basePath 到元数据行，读取/删除按原坐标重建 FileInfo——
 * 默认平台配置日后切换不影响存量回放寻址。
 */
@Component
public class TrackReplayStorage {

	private static final Logger log = LoggerFactory.getLogger(TrackReplayStorage.class);

	/** 对象键月份段格式（UTC） */
	private static final DateTimeFormatter MONTH_FORMAT = DateTimeFormatter.ofPattern(TrackConstants.REPLAY_PATH_MONTH_PATTERN);

	private final FileStorageService fileStorageService;

	private final SpringFileStorageProperties properties;

	public TrackReplayStorage(FileStorageService fileStorageService, SpringFileStorageProperties properties) {
		this.properties = properties;
		this.fileStorageService = fileStorageService;
	}

	/** 块对象路径（x-file-storage path 段，不含 basePath；尾带 /） */
	public static String blockPath(String appKey, long receivedAtMs, String sessionId) {
		String month = MONTH_FORMAT.format(Instant.ofEpochMilli(receivedAtMs).atOffset(ZoneOffset.UTC));
		return TrackConstants.REPLAY_PATH_PREFIX + appKey + "/" + month + "/" + sessionId + "/";
	}

	static String blockPath(TrackReplayBlock block) {
		String directory = blockPath(block.getAppKey(), block.getReceivedAtMs(), block.getSessionId());
		return block.getSegmentId().isEmpty() ? directory : directory + block.getSegmentId() + "/";
	}

	/** 历史块文件名（{seq}.gz） */
	public static String blockFilename(int seq) {
		return seq + TrackConstants.REPLAY_BLOCK_SUFFIX;
	}

	/** 不可变分片文件名（{seq}-{token}.gz）：预留时绑定一次性随机后缀，防并发或延迟上传互相覆写 */
	public static String blockFilename(int seq, String token) {
		return seq + "-" + token + TrackConstants.REPLAY_BLOCK_SUFFIX;
	}

	/** 完整对象键（含 basePath 前缀）：{@code basePath + path + filename}，与 FileInfo 落库口径一致 */
	public static String fullKey(String basePath, String path, int seq) {
		return (basePath == null ? "" : basePath) + path + blockFilename(seq);
	}

	/** 由首块键推导任意块完整对象键（历史未登记块专用：同会话同目录，仅替换文件名） */
	public static String deriveKey(String firstBlockKey, int seq) {
		return firstBlockKey.substring(0, firstBlockKey.lastIndexOf('/') + 1) + blockFilename(seq);
	}

	/** FileStorage 接口没有统一的根路径方法。优先使用本地配置，其他适配器读取公开的 basePath 属性。 */
	private String basePath(String platform) {
		for (var config : properties.getLocalPlus()) {
			if (platform.equals(config.getPlatform())) {
				return java.util.Objects.toString(config.getBasePath(), "");
			}
		}
		var adapter = org.springframework.beans.PropertyAccessorFactory.forBeanPropertyAccess(
			fileStorageService.getFileStorage(platform));
		if (!adapter.isReadableProperty("basePath")) {
			throw new IllegalStateException("存储平台未提供可预留的回放根路径");
		}
		return java.util.Objects.toString(adapter.getPropertyValue("basePath"), "");
	}

	/** 先确定带不可变随机后缀的完整对象坐标，预留提交后才在事务外上传。 */
	FileInfo plan(TrackReplayBlock block) {
		String platform = fileStorageService.getDefaultPlatform();
		String base = basePath(platform);
		String token = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
		String key = (base == null ? "" : base) + blockPath(block) + blockFilename(block.getSeq(), token);
		return toFileInfo(platform, base, key);
	}

	/** 重试复用预留的平台、原月份与不可变文件名，平台根目录变化时禁止写到未登记的位置。 */
	void save(TrackReplayBlock block, FileInfo planned) {
		String base = basePath(planned.getPlatform());
		if (!planned.getBasePath().equals(base)) {
			throw new IllegalStateException("回放预留对象根目录已变化");
		}
		FileInfo stored = fileStorageService.of(block.getGzBytes())
			.setPlatform(planned.getPlatform())
			.setPath(planned.getPath())
			.setOriginalFilename(planned.getFilename())
			.setSaveFilename(planned.getFilename())
			.setContentType(TrackConstants.REPLAY_BLOCK_CONTENT_TYPE)
			.putAttr(OssConstants.ATTR_INTERNAL_OBJECT, OssConstants.INTERNAL_OBJECT_TRACK_REPLAY)
			.upload();
		if (stored == null || !planned.getBasePath().equals(java.util.Objects.toString(stored.getBasePath(), ""))
			|| !planned.getPlatform().equals(stored.getPlatform())
			|| !planned.getFilename().equals(stored.getFilename()) || !planned.getPath().equals(stored.getPath())) {
			throw new IllegalStateException("回放上传回执与预留坐标不符");
		}
	}

	/** 按分片表登记的精确对象键读取块字节 */
	public byte[] load(String platform, String basePath, String exactKey) {
		return fileStorageService.download(toFileInfo(platform, basePath, exactKey)).bytes();
	}

	/** 历史未登记块按首块目录与 seq 推导读取 */
	public byte[] load(String platform, String basePath, String firstBlockKey, int seq) {
		return fileStorageService.download(toFileInfo(platform, basePath, firstBlockKey, seq)).bytes();
	}

	/** 按分片表登记的精确对象键删除；仅明确不存在才视为已删除 */
	public boolean deleteBlock(String platform, String basePath, String exactKey) {
		return deleteFile(toFileInfo(platform, basePath, exactKey));
	}

	/** 历史未登记块按首块目录与 seq 推导删除；仅明确不存在才视为已删除 */
	public boolean deleteBlock(String platform, String basePath, String key, int seq) {
		return deleteFile(toFileInfo(platform, basePath, key, seq));
	}

	private boolean deleteFile(FileInfo file) {
		try {
			return fileStorageService.delete(file) || !fileStorageService.exists(file);
		} catch (Exception e) {
			for (Throwable cause = e; cause != null; cause = cause.getCause()) {
				if (cause instanceof java.nio.file.NoSuchFileException) {
					return true;
				}
			}
			log.warn("回放块删除失败，保留登记：{}", e.getClass().getSimpleName());
			return false;
		}
	}

	/** 由存储坐标 + 完整对象键精确重建 FileInfo（保留实际不可变文件名） */
	static FileInfo toFileInfo(String platform, String basePath, String exactKey) {
		String bp = basePath == null ? "" : basePath;
		int slash = exactKey.lastIndexOf('/');
		String path = exactKey.substring(bp.length(), slash + 1);
		String filename = exactKey.substring(slash + 1);
		FileInfo info = new FileInfo();
		info.setPlatform(platform);
		info.setBasePath(bp);
		info.setPath(path);
		info.setFilename(filename);
		info.setUrl(bp + path + filename);
		return info;
	}

	/** 历史未登记块：由存储坐标 + 首块键推导任意 seq 的 FileInfo */
	static FileInfo toFileInfo(String platform, String basePath, String firstBlockKey, int seq) {
		String bp = basePath == null ? "" : basePath;
		String path = firstBlockKey.substring(bp.length(), firstBlockKey.lastIndexOf('/') + 1);
		FileInfo info = new FileInfo();
		info.setPlatform(platform);
		info.setBasePath(bp);
		info.setPath(path);
		info.setFilename(blockFilename(seq));
		info.setUrl(bp + path + blockFilename(seq));
		return info;
	}
}
