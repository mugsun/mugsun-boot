package com.mugsun.boot.system.controller;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.annotation.SaMode;
import com.mugsun.boot.common.repeat.RepeatSubmit;
import com.mugsun.core.datasource.ReadOnly;
import com.mugsun.boot.system.entity.SysRegion;
import com.mugsun.boot.system.excel.RegionExcel;
import com.mugsun.boot.system.mapper.SysRegionMapper;
import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.exception.ServiceException;
import com.mugsun.core.excel.ExcelUtil;
import com.mybatisflex.core.query.QueryWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import com.mugsun.boot.log.OperationLog;

/**
 * 行政区划：按父级编码懒加载树，支持查看、修改、导入导出和空模板。
 */
@RestController
@RequestMapping("/system/region")
@SaCheckLogin
public class SysRegionController {

	private static final Logger log = LoggerFactory.getLogger(SysRegionController.class);
	private static final int MAX_LEVEL = 5;

	private final SysRegionMapper regionMapper;

	public SysRegionController(SysRegionMapper regionMapper) {
		this.regionMapper = regionMapper;
	}

	/** 懒加载：取某父级下的直接子节点，标注 leaf 供前端判定是否可展开 */
	@SaCheckPermission(value = {"sys:region:save", "sys:region:remove", "sys:region:import", "sys:region:export"}, mode = SaMode.OR)
	@GetMapping("/lazy-tree")
	@ReadOnly
	public R<List<SysRegion>> lazyTree(@RequestParam(defaultValue = "0") String parentCode) {
		List<SysRegion> nodes = regionMapper.selectListByQuery(
			QueryWrapper.create().eq("parent_code", parentCode).orderBy("sort", true).orderBy("code", true));
		List<String> codes = nodes.stream().map(SysRegion::getCode).toList();
		Set<String> hasChildren = new HashSet<>();
		if (!codes.isEmpty()) {
			regionMapper.selectListByQuery(QueryWrapper.create().select("DISTINCT parent_code").in("parent_code", codes))
				.forEach(r -> hasChildren.add(r.getParentCode()));
		}
		nodes.forEach(n -> n.setLeaf(!hasChildren.contains(n.getCode())));
		return R.data(nodes);
	}

	@SaCheckPermission(value = {"sys:region:save", "sys:region:remove", "sys:region:import", "sys:region:export"}, mode = SaMode.OR)
	@GetMapping("/detail")
	public R<SysRegion> detail(@RequestParam(required = false) Long id) {
		if (id == null) {
			throw new ServiceException("请从列表里选择一条区划后再查看");
		}
		SysRegion region = regionMapper.selectOneById(id);
		if (region == null) {
			throw new ServiceException("区划不存在，或已被删除，请刷新列表后重试");
		}
		return R.data(region);
	}

	@SaCheckPermission("sys:region:save")
	@PostMapping("/submit")
	@RepeatSubmit(message = "请勿重复保存。请前往「列表」确认这级区划是否已经提交")
	public R<Void> submit(@RequestBody SysRegion region) {
		if (region == null) {
			throw new ServiceException("请填写区划名称和编码后再保存");
		}
		String name = requireName(region.getName());
		String code = requireCode(region.getCode());
		String parentCode = blankToRoot(region.getParentCode());
		int sort = requireSort(region.getSort());
		if (region.getId() == null) {
			if (findByCode(code) != null) {
				throw new ServiceException("区划编码已存在。请换一个编码，或在列表里编辑原来那条");
			}
			int level = levelForNew(parentCode, code);
			SysRegion row = new SysRegion();
			row.setName(name);
			row.setCode(code);
			row.setParentCode(parentCode);
			row.setRegionLevel(level);
			row.setSort(sort);
			regionMapper.insertSelective(row);
			return R.success("已保存。可以在列表里展开上级查看");
		}
		SysRegion exist = regionMapper.selectOneById(region.getId());
		if (exist == null) {
			throw new ServiceException("区划不存在，或已被删除，请刷新列表后重试");
		}
		if (!code.equals(exist.getCode())) {
			throw new ServiceException("区划编码不能修改。需要新编码时，请删除后重新新增");
		}
		if (!parentCode.equals(blankToRoot(exist.getParentCode()))) {
			throw new ServiceException("上级不能修改。请在正确的上级下新增，或先删除再重建");
		}
		exist.setName(name);
		exist.setSort(sort);
		regionMapper.update(exist);
		return R.success("已保存。列表里的名称已更新");
	}

