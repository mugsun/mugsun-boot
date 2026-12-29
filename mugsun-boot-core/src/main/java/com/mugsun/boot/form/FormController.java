package com.mugsun.boot.form;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.stp.StpUtil;
import tools.jackson.databind.ObjectMapper;
import com.mugsun.boot.common.constant.TenantConstants;
import com.mugsun.boot.common.repeat.RepeatSubmit;
import com.mugsun.boot.form.entity.SysForm;
import com.mugsun.boot.form.entity.SysFormData;
import com.mugsun.boot.form.mapper.SysFormDataMapper;
import com.mugsun.boot.form.mapper.SysFormMapper;
import com.mugsun.boot.log.OperationLog;
import com.mugsun.boot.system.service.UserService;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.List;
import cn.dev33.satoken.annotation.SaCheckPermission;
import com.mugsun.boot.common.web.PageBounds;

/**
 * 低代码表单：设计（schema 落库）+ 运行时填报（数据落库）。
 */
@RestController
@RequestMapping("/system/form")
@SaCheckLogin
public class FormController {

	private final SysFormMapper formMapper;
	private final SysFormDataMapper formDataMapper;
	private final UserService userService;
	private final ObjectMapper objectMapper;

	public FormController(SysFormMapper formMapper, SysFormDataMapper formDataMapper,
						  UserService userService, ObjectMapper objectMapper) {
		this.formMapper = formMapper;
		this.formDataMapper = formDataMapper;
		this.userService = userService;
		this.objectMapper = objectMapper;
	}

	@GetMapping("/page")
	@SaCheckPermission("sys:form:list")
	public R<Page<SysForm>> page(@RequestParam(defaultValue = "1") long pageNum,
								 @RequestParam(defaultValue = "10") long pageSize,
								 @RequestParam(required = false) String name,
								 @RequestParam(required = false) Integer status) {
		if (pageNum < 1 || pageSize < 1 || pageSize > 100) {
			throw new ServiceException("页码从 1 开始，每页最多 100 条");
		}
		if (status != null && status != 0 && status != 1) {
			throw new ServiceException("状态请选择启用或停用");
		}
		QueryWrapper query = QueryWrapper.create()
			.select("id", "tenant_id", "name", "form_key", "status", "remark", "create_time", "update_time")
			.orderBy("id", false);
		if (name != null && !name.isBlank()) {
			query.like("name", PageBounds.escapeLike(name.trim()));
		}
		if (status != null) {
			query.eq("status", status);
		}
		return R.data(formMapper.paginate(PageBounds.num(pageNum), PageBounds.size(pageSize), query));
	}

	@GetMapping("/detail")
	@SaCheckPermission("sys:form:list")
	public R<SysForm> detail(@RequestParam Long id) {
		SysForm form = formMapper.selectOneById(id);
		if (form == null) {
			throw new ServiceException("表单不存在，请刷新列表后重试");
		}
		return R.data(form);
	}

	/** 按 formKey 取表单（填报页渲染用） */
	@GetMapping("/by-key/{formKey}")
	public R<SysForm> byKey(@PathVariable String formKey) {
		if (formKey == null || formKey.isBlank()) {
			throw new ServiceException("请填写表单标识后再打开");
		}
		SysForm form = findByKeyInTenant(formKey.trim());
		if (form == null) {
			throw new ServiceException("这个表单不存在。请确认标识后再填写");
		}
		return R.data(form);
	}

	/** 按租户精确查单条表单，避免超管「查看全部租户」视图触发 TooManyResultsException */
	private SysForm findByKeyInTenant(String formKey) {
		QueryWrapper q = QueryWrapper.create().eq("form_key", formKey);
		if (TenantContext.current() == null) {
			q.and("tenant_id = ?", TenantConstants.DEFAULT_TENANT_ID);
		}
		List<SysForm> rows = formMapper.selectListByQuery(q.orderBy("id", false).limit(1));
		return rows.isEmpty() ? null : rows.get(0);
	}

