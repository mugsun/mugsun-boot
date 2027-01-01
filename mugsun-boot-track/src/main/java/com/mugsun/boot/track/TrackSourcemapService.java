package com.mugsun.boot.track;

import com.mugsun.boot.common.constant.TenantConstants;
import com.mugsun.boot.common.constant.TrackConstants;
import com.mugsun.boot.track.entity.TrackApp;
import com.mugsun.boot.track.entity.TrackSourcemap;
import com.mugsun.boot.track.mapper.TrackAppMapper;
import com.mugsun.boot.track.mapper.TrackSourcemapMapper;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import org.dromara.x.file.storage.core.FileInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.mugsun.boot.common.web.PageBounds;

/**
 * sourcemap 管理服务（track_sourcemap 读写唯一出口，G101）：类级 {@link TrackDS} 路由埋点独立库，
 * Flex 租户行级插件对本表自动拼 tenant_id 条件（跨租户操作命中「不存在」），与 TrackAdminService 同语义。
 * <p><b>纪律</b>：本类严禁调用 Sa-Token 权限校验/业务库 DAO（@TrackDS 范围内一切 DB 访问都落埋点库），
 * 权限校验由控制器在进入本类前完成；上传操作人 id 由控制器解析后传入。
 * <p><b>上传校验链</b>：.map 后缀 → ≤{@value TrackConstants#SOURCEMAP_MAX_BYTES} 字节 → 合法 JSON 且含
 * mappings 字段 → 应用归属本租户 → 落私有存储 → upsert 元数据（同 app_key+release+filename 重传覆盖）。
 */
@Service
@TrackDS
public class TrackSourcemapService {

	private static final Logger log = LoggerFactory.getLogger(TrackSourcemapService.class);

	private final TrackSourcemapMapper sourcemapMapper;
	private final TrackAppMapper appMapper;
	private final TrackSourcemapStorage storage;
	private final TrackSourcemapJournal journal;

	public TrackSourcemapService(TrackSourcemapMapper sourcemapMapper, TrackAppMapper appMapper,
								 TrackSourcemapStorage storage, TrackSourcemapJournal journal) {
		this.sourcemapMapper = sourcemapMapper;
		this.appMapper = appMapper;
		this.storage = storage;
		this.journal = journal;
	}

	/**
	 * 上传 sourcemap：校验链全过后写对象存储并 upsert 元数据行，返回投影（不下发存储坐标）。
	 * operatorId 为上传操作人（控制器解析登录 id 传入，落 create_by 审计）。
	 */
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	public Map<String, Object> upload(MultipartFile file, String appKey, String release, Long operatorId) {
		if (appKey == null || appKey.isBlank()) {
			throw new ServiceException("请先选择要上传符号表的应用");
		}
		String key = appKey.trim();
		if (key.length() > TrackConstants.APP_KEY_MAX_LEN || !TrackConstants.REPLAY_PATH_SAFE.matcher(key).matches()) {
			throw new ServiceException("应用标识无效。请从应用列表里重新选择");
		}
		if (release == null || release.isBlank()) {
			throw new ServiceException("请填写 Release。发布这个版本时用的就是这个名字");
		}
		String rel = release.trim();
		if (rel.equals(".") || rel.equals("..") || rel.length() > TrackConstants.SOURCEMAP_RELEASE_MAX_LEN
			|| !TrackConstants.SOURCEMAP_PATH_SAFE.matcher(rel).matches()) {
			throw new ServiceException("Release 只能用字母、数字、点、横线和下划线，最长 128 位");
		}
		// 应用归属校验（租户插件自动隔离；他租户/不存在应用一律「不存在」）
		TrackApp app = appMapper.selectOneByQuery(QueryWrapper.create().eq("app_key", key));
		if (app == null) {
			throw new ServiceException("应用不存在，请刷新应用列表后重试");
		}
		String filename = requireMapFilename(file);
		if (file.getSize() > TrackConstants.SOURCEMAP_MAX_BYTES) {
			throw new ServiceException("文件超过 20MB。请换一份更小的符号表");
		}
		try (var upload = TrackSourcemapUpload.read(file)) {
			return publish(upload, app, key, rel, filename, operatorId);
		}
	}

