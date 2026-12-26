package com.mugsun.boot.help;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.annotation.SaCheckPermission;
import com.mugsun.boot.common.repeat.RepeatSubmit;
import com.mugsun.boot.help.entity.HelpCatalog;
import com.mugsun.boot.help.entity.HelpDoc;
import com.mugsun.boot.help.entity.HelpPageBinding;
import com.mugsun.boot.help.mapper.HelpCatalogMapper;
import com.mugsun.boot.help.mapper.HelpDocMapper;
import com.mugsun.boot.help.mapper.HelpPageBindingMapper;
import com.mugsun.boot.security.RichTextSanitizer;
import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.exception.ServiceException;
import com.mugsun.core.tool.tree.TreeUtil;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import com.mybatisflex.core.row.Db;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;
import com.mugsun.boot.common.web.PageBounds;

/**
 * 在线帮助文档：目录树 + 文档(富文本) + 页面绑定 + 前台按路由查阅与浏览量统计。
 */
@RestController
@RequestMapping("/system/help")
@SaCheckLogin
public class HelpController {

	private static final int NAME_LIMIT = 64;
	private static final int TITLE_LIMIT = 255;
	private static final int CONTENT_LIMIT = 20000;
	private static final int ROUTE_LIMIT = 255;
	private static final int SORT_LIMIT = 9999;

	private final HelpCatalogMapper catalogMapper;
	private final HelpDocMapper docMapper;
	private final HelpPageBindingMapper bindingMapper;

	public HelpController(HelpCatalogMapper catalogMapper, HelpDocMapper docMapper,
						  HelpPageBindingMapper bindingMapper) {
		this.catalogMapper = catalogMapper;
		this.docMapper = docMapper;
		this.bindingMapper = bindingMapper;
	}

	@GetMapping("/catalog/tree")
	public R<List<HelpCatalog>> catalogTree() {
		List<HelpCatalog> all = catalogMapper.selectListByQuery(QueryWrapper.create().orderBy("sort", true));
		return R.data(TreeUtil.build(all, 0L));
	}

	@PostMapping("/catalog/submit")
	@SaCheckPermission("sys:help:manage")
	@RepeatSubmit
	public R<Void> catalogSubmit(@RequestBody HelpCatalog catalog) {
		if (catalog == null) {
			throw new ServiceException("请填写目录名称");
		}
		String name = catalog.getName() == null ? "" : catalog.getName().trim();
		if (name.isEmpty()) {
			throw new ServiceException("请填写目录名称");
		}
		if (name.length() > NAME_LIMIT) {
			throw new ServiceException("目录名称请控制在 64 个字以内");
		}
		int sort = normalizeSort(catalog.getSort());
		long parentId = catalog.getParentId() == null ? 0L : catalog.getParentId();
		if (parentId != 0L && catalogMapper.selectOneById(parentId) == null) {
			throw new ServiceException("上级目录不存在。请刷新目录树后再保存");
		}
		HelpCatalog existing = null;
		if (catalog.getId() != null) {
			existing = catalogMapper.selectOneById(catalog.getId());
			if (existing == null) {
				throw new ServiceException("目录不存在，请刷新目录树后重试");
			}
			assertNotMovingUnderSelf(catalog.getId(), parentId);
		}
		QueryWrapper sameName = QueryWrapper.create().eq("parent_id", parentId).eq("name", name);
		if (catalog.getId() != null) {
			sameName.ne("id", catalog.getId());
		}
		if (catalogMapper.selectCountByQuery(sameName) > 0) {
			throw new ServiceException(I18n.get("同级目录下已存在名为「{0}」的目录，请更换名称或编辑已有记录", name));
		}
		if (existing == null) {
			HelpCatalog row = new HelpCatalog();
			row.setName(name);
			row.setSort(sort);
			row.setParentId(parentId);
			row.sanitizeForInsert();
			catalogMapper.insertSelective(row);
			return R.success("已新增目录。左侧目录树里可以看到");
		}
		existing.setName(name);
		existing.setSort(sort);
		existing.setParentId(parentId);
		existing.sanitizeForUpdate();
		catalogMapper.update(existing);
		return R.success("已保存。左侧目录树会显示新的名称");
	}

	@PostMapping("/catalog/remove/{id}")
	@SaCheckPermission("sys:help:manage")
	@RepeatSubmit
	public R<Void> catalogRemove(@PathVariable Long id) {
		HelpCatalog existing = catalogMapper.selectOneById(id);
		if (existing == null) {
			throw new ServiceException("目录不存在，请刷新目录树后重试");
		}
		if (catalogMapper.selectCountByQuery(QueryWrapper.create().eq("parent_id", id)) > 0
			|| docMapper.selectCountByQuery(QueryWrapper.create().eq("catalog_id", id)) > 0) {
			throw new ServiceException("该目录下仍存在子目录或文档，请先清理后再删除");
		}
		catalogMapper.deleteById(id);
		return R.success(I18n.get("已删除目录「{0}」。左侧不会再出现", existing.getName()));
	}