	/** 保存表单设计（schema + option） */
	@PostMapping("/submit")
	@SaCheckPermission("sys:form:save")
	@RepeatSubmit
	@OperationLog("保存表单设计")
	public R<Void> submit(@RequestBody SysForm param) {
		if (param == null) {
			throw new ServiceException("请填写表单名称。用来在列表里区分");
		}
		String name = param.getName() == null ? "" : param.getName().trim();
		if (name.isEmpty()) {
			throw new ServiceException("请填写表单名称。用来在列表里区分");
		}
		if (name.length() > 64) {
			throw new ServiceException("表单名称请控制在 64 个字以内");
		}
		String formKey = param.getFormKey() == null ? "" : param.getFormKey().trim();
		if (!formKey.matches("^[A-Za-z][A-Za-z0-9_]{0,63}$")) {
			throw new ServiceException("表单标识请用字母开头，只能包含字母、数字或下划线");
		}
		if (param.getStatus() != null && param.getStatus() != 0 && param.getStatus() != 1) {
			throw new ServiceException("状态请选择启用或停用");
		}
		if (param.getRemark() != null && param.getRemark().length() > 255) {
			throw new ServiceException("备注请控制在 255 个字以内");
		}
		if (param.getFormSchema() != null && param.getFormSchema().length() > 100000) {
			throw new ServiceException("表单设计内容过长。请精简字段后再保存");
		}
		if (param.getFormOption() != null && param.getFormOption().length() > 50000) {
			throw new ServiceException("表单配置内容过长。请精简后再保存");
		}
		if (param.getId() == null) {
			String tenant = currentTenant();
			SysForm exists = formMapper.selectOneByQuery(
				QueryWrapper.create().eq("form_key", formKey).and("tenant_id = ?", tenant));
			if (exists != null) {
				throw new ServiceException(I18n.get("标识「{0}」已存在，请更换或编辑已有记录", formKey));
			}
			SysForm entity = new SysForm();
			entity.setName(name);
			entity.setFormKey(formKey);
			entity.setFormSchema(param.getFormSchema());
			entity.setFormOption(param.getFormOption());
			entity.setStatus(param.getStatus() == null ? 1 : param.getStatus());
			entity.setRemark(param.getRemark());
			entity.setTenantId(tenant);
			entity.sanitizeForInsert();
			formMapper.insertSelective(entity);
			return R.success("已创建。接下来可以设计字段，设计完就能填报");
		}
		SysForm before = formMapper.selectOneById(param.getId());
		if (before == null) {
			throw new ServiceException("表单不存在，请刷新列表后重试");
		}
		if (!formKey.equals(before.getFormKey())) {
			throw new ServiceException("表单标识创建后不能改。请沿用原来的标识");
		}
		SysForm entity = new SysForm();
		entity.setId(before.getId());
		entity.setName(name);
		entity.setFormKey(before.getFormKey());
		entity.setFormSchema(param.getFormSchema());
		entity.setFormOption(param.getFormOption());
		entity.setStatus(param.getStatus() == null ? before.getStatus() : param.getStatus());
		entity.setRemark(param.getRemark());
		entity.setTenantId(before.getTenantId());
		entity.sanitizeForUpdate();
		formMapper.update(entity);
		return R.success("已保存。预览和填报会用这份设计");
	}

	@PostMapping("/remove")
	@SaCheckPermission("sys:form:remove")
	@RepeatSubmit
	@OperationLog("删除表单")
	@Transactional(rollbackFor = Exception.class)
	public R<Void> remove(@RequestBody List<Long> ids) {
		if (ids == null || ids.isEmpty()) {
			throw new ServiceException("请先选择要删除的表单");
		}
		PageBounds.requireBatchLimit(ids);
		List<Long> distinct = new ArrayList<>();
		for (Long id : ids) {
			if (id == null) {
				throw new ServiceException("所选表单不存在，请刷新列表后重试");
			}
			if (!distinct.contains(id)) {
				distinct.add(id);
			}
		}
		List<SysForm> forms = formMapper.selectListByIds(distinct);
		if (forms.size() != distinct.size()) {
			throw new ServiceException("所选表单不存在或已被删除，请刷新列表后重试");
		}
		for (SysForm form : forms) {
			if (form.getFormKey() != null && !form.getFormKey().isBlank()) {
				formDataMapper.deleteByQuery(QueryWrapper.create().eq("form_key", form.getFormKey())
					.and("tenant_id = ?", form.getTenantId()));
			}
		}
		formMapper.deleteBatchByIds(distinct);
		return R.success(I18n.get("已删除 {0} 个表单。填报记录也会一起清掉", forms.size()));
	}