	@SaCheckPermission("sys:region:remove")
	@PostMapping("/remove/{id}")
	@RepeatSubmit(message = "请勿重复删除。请刷新列表确认这级区划是否还在")
	public R<Void> remove(@PathVariable Long id) {
		if (id == null) {
			throw new ServiceException("请从列表里选择要删除的区划");
		}
		SysRegion region = regionMapper.selectOneById(id);
		if (region == null) {
			throw new ServiceException("区划不存在，或已被删除，请刷新列表后重试");
		}
		long childCount = regionMapper.selectCountByQuery(
			QueryWrapper.create().eq("parent_code", region.getCode()));
		if (childCount > 0) {
			throw new ServiceException("下面还有下级区划。请先删除下级，再删除这一级");
		}
		regionMapper.deleteById(id);
		return R.success("已删除。已从列表中移除");
	}

	/** 导出全部区划（带行数上限与流式分页写出，防大表 OOM 与公式注入） */
	@SaCheckPermission("sys:region:export")
	@OperationLog("导出行政区划")
	@GetMapping("/export")
	public void export(HttpServletResponse response) {
		long total = regionMapper.selectCountByQuery(QueryWrapper.create());
		if (total > SysUserController.MAX_EXPORT_ROWS) {
			throw new ServiceException(I18n.get("单次导出最多支持 {0} 条记录，当前匹配 {1} 条，请先缩小筛选条件后再导出",
				SysUserController.MAX_EXPORT_ROWS, total));
		}
		long batchSize = com.mugsun.boot.common.web.PageBounds.DEFAULT_MAX_SIZE;
		Iterable<RegionExcel> stream = () -> new java.util.Iterator<>() {
			private long nextPage = 1;
			private long emitted = 0;
			private java.util.Iterator<RegionExcel> batchIt = java.util.Collections.emptyIterator();
			private boolean exhausted = (total == 0);

			@Override
			public boolean hasNext() {
				if (batchIt.hasNext()) {
					return true;
				}
				if (exhausted || emitted >= SysUserController.MAX_EXPORT_ROWS) {
					exhausted = true;
					return false;
				}
				com.mybatisflex.core.paginate.Page<SysRegion> page = regionMapper.paginate(
					com.mugsun.boot.common.web.PageBounds.num(nextPage++),
					com.mugsun.boot.common.web.PageBounds.size(batchSize),
					total,
					QueryWrapper.create().orderBy("code", true));
				List<SysRegion> records = page == null || page.getRecords() == null ? List.of() : page.getRecords();
				if (records.isEmpty()) {
					exhausted = true;
					return false;
				}
				emitted += records.size();
				if (records.size() < batchSize) {
					exhausted = true;
				}
				batchIt = records.stream().map(r -> toExcel(r)).iterator();
				return batchIt.hasNext();
			}

			@Override
			public RegionExcel next() {
				if (!hasNext()) {
					throw new java.util.NoSuchElementException();
				}
				return batchIt.next();
			}
		};
		try {
			response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
			response.setCharacterEncoding(java.nio.charset.StandardCharsets.UTF_8.name());
			String encoded = java.net.URLEncoder.encode("行政区划", java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20");
			response.setHeader("Content-Disposition",
				"attachment; filename=\"regions.xlsx\"; filename*=UTF-8''" + encoded + ".xlsx");
			ExcelUtil.write(response.getOutputStream(), "行政区划", stream, RegionExcel.class);
		} catch (java.io.IOException e) {
			log.warn("行政区划 Excel 导出失败", e);
			throw new ServiceException(I18n.get("Excel 导出失败，请稍后重试"));
		}
	}

	/** 空模板：表头与导入一致，方便按行填写 */
	@SaCheckPermission("sys:region:import")
	@GetMapping("/template")
	public void template(HttpServletResponse response) {
		ExcelUtil.export(response, "行政区划模板", "行政区划", List.of(), RegionExcel.class);
	}

	/**
	 * 导入区划：先整表校验，通过后再按编码新增；编码已存在的只更新名称，上级和层级不动（和编辑接口一致）。
	 * 整批在一个事务里，中途出错不会留下半批数据。
	 */
	@SaCheckPermission("sys:region:import")
	@PostMapping("/import")
	@OperationLog("导入行政区划")
	@RepeatSubmit(message = "请勿重复导入。请先看列表里是否已经出现这些区划")
	@Transactional(rollbackFor = Exception.class)
	public R<Integer> importData(@RequestParam(value = "file", required = false) MultipartFile file) {
		if (file == null) {
			throw new ServiceException("请先选择填好的表格。可以点下载模板，按表头填写后再导入");
		}
		List<RegionExcel> rows = com.mugsun.boot.common.excel.ImportFiles.requireRows(
			com.mugsun.boot.common.excel.ImportFiles.readExcel(file, RegionExcel.class),
			"这份表格里没有区划。请先下载模板，填好编码、父级编码、名称和层级后再导入");
		List<PreparedRegion> prepared = prepareImport(rows);
		int count = 0;
		for (PreparedRegion row : prepared) {
			SysRegion exist = findByCode(row.code());
			if (exist != null) {
				exist.setName(row.name());
				regionMapper.update(exist);
			} else {
				SysRegion region = new SysRegion();
				region.setCode(row.code());
				region.setParentCode(row.parentCode());
				region.setName(row.name());
				region.setRegionLevel(row.regionLevel());
				region.setSort(0);
				regionMapper.insertSelective(region);
			}
			count++;
		}
		R<Integer> result = R.data(count);
		result.setMsg(I18n.get("已导入 {0} 条。可以在列表里按上级展开查看", count));
		return result;
	}

	private List<PreparedRegion> prepareImport(List<RegionExcel> rows) {
		Map<String, Integer> known = new HashMap<>();
		Map<String, String> existingParent = new HashMap<>();
		for (SysRegion region : regionMapper.selectListByQuery(QueryWrapper.create())) {
			if (region.getCode() != null) {
				known.put(region.getCode(), region.getRegionLevel() == null ? 1 : region.getRegionLevel());
				existingParent.put(region.getCode(), blankToRoot(region.getParentCode()));
			}
		}
		Set<String> seen = new HashSet<>();
		List<PreparedRegion> prepared = new ArrayList<>();
		List<ImportLine> ordered = new ArrayList<>();
		for (int i = 0; i < rows.size(); i++) {
			ordered.add(new ImportLine(i + 2, rows.get(i)));
		}
		ordered.sort((a, b) -> Integer.compare(levelOf(a.row()), levelOf(b.row())));
		for (ImportLine lineRow : ordered) {
			RegionExcel row = lineRow.row();
			int line = lineRow.line();
			String code = row.getCode() == null ? "" : row.getCode().trim();
			if (code.isEmpty()) {
				throw new ServiceException(I18n.get("第 {0} 行没有区划编码。请补上编码，或删掉空行后再导入", line));
			}
			if (!code.matches("^[0-9]{2,12}$")) {
				throw new ServiceException(I18n.get("第 {0} 行的区划编码请填写 2 到 12 位数字", line));
			}
			if (!seen.add(code)) {
				throw new ServiceException(I18n.get("第 {0} 行的区划编码和前面重复了。请删掉重复行后再导入", line));
			}
			String name = row.getName() == null ? "" : row.getName().trim();
			if (name.isEmpty()) {
				throw new ServiceException(I18n.get("第 {0} 行没有名称。请填上名称后再导入", line));
			}
			if (name.length() > 64) {
				throw new ServiceException(I18n.get("第 {0} 行的名称请控制在 64 字以内", line));
			}
			String parentCode = blankToRoot(row.getParentCode());
			if (code.equals(parentCode)) {
				throw new ServiceException(I18n.get("第 {0} 行的上级不能是自己。请改成上一级的编码，顶级填 0", line));
			}
			// 已有的区划不能靠导入改挂：改挂后下级的层级全部失准，两行互挂还会成环，从树上消失且删不掉
			String oldParent = existingParent.get(code);
			if (oldParent != null && !oldParent.equals(parentCode)) {
				throw new ServiceException(I18n.get("第 {0} 行的区划已经存在，上级不能通过导入修改。请把父级编码改回 {1}，或先删除这一级再重新导入",
					line, "0".equals(oldParent) ? I18n.translate("0（顶级）") : oldParent));
			}
			Integer level = row.getRegionLevel();
			int expect = expectedLevel(parentCode, known, line);
			if (level == null) {
				level = expect;
			} else if (level != expect) {
				throw new ServiceException(I18n.get("第 {0} 行的层级和上级不匹配。顶级填 1，每往下一级加 1", line));
			}
			prepared.add(new PreparedRegion(code, parentCode, name, level));
			known.put(code, level);
		}
		return prepared;
	}

	private static int levelOf(RegionExcel row) {
		return row.getRegionLevel() == null ? 99 : row.getRegionLevel();
	}

	private int expectedLevel(String parentCode, Map<String, Integer> known, int line) {
		if ("0".equals(parentCode)) {
			return 1;
		}
		Integer parentLevel = known.get(parentCode);
		if (parentLevel == null) {
			throw new ServiceException(I18n.get("第 {0} 行的上级编码不存在。请先写上上级那一行，或改成已有的上级编码", line));
		}
		if (parentLevel >= MAX_LEVEL) {
			throw new ServiceException(I18n.get("第 {0} 行的上级已经是最末级，不能再挂下级", line));
		}
		return parentLevel + 1;
	}

	private int levelForNew(String parentCode, String code) {
		if (parentCode.equals(code)) {
			throw new ServiceException("上级不能是自己。请改成上一级的编码，顶级不用填");
		}
		if ("0".equals(parentCode)) {
			return 1;
		}
		SysRegion parent = findByCode(parentCode);
		if (parent == null) {
			throw new ServiceException("上级区划不存在。请先新增上级，或选一个已有的上级");
		}
		int parentLevel = parent.getRegionLevel() == null ? 1 : parent.getRegionLevel();
		if (parentLevel >= MAX_LEVEL) {
			throw new ServiceException("这一级已经是最末级，不能再新增下级");
		}
		return parentLevel + 1;
	}

	private SysRegion findByCode(String code) {
		return regionMapper.selectOneByQuery(QueryWrapper.create().eq("code", code));
	}

	private static String requireName(String raw) {
		if (raw == null || raw.isBlank()) {
			throw new ServiceException("请填写区划名称");
		}
		String name = raw.trim();
		if (name.length() > 64) {
			throw new ServiceException("区划名称请控制在 64 字以内");
		}
		return name;
	}

	private static String requireCode(String raw) {
		if (raw == null || raw.isBlank()) {
			throw new ServiceException("请填写区划编码。用 2 到 12 位数字，例如省级 11、地市 1101");
		}
		String code = raw.trim();
		if (!code.matches("^[0-9]{2,12}$")) {
			throw new ServiceException("区划编码请填写 2 到 12 位数字，例如省级 11、地市 1101");
		}
		return code;
	}

	private static int requireSort(Integer sort) {
		if (sort == null) {
			return 0;
		}
		if (sort < 0 || sort > 9999) {
			throw new ServiceException("排序请填写 0 到 9999 的整数");
		}
		return sort;
	}

	private static String blankToRoot(String parentCode) {
		if (parentCode == null || parentCode.isBlank()) {
			return "0";
		}
		return parentCode.trim();
	}

	private RegionExcel toExcel(SysRegion region) {
		RegionExcel row = new RegionExcel();
		row.setCode(region.getCode());
		row.setParentCode(region.getParentCode());
		row.setName(region.getName());
		row.setRegionLevel(region.getRegionLevel());
		return row;
	}

	private record PreparedRegion(String code, String parentCode, String name, int regionLevel) {
	}

	private record ImportLine(int line, RegionExcel row) {
	}
}
