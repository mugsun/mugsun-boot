package #(controllerPkg);

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.annotation.SaCheckPermission;
import com.mugsun.boot.common.repeat.RepeatSubmit;
import com.mugsun.boot.common.web.PageBounds;
import com.mugsun.boot.log.OperationLog;
import #(entityPkg).#(entityName);
import #(mapperPkg).#(mapperName);
import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * #(functionName)管理
 *
 * @author #(author)
 */
@RestController
@RequestMapping("#(path)")
@SaCheckLogin
public class #(entityName)Controller {

	private final #(mapperName) #(mapperVar);

	public #(entityName)Controller(#(mapperName) #(mapperVar)) {
		this.#(mapperVar) = #(mapperVar);
	}
#if(isTree)

	/** 懒加载树：parentId 空取根节点（父列=0），否则取其直接子节点；按当前租户统计 hasChildren 驱动前端展开箭头 */
	@SaCheckPermission("#(permPrefix):list")
	@GetMapping("/tree")
	public R<List<#(entityName)>> tree(@RequestParam(required = false) Long parentId) {
		List<#(entityName)> list = #(mapperVar).selectListByQuery(QueryWrapper.create()
			.eq("#(parentColumn)", parentId == null ? 0L : parentId).orderBy("id", true));
		if (!list.isEmpty()) {
			List<Long> ids = list.stream().map(#(entityName)::getId).toList();
			java.util.Set<Long> hasChildIds = #(mapperVar).selectListByQuery(
				QueryWrapper.create().select("#(parentColumn)").in("#(parentColumn)", ids))
				.stream().map(#(entityName)::getParentId).filter(java.util.Objects::nonNull)
				.collect(java.util.stream.Collectors.toSet());
			list.forEach(n -> n.setHasChildren(hasChildIds.contains(n.getId())));
		}
		return R.data(list);
	}
#end

	@SaCheckPermission("#(permPrefix):list")
	@GetMapping("/page")
	public R<Page<#(entityName)>> page(@RequestParam(defaultValue = "1") long pageNum,
			@RequestParam(defaultValue = "10") long pageSize) {
		return R.data(#(mapperVar).paginate(PageBounds.num(pageNum), PageBounds.size(pageSize),
			QueryWrapper.create().orderBy("id", false)));
	}

	@SaCheckPermission("#(permPrefix):list")
	@GetMapping("/detail")
	public R<#(entityName)> detail(@RequestParam Long id) {
		return R.data(#(mapperVar).selectOneById(id));
	}

	@SaCheckPermission("#(permPrefix):save")
	@RepeatSubmit
	@OperationLog("保存#(functionName)")
	@PostMapping("/submit")
	public R<Void> submit(@RequestBody #(entityName) #(entityVar)) {
		if (#(entityVar) == null) {
			throw new ServiceException("请填写提交内容");
		}
		if (#(entityVar).getId() == null) {
			#(entityVar).sanitizeForInsert();
			#(mapperVar).insertSelective(#(entityVar));
		} else {
			#(entityVar).sanitizeForUpdate();
			#(mapperVar).update(#(entityVar));
		}
		return R.success("操作成功");
	}

	@SaCheckPermission("#(permPrefix):remove")
	@RepeatSubmit
	@OperationLog("删除#(functionName)")
	@Transactional(rollbackFor = Exception.class)
	@PostMapping("/remove")
	public R<Void> remove(@RequestBody List<Long> ids) {
		if (ids == null || ids.isEmpty()) {
			throw new ServiceException("请先选择要删除的记录");
		}
		PageBounds.requireBatchLimit(ids);
		#(mapperVar).deleteBatchByIds(ids);
		return R.success("删除成功");
	}
}
