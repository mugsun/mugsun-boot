package com.mugsun.boot.feedback;

import com.mugsun.boot.common.web.PageBounds;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.annotation.SaCheckPermission;
import com.mugsun.boot.common.repeat.RepeatSubmit;
import com.mugsun.boot.feedback.entity.SysChangelog;
import com.mugsun.boot.feedback.mapper.SysChangelogMapper;
import com.mugsun.boot.security.RichTextSanitizer;
import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Set;

/**
 * 版本更新记录：管理员维护，首页展示最近更新。
 */
@RestController
@RequestMapping("/system/changelog")
@SaCheckLogin
public class ChangelogController {

	private static final Set<String> TYPES = Set.of("feature", "optimize", "fix");

	private final SysChangelogMapper changelogMapper;

	public ChangelogController(SysChangelogMapper changelogMapper) {
		this.changelogMapper = changelogMapper;
	}

	/** 首页更新日志卡：最近若干条（不返 content 大字段） */
	@GetMapping("/recent")
	public R<List<SysChangelog>> recent(@RequestParam(defaultValue = "5") int limit) {
		int size = Math.min(Math.max(limit, 1), 20);
		return R.data(changelogMapper.selectListByQuery(QueryWrapper.create()
			.select("id", "version", "change_type", "title", "publish_time")
			.orderBy("publish_time", false).orderBy("sort", false).orderBy("id", false)
			.limit(size)));
	}

	@GetMapping("/page")
	@SaCheckPermission("sys:changelog:manage")
	public R<Page<SysChangelog>> page(@RequestParam(defaultValue = "1") long pageNum,
									  @RequestParam(defaultValue = "10") long pageSize,
									  @RequestParam(required = false) String changeType,
									  @RequestParam(required = false) String name) {
		QueryWrapper query = QueryWrapper.create().orderBy("publish_time", false).orderBy("id", false);
		if (changeType != null && !changeType.isBlank()) {
			String value = changeType.trim();
			if (!TYPES.contains(value)) {
				throw new ServiceException("类型请选择新增、优化或修复");
			}
			query.eq("change_type", value);
		}
		if (name != null && !name.isBlank()) {
			query.like("title", PageBounds.escapeLike(name.trim()));
		}
		return R.data(changelogMapper.paginate(PageBounds.num(pageNum), PageBounds.size(pageSize), query));
	}

	@GetMapping("/detail")
	@SaCheckPermission("sys:changelog:manage")
	public R<SysChangelog> detail(@RequestParam(required = false) Long id) {
		if (id == null) {
			throw new ServiceException("请从列表中选择一条更新记录后再查看");
		}
		SysChangelog row = changelogMapper.selectOneById(id);
		if (row == null) {
			throw new ServiceException("更新记录不存在，请刷新列表后重试");
		}
		return R.data(row);
	}

	@PostMapping("/submit")
	@SaCheckPermission("sys:changelog:manage")
	@RepeatSubmit
	public R<Void> submit(@RequestBody SysChangelog changelog) {
		if (changelog == null) {
			throw new ServiceException("请填写版本号");
		}
		boolean creating = changelog.getId() == null;
		normalize(changelog);
		if (creating) {
			SysChangelog row = new SysChangelog();
			row.setVersion(changelog.getVersion());
			row.setChangeType(changelog.getChangeType());
			row.setTitle(changelog.getTitle());
			row.setContent(changelog.getContent());
			row.setSort(changelog.getSort());
			row.setPublishTime(changelog.getPublishTime() == null ? java.time.LocalDateTime.now() : changelog.getPublishTime());
			row.sanitizeForInsert();
			changelogMapper.insert(row);
			return R.success("已保存。列表和首页更新日志里都能看到这条记录");
		}
		SysChangelog before = changelogMapper.selectOneById(changelog.getId());
		if (before == null) {
			throw new ServiceException("更新记录不存在，请刷新列表后重试");
		}
		before.setVersion(changelog.getVersion());
		before.setChangeType(changelog.getChangeType());
		before.setTitle(changelog.getTitle());
		before.setContent(changelog.getContent());
		before.setSort(changelog.getSort());
		if (changelog.getPublishTime() != null) {
			before.setPublishTime(changelog.getPublishTime());
		}
		before.sanitizeForUpdate();
		changelogMapper.update(before);
		return R.success("已保存。列表和首页更新日志里都能看到这条记录");
	}

	@PostMapping("/remove")
	@SaCheckPermission("sys:changelog:manage")
	@RepeatSubmit
	@Transactional(rollbackFor = Exception.class)
	public R<Void> remove(@RequestBody List<Long> ids) {
		if (ids == null || ids.isEmpty()) {
			throw new ServiceException("请先选择要删除的更新记录");
		}
		PageBounds.requireBatchLimit(ids);
		if (ids.stream().anyMatch(id -> id == null)) {
			throw new ServiceException("所选记录不存在，请刷新列表后重试");
		}
		List<Long> distinct = ids.stream().distinct().toList();
		List<SysChangelog> rows = changelogMapper.selectListByIds(distinct);
		if (rows.size() != distinct.size()) {
			throw new ServiceException("所选记录不存在或已被删除，请刷新列表后重试");
		}
		changelogMapper.deleteBatchByIds(distinct);
		return R.success(I18n.get("已删除 {0} 条记录。列表和首页都不会再出现", rows.size()));
	}

	private void normalize(SysChangelog changelog) {
		String version = changelog.getVersion() == null ? "" : changelog.getVersion().trim();
		if (version.isEmpty()) {
			throw new ServiceException("请填写版本号");
		}
		if (!version.matches("^v?\\d{1,4}(\\.\\d{1,4}){0,3}$")) {
			throw new ServiceException("版本号请写成 v1.2.0 这种形式");
		}
		changelog.setVersion(version);
		String changeType = changelog.getChangeType() == null ? "" : changelog.getChangeType().trim();
		if (!TYPES.contains(changeType)) {
			throw new ServiceException("类型请选择新增、优化或修复");
		}
		changelog.setChangeType(changeType);
		String title = changelog.getTitle() == null ? "" : changelog.getTitle().trim();
		if (title.isEmpty()) {
			throw new ServiceException("请填写标题");
		}
		if (title.length() > 255) {
			throw new ServiceException("标题请控制在 255 个字以内");
		}
		changelog.setTitle(title);
		String content = changelog.getContent() == null ? "" : changelog.getContent().trim();
		if (content.length() > 20000) {
			throw new ServiceException("内容请控制在 20000 个字以内");
		}
		content = RichTextSanitizer.sanitize(content);
		// 清空写空串而不是 null：mapper.update 跳过 null 列，写 null 会提示成功但正文清空不回去
		changelog.setContent(content);
		Integer sort = changelog.getSort();
		if (sort == null) {
			changelog.setSort(0);
		} else if (sort < 0 || sort > 9999) {
			throw new ServiceException("排序请填写 0 到 9999 的整数");
		}
	}
}