	/** 文档分页：列表不返 content 大字段 */
	@GetMapping("/doc/page")
	public R<Page<HelpDoc>> docPage(@RequestParam(defaultValue = "1") long pageNum,
									@RequestParam(defaultValue = "10") long pageSize,
									@RequestParam(required = false) Long catalogId,
									@RequestParam(required = false) String title) {
		if (pageNum < 1 || pageSize < 1 || pageSize > 100) {
			throw new ServiceException("页码从 1 开始，每页最多 100 条");
		}
		QueryWrapper query = QueryWrapper.create()
			.select("id", "catalog_id", "title", "view_count", "sort", "create_time", "update_time")
			.orderBy("sort", true).orderBy("id", false);
		if (catalogId != null) {
			query.eq("catalog_id", catalogId);
		}
		if (title != null && !title.isBlank()) {
			query.like("title", PageBounds.escapeLike(title.trim()));
		}
		return R.data(docMapper.paginate(PageBounds.num(pageNum), PageBounds.size(pageSize), query));
	}

	@GetMapping("/doc/detail")
	public R<HelpDoc> docDetail(@RequestParam Long id) {
		HelpDoc doc = docMapper.selectOneById(id);
		if (doc == null) {
			throw new ServiceException("文档不存在，请刷新列表后重试");
		}
		return R.data(doc);
	}

	@PostMapping("/doc/submit")
	@SaCheckPermission("sys:help:manage")
	@RepeatSubmit
	public R<Void> docSubmit(@RequestBody HelpDoc doc) {
		if (doc == null) {
			throw new ServiceException("请填写文档标题");
		}
		String title = doc.getTitle() == null ? "" : doc.getTitle().trim();
		if (title.isEmpty()) {
			throw new ServiceException("请填写文档标题");
		}
		if (title.length() > TITLE_LIMIT) {
			throw new ServiceException("文档标题请控制在 255 个字以内");
		}
		String content = doc.getContent() == null ? "" : doc.getContent();
		if (content.length() > CONTENT_LIMIT) {
			throw new ServiceException("文档内容请控制在 20000 个字以内");
		}
		int sort = normalizeSort(doc.getSort());
		if (doc.getCatalogId() == null || catalogMapper.selectOneById(doc.getCatalogId()) == null) {
			throw new ServiceException("所选目录不存在或已被删除，请刷新目录树后重新选择并保存");
		}
		String safeContent = RichTextSanitizer.sanitize(content);
		if (doc.getId() == null) {
			HelpDoc row = new HelpDoc();
			row.setCatalogId(doc.getCatalogId());
			row.setTitle(title);
			row.setContent(safeContent);
			row.setSort(sort);
			row.setViewCount(0L);
			row.sanitizeForInsert();
			docMapper.insertSelective(row);
			return R.success("已新增文档。在左侧选中的目录下可以打开");
		}
		HelpDoc existing = docMapper.selectOneById(doc.getId());
		if (existing == null) {
			throw new ServiceException("文档不存在，请刷新列表后重试");
		}
		existing.setCatalogId(doc.getCatalogId());
		existing.setTitle(title);
		existing.setContent(safeContent);
		existing.setSort(sort);
		existing.sanitizeForUpdate();
		docMapper.update(existing);
		return R.success("已保存。打开这篇文档能看到新的标题和内容");
	}

	@PostMapping("/doc/remove")
	@SaCheckPermission("sys:help:manage")
	@RepeatSubmit
	@Transactional(rollbackFor = Exception.class)
	public R<Void> docRemove(@RequestBody List<Long> ids) {
		if (ids == null || ids.isEmpty()) {
			throw new ServiceException("请先选择要删除的文档");
		}
		PageBounds.requireBatchLimit(ids);
		List<Long> distinct = new ArrayList<>();
		for (Long id : ids) {
			if (id == null) {
				throw new ServiceException("所选文档不存在，请刷新列表后重试");
			}
			if (!distinct.contains(id)) {
				distinct.add(id);
			}
		}
		List<HelpDoc> existing = docMapper.selectListByIds(distinct);
		if (existing.size() != distinct.size()) {
			throw new ServiceException("所选文档不存在或已被删除，请刷新列表后重试");
		}
		docMapper.deleteBatchByIds(distinct);
		bindingMapper.deleteByQuery(QueryWrapper.create().in("doc_id", distinct));
		return R.success(I18n.get("已删除 {0} 篇文档。列表和已绑定的页面都不会再出现", distinct.size()));
	}

	@GetMapping("/binding/list")
	public R<List<HelpPageBinding>> bindingList(@RequestParam Long docId) {
		if (docMapper.selectOneById(docId) == null) {
			throw new ServiceException("这篇文档不存在。请刷新列表后再看绑定");
		}
		return R.data(bindingMapper.selectListByQuery(
			QueryWrapper.create().eq("doc_id", docId).orderBy("sort", true)));
	}

