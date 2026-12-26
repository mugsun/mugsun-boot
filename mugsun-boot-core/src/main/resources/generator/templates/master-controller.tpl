package #(controllerPkg);

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.annotation.SaCheckPermission;
import com.mugsun.boot.common.repeat.RepeatSubmit;
import com.mugsun.boot.common.web.PageBounds;
import com.mugsun.boot.log.OperationLog;
import #(entityPkg).#(entityName);
import #(mapperPkg).#(mapperName);
import #(servicePkg).#(entityName)Service;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * #(functionName)管理（主子表一对多）
 *
 * @author #(author)
 */
@RestController
@RequestMapping("#(path)")
@SaCheckLogin
public class #(entityName)Controller {

	private final #(mapperName) #(mapperVar);
	private final #(entityName)Service #(entityVar)Service;

	public #(entityName)Controller(#(mapperName) #(mapperVar), #(entityName)Service #(entityVar)Service) {
		this.#(mapperVar) = #(mapperVar);
		this.#(entityVar)Service = #(entityVar)Service;
	}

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
		return R.data(#(entityVar)Service.detail(id));
	}

	@SaCheckPermission("#(permPrefix):save")
	@RepeatSubmit
	@OperationLog("保存#(functionName)")
	@PostMapping("/submit")
	public R<Void> submit(@RequestBody #(entityName) #(entityVar)) {
		if (#(entityVar) == null) {
			throw new ServiceException("请填写提交内容");
		}
		#(entityVar)Service.save(#(entityVar));
		return R.success("操作成功");
	}

	@SaCheckPermission("#(permPrefix):remove")
	@RepeatSubmit
	@OperationLog("删除#(functionName)")
	@PostMapping("/remove")
	public R<Void> remove(@RequestBody List<Long> ids) {
		if (ids == null || ids.isEmpty()) {
			throw new ServiceException("请先选择要删除的记录");
		}
		PageBounds.requireBatchLimit(ids);
		#(entityVar)Service.remove(ids);
		return R.success("删除成功");
	}
}