	/** 运行时填报：保存填报数据 */
	@PostMapping("/submit-data/{formKey}")
	@RepeatSubmit
	@OperationLog("提交表单数据")
	public R<Void> submitData(@PathVariable String formKey, @RequestBody String formData) {
		if (formKey == null || formKey.isBlank()) {
			throw new ServiceException("请先打开要填写的表单");
		}
		SysForm form = findByKeyInTenant(formKey.trim());
		if (form == null) {
			throw new ServiceException("这个表单不存在。请回到列表重新打开");
		}
		if (Integer.valueOf(0).equals(form.getStatus())) {
			throw new ServiceException("该表单已停用，请联系管理员启用后再填写");
		}
		if (formData == null || formData.isBlank()) {
			throw new ServiceException("请先填写内容再提交");
		}
		if (formData.length() > 20000) {
			throw new ServiceException("填报内容过长。请精简后再提交");
		}
		try {
			objectMapper.readTree(formData);
		} catch (Exception e) {
			throw new ServiceException("填报内容格式不正确，请重新提交");
		}
		SysFormData data = new SysFormData();
		data.setTenantId(form.getTenantId());
		data.setFormKey(formKey.trim());
		data.setFormData(formData);
		data.setSubmitter(StpUtil.getLoginIdAsLong());
		formDataMapper.insertSelective(data);
		com.mugsun.boot.common.web.HighVolumePageHelper.evict("sys_form_data", form.getTenantId());
		return R.success("已提交。可以在填报记录里看到");
	}

	/** 填报记录：按填报人收口（管理侧经 form 管理权限看全量，普通用户仅见本人填报） */
	@GetMapping("/data/{formKey}")
	public R<Page<SysFormData>> data(@PathVariable String formKey,
									 @RequestParam(defaultValue = "1") long pageNum,
									 @RequestParam(defaultValue = "10") long pageSize) {
		if (formKey == null || formKey.isBlank()) {
			throw new ServiceException("请先打开要查看的表单");
		}
		if (pageNum < 1 || pageSize < 1 || pageSize > 100) {
			throw new ServiceException("页码从 1 开始，每页最多 100 条");
		}
		boolean hasListPerm = StpUtil.hasPermission("sys:form:list");
		long loginId = hasListPerm ? 0L : StpUtil.getLoginIdAsLong();
		String filterKey = formKey + "|" + (hasListPerm ? "all" : loginId);
		Page<SysFormData> page = com.mugsun.boot.common.web.HighVolumePageHelper.paginateByIdDesc(
			formDataMapper, "sys_form_data", TenantContext.current(), filterKey,
			PageBounds.num(pageNum), PageBounds.size(pageSize, 500), () -> {
				QueryWrapper query = QueryWrapper.create().eq("form_key", formKey);
				if (!hasListPerm) {
					query.and("submitter = ?", loginId);
				}
				return query;
			}, SysFormData::getId);
		fillSubmitterName(page.getRecords());
		return R.data(page);
	}

	/** 平台管理员切到「查看全部租户」时没有当前租户，这时新建的表单归平台租户 */
	private static String currentTenant() {
		String tenant = TenantContext.current();
		return tenant == null ? TenantConstants.DEFAULT_TENANT_ID : tenant;
	}

	private void fillSubmitterName(List<SysFormData> records) {
		if (records == null || records.isEmpty()) {
			return;
		}
		java.util.Set<Long> ids = new java.util.HashSet<>();
		for (SysFormData row : records) {
			if (row.getSubmitter() != null) {
				ids.add(row.getSubmitter());
			}
		}
		if (ids.isEmpty()) {
			return;
		}
		java.util.Map<Long, String> names = userService.displayNamesByIds(ids);
		for (SysFormData row : records) {
			if (row.getSubmitter() != null) {
				row.setSubmitterName(names.getOrDefault(row.getSubmitter(), String.valueOf(row.getSubmitter())));
			}
		}
	}
}