	@PostMapping("/binding/submit")
	@SaCheckPermission("sys:help:manage")
	@RepeatSubmit
	public R<Void> bindingSubmit(@RequestBody HelpPageBinding binding) {
		if (binding == null) {
			throw new ServiceException("请填写页面路由，例如 /system/user");
		}
		String route = normalizeRoute(binding.getRoutePath());
		if (binding.getDocId() == null || docMapper.selectOneById(binding.getDocId()) == null) {
			throw new ServiceException("这篇文档不存在。请刷新列表后再绑定");
		}
		int sort = normalizeSort(binding.getSort());
		QueryWrapper dup = QueryWrapper.create().eq("route_path", route).eq("doc_id", binding.getDocId());
		if (binding.getId() != null) {
			dup.ne("id", binding.getId());
		}
		if (bindingMapper.selectCountByQuery(dup) > 0) {
			throw new ServiceException("该页面已绑定当前文档，请更换路由或先解除原有绑定");
		}
		if (binding.getId() == null) {
			HelpPageBinding row = new HelpPageBinding();
			row.setDocId(binding.getDocId());
			row.setRoutePath(route);
			row.setSort(sort);
			row.sanitizeForInsert();
			bindingMapper.insertSelective(row);
			return R.success(I18n.get("已绑定。打开「{0}」时，帮助里能看到这篇文档", route));
		}
		HelpPageBinding existing = bindingMapper.selectOneById(binding.getId());
		if (existing == null) {
			throw new ServiceException("绑定不存在，请刷新列表后重试");
		}
		existing.setDocId(binding.getDocId());
		existing.setRoutePath(route);
		existing.setSort(sort);
		existing.sanitizeForUpdate();
		bindingMapper.update(existing);
		return R.success(I18n.get("已保存绑定。打开「{0}」时会按新的路由显示", route));
	}

	@PostMapping("/binding/remove/{id}")
	@SaCheckPermission("sys:help:manage")
	@RepeatSubmit
	public R<Void> bindingRemove(@PathVariable Long id) {
		HelpPageBinding existing = bindingMapper.selectOneById(id);
		if (existing == null) {
			throw new ServiceException("这条绑定不存在。请刷新后再解除");
		}
		bindingMapper.deleteById(id);
		return R.success(I18n.get("已解除「{0}」。这个页面的帮助里不会再出现这篇文档", existing.getRoutePath()));
	}

	@GetMapping("/page-docs")
	public R<List<HelpDoc>> pageDocs(@RequestParam String routePath) {
		String route = routePath == null ? "" : routePath.trim();
		if (route.isEmpty()) {
			throw new ServiceException("请带上页面路由后再查帮助，例如 /system/user");
		}
		List<HelpPageBinding> bindings = bindingMapper.selectListByQuery(
			QueryWrapper.create().eq("route_path", route).orderBy("sort", true));
		if (bindings.isEmpty()) {
			return R.data(List.of());
		}
		List<Long> docIds = bindings.stream().map(HelpPageBinding::getDocId).toList();
		Map<Long, HelpDoc> byId = docMapper
			.selectListByQuery(QueryWrapper.create().select("id", "title", "view_count").in("id", docIds))
			.stream().collect(Collectors.toMap(HelpDoc::getId, Function.identity()));
		List<HelpDoc> ordered = docIds.stream().map(byId::get).filter(Objects::nonNull).toList();
		return R.data(ordered);
	}

	@PostMapping("/view/{id}")
	public R<HelpDoc> view(@PathVariable Long id) {
		HelpDoc existing = docMapper.selectOneById(id);
		if (existing == null) {
			throw new ServiceException("这篇文档不存在。请回到目录重新打开");
		}
		Db.updateBySql("update help_doc set view_count = view_count + 1 where id = ? and is_deleted = 0", id);
		return R.data(docMapper.selectOneById(id));
	}

	private int normalizeSort(Integer sort) {
		if (sort == null) {
			return 0;
		}
		if (sort < 0 || sort > SORT_LIMIT) {
			throw new ServiceException("排序请填写 0 到 9999 的整数");
		}
		return sort;
	}

	private String normalizeRoute(String routePath) {
		String route = routePath == null ? "" : routePath.trim();
		if (route.isEmpty()) {
			throw new ServiceException("请填写页面路由，例如 /system/user");
		}
		if (!route.startsWith("/")) {
			throw new ServiceException("页面路由要以 / 开头，例如 /system/user");
		}
		if (route.length() > ROUTE_LIMIT) {
			throw new ServiceException("页面路由请控制在 255 个字符以内");
		}
		return route;
	}

	/** 不能把目录挂到自己或自己的下级下面，否则树会绕圈。 */
	private void assertNotMovingUnderSelf(Long id, long parentId) {
		long cursor = parentId;
		int guard = 0;
		while (cursor != 0L && guard++ < 32) {
			if (cursor == id) {
				throw new ServiceException("不能将目录移动至自身或其子目录下，请重新选择上级目录");
			}
			HelpCatalog parent = catalogMapper.selectOneById(cursor);
			if (parent == null || parent.getParentId() == null) {
				return;
			}
			cursor = parent.getParentId();
		}
	}
}