	private Map<String, Object> publish(TrackSourcemapUpload upload, TrackApp app, String key, String rel,
									   String filename, Long operatorId) {
		TrackSourcemap previous = sourcemapMapper.selectOneByQuery(QueryWrapper.create()
			.eq("app_key", key).eq("app_release", rel).eq("filename", filename));
		TrackSourcemap row = new TrackSourcemap();
		row.setAppKey(key);
		row.setAppRelease(rel);
		row.setFilename(filename);
		row.setSizeBytes(upload.size());
		row.setContentSha256(upload.digest());
		row.setCreateBy(operatorId);
		// 超管查看全部时也按应用归属写入。
		row.setTenantId(app.getTenantId() == null || app.getTenantId().isBlank()
			? TenantConstants.DEFAULT_TENANT_ID : app.getTenantId());
		FileInfo info = storage.plan(key, rel);
		row.setStorageKey(TrackSourcemapStorage.fullKey(info.getBasePath(), info.getPath(), info.getFilename()));
		row.setStoragePlatform(info.getPlatform());
		row.setStorageBasePath(info.getBasePath() == null ? "" : info.getBasePath());
		var pending = journal.reserve(row);
		try {
			storage.save(info, filename, upload.path());
		} catch (RuntimeException ex) {
			journal.uploadFailed(pending);
			throw ex;
		}
		try {
			journal.commit(pending, previous, () -> {
				int changed;
				if (previous == null) {
					row.sanitizeForInsert();
					changed = sourcemapMapper.insertSelective(row);
				} else {
					row.setId(previous.getId());
					row.setTenantId(previous.getTenantId());
					row.sanitizeForUpdate();
					// 仅替换本次读到的版本。并发重传或删除先提交时，不能覆盖赢家的坐标。
					changed = sourcemapMapper.updateByQuery(row, currentVersion(previous));
				}
				if (changed != 1) {
					throw new ServiceException("符号表保存失败，请刷新后重试");
				}
			});
		} catch (RuntimeException ex) {
			journal.collect(pending.id(), false);
			throw ex;
		}
		return project(row);
	}

	private QueryWrapper currentVersion(TrackSourcemap row) {
		return QueryWrapper.create().eq("id", row.getId()).eq("storage_key", row.getStorageKey());
	}

	/** 分页：appKey 必填、appRelease 精确可选；投影剔除存储坐标（内部实现细节不下发） */
	public Page<Map<String, Object>> page(String appKey, String appRelease, long pageNum, long pageSize) {
		QueryWrapper query = QueryWrapper.create().eq("app_key", requireAppKey(appKey)).orderBy("id", false);
		if (appRelease != null && !appRelease.isBlank()) {
			query.eq("app_release", appRelease.trim());
		}
		Page<TrackSourcemap> page = sourcemapMapper.paginate(PageBounds.num(pageNum), PageBounds.size(pageSize, TrackConstants.QUERY_PAGE_SIZE_MAX), query);
		List<Map<String, Object>> records = new ArrayList<>(page.getRecords().size());
		for (TrackSourcemap row : page.getRecords()) {
			records.add(project(row));
		}
		return new Page<>(records, page.getPageNumber(), page.getPageSize(), page.getTotalRow());
	}

	/** 先逻辑删行，提交后按原存储坐标回收对象。 */
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	public TrackSourcemap remove(long id) {
		TrackSourcemap row = requireRow(id);
		journal.commit(null, row, () -> {
			if (sourcemapMapper.deleteByQuery(currentVersion(row)) != 1) {
				throw new ServiceException("符号表不存在，请刷新列表后重试");
			}
		});
		return row;
	}

	/** 读取 .map 原文（raw 端点用；存储侧异常一律说明文件不存在或存储已下线，不暴露存储内部错误形态） */
	public byte[] raw(long id) {
		TrackSourcemap row = requireRow(id);
		try {
			return storage.load(row.getStoragePlatform(), row.getStorageBasePath(), row.getStorageKey());
		} catch (Exception e) {
			log.warn("sourcemap 读取失败 id={} key={}：{}", id, row.getStorageKey(), e.getMessage());
			throw new ServiceException("这个符号表的文件不存在，或存储已经下线。请重新上传这个版本的符号表后再还原");
		}
	}

	// ==================== 内部工具 ====================

	/** 按 id 取行（租户插件自动隔离；跨租户/已删 → 「不存在」） */
	private TrackSourcemap requireRow(long id) {
		TrackSourcemap row = sourcemapMapper.selectOneByQuery(QueryWrapper.create().where("id = ?", id));
		if (row == null) {
			throw new ServiceException("符号表不存在，请刷新列表后重试");
		}
		return row;
	}

	/** 行 → 下发投影（无 storage_key/平台坐标——绝对路径不下发，读取一律走 raw 端点按 id 授权） */
	private Map<String, Object> project(TrackSourcemap row) {
		Map<String, Object> item = new LinkedHashMap<>();
		item.put("id", row.getId());
		item.put("appKey", row.getAppKey());
		item.put("appRelease", row.getAppRelease());
		item.put("filename", row.getFilename());
		item.put("sizeBytes", row.getSizeBytes());
		item.put("tenantId", row.getTenantId());
		item.put("createBy", row.getCreateBy());
		item.put("createTime", row.getCreateTime());
		item.put("updateTime", row.getUpdateTime());
		return item;
	}

	private String requireAppKey(String appKey) {
		if (appKey == null || appKey.isBlank()) {
			throw new ServiceException("请先选择应用。符号表是按应用分开的");
		}
		String key = appKey.trim();
		if (key.isEmpty() || key.length() > TrackConstants.APP_KEY_MAX_LEN) {
			throw new ServiceException("应用标识无效。请从应用列表里重新选择");
		}
		// 全局是否存在（不看租户）：完全没有这个应用才说明「不存在」。
		// 别的租户有同名应用时仍返回标识，分页由租户插件滤成空列表，避免把「看不见」说成「应用没有」。
		long found = com.mugsun.boot.tenant.TenantContext.ignore(() ->
			appMapper.selectCountByQuery(QueryWrapper.create().eq("app_key", key)));
		if (found == 0) {
			throw new ServiceException("应用不存在，请刷新应用列表后重试");
		}
		return key;
	}

	/** 文件名校验：.map 后缀（大小写不敏感）、剥离路径段、对象键安全字符、≤{@value TrackConstants#SOURCEMAP_FILENAME_MAX_LEN} */
	private String requireMapFilename(MultipartFile file) {
		if (file == null || file.isEmpty()) {
			throw new ServiceException("请先选择要上传的 .map 文件");
		}
		String name = file.getOriginalFilename();
		if (name == null || name.isBlank()) {
			throw new ServiceException("请先选择要上传的 .map 文件");
		}
		// 老浏览器会上送全路径：剥离目录段只留文件名
		String base = name.replace('\\', '/');
		base = base.substring(base.lastIndexOf('/') + 1);
		if (base.length() > TrackConstants.SOURCEMAP_FILENAME_MAX_LEN
			|| !base.toLowerCase().endsWith(TrackConstants.SOURCEMAP_SUFFIX)
			|| !TrackConstants.SOURCEMAP_PATH_SAFE.matcher(base).matches()) {
			throw new ServiceException("请上传 .map 文件。文件名只能用字母、数字、点、横线和下划线，最长 255 位");
		}
		return base;
	}
}
