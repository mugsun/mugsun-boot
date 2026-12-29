package com.mugsun.boot.feedback;

import com.mugsun.boot.common.web.PageBounds;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.common.repeat.RepeatSubmit;
import com.mugsun.boot.feedback.entity.SysFeedback;
import com.mugsun.boot.feedback.mapper.SysFeedbackMapper;
import com.mugsun.boot.gen.DbDialects;
import com.mugsun.boot.system.spi.AttachPort;
import com.mugsun.boot.system.spi.AttachSummary;
import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryColumn;
import com.mybatisflex.core.query.QueryWrapper;
import com.mybatisflex.core.query.RawQueryColumn;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 意见反馈：任意登录用户提交（可带附件），管理员查看与处理。
 * 读附件的接口要用到文件存储，单独放在 {@link FeedbackAttachmentController}。
 */
@RestController
@RequestMapping("/system/feedback")
@SaCheckLogin
public class FeedbackController {

	private final SysFeedbackMapper feedbackMapper;
	private final AttachPort attachPort;

	public FeedbackController(SysFeedbackMapper feedbackMapper, AttachPort attachPort) {
		this.feedbackMapper = feedbackMapper;
		this.attachPort = attachPort;
	}

	/** 用户提交反馈 */
	@PostMapping("/submit")
	@RepeatSubmit
	public R<Void> submit(@RequestBody SysFeedback feedback) {
		if (feedback == null) {
			throw new ServiceException("请填写反馈内容。写清楚遇到的问题和期望，再提交");
		}
		String content = feedback.getContent() == null ? "" : feedback.getContent().trim();
		if (content.isEmpty()) {
			throw new ServiceException("请填写反馈内容。写清楚遇到的问题和期望，再提交");
		}
		if (content.length() > 2000) {
			throw new ServiceException("反馈内容请控制在 2000 个字以内");
		}
		String contact = feedback.getContact() == null ? "" : feedback.getContact().trim();
		if (contact.length() > 64) {
			throw new ServiceException("联系方式请控制在 64 个字以内");
		}
		feedback.setContent(content);
		feedback.setContact(contact.isEmpty() ? null : contact);
		long userId = StpUtil.getLoginIdAsLong();
		if (feedback.getAttachId() != null) {
			AttachSummary attach = attachPort.findSummaryById(feedback.getAttachId());
			// 只收提交人自己上传的附件：填别人的附件编号当作不存在（删反馈会连附件一起删，管理员也能按反馈读到它）
			if (attach == null || !Objects.equals(attach.createUser(), userId)) {
				throw new ServiceException("这个附件不存在。请重新选择图片后再提交");
			}
			feedback.setAttachName(attach.name());
		} else {
			feedback.setAttachName(null);
		}
		// 不存附件地址：管理员经 /system/feedback/attachment/{id} 读，和文件存在哪、地址能不能直接打开无关
		feedback.setAttachUrl(null);
		feedback.setId(null);
		feedback.setUserId(userId);
		feedback.setStatus(0);
		feedback.sanitizeForInsert();
		feedbackMapper.insert(feedback);
		return R.success("已提交。管理员可以在意见反馈里看到，处理完会标成已处理");
	}

	/** 后台分页列表（content 仅取 200 字摘要，避免列表拉取超长 TEXT） */
	@GetMapping("/page")
	@SaCheckPermission("sys:feedback:manage")
	public R<Page<SysFeedback>> page(@RequestParam(defaultValue = "1") long pageNum,
									 @RequestParam(defaultValue = "10") long pageSize,
									 @RequestParam(required = false) Integer status,
									 @RequestParam(required = false) String name) {
		QueryWrapper query = QueryWrapper.create()
			.select(
				new QueryColumn("id"),
				new RawQueryColumn(DbDialects.current().left("content", 200) + " AS content"),
				new QueryColumn("contact"),
				new QueryColumn("attach_id"),
				new QueryColumn("attach_name"),
				new QueryColumn("attach_url"),
				new QueryColumn("user_id"),
				new QueryColumn("status"),
				new QueryColumn("create_time"),
				new QueryColumn("update_time"))
			.orderBy("id", false);
		if (status != null) {
			if (status != 0 && status != 1) {
				throw new ServiceException("状态请选择未处理或已处理");
			}
			query.eq("status", status);
		}
		if (name != null && !name.isBlank()) {
			query.like("content", PageBounds.escapeLike(name.trim()));
		}
		return R.data(feedbackMapper.paginate(PageBounds.num(pageNum), PageBounds.size(pageSize), query));
	}

	/** 切换处理状态 */
	@PostMapping("/status/{id}")
	@SaCheckPermission("sys:feedback:manage")
	@RepeatSubmit
	public R<Void> status(@PathVariable Long id) {
		SysFeedback feedback = feedbackMapper.selectOneById(id);
		if (feedback == null) {
			throw new ServiceException("反馈不存在，请刷新列表后重试");
		}
		boolean handled = feedback.getStatus() != null && feedback.getStatus() == 1;
		feedback.setStatus(handled ? 0 : 1);
		feedbackMapper.update(feedback);
		if (handled) {
			return R.success("已标为未处理。还可以再标成已处理");
		}
		return R.success("已标为已处理。列表里的状态会跟着变");
	}

	@PostMapping("/remove")
	@SaCheckPermission("sys:feedback:manage")
	@RepeatSubmit
	@Transactional(rollbackFor = Exception.class)
	public R<Void> remove(@RequestBody List<Long> ids) {
		if (ids == null || ids.isEmpty()) {
			throw new ServiceException("请先选择要删除的反馈");
		}
		PageBounds.requireBatchLimit(ids);
		if (ids.stream().anyMatch(id -> id == null)) {
			throw new ServiceException("所选反馈不存在，请刷新列表后重试");
		}
		List<Long> distinct = ids.stream().distinct().toList();
		List<SysFeedback> rows = feedbackMapper.selectListByIds(distinct);
		if (rows.size() != distinct.size()) {
			throw new ServiceException("所选反馈不存在或已被删除，请刷新列表后重试");
		}
		List<Long> attachIds = new ArrayList<>();
		for (SysFeedback row : rows) {
			if (row.getAttachId() != null && !attachIds.contains(row.getAttachId())) {
				attachIds.add(row.getAttachId());
			}
		}
		// 只删本批反馈独占的附件：同一编号还被其他反馈引用、或是头像区文件（端口层跳过）时只删反馈不动附件；
		// 先删附件（连存储对象）成功后再删反馈行，附件删除失败时反馈原样保留可重试
		if (!attachIds.isEmpty()) {
			List<Long> referencedElsewhere = feedbackMapper.selectListByQuery(
				QueryWrapper.create().in("attach_id", attachIds).notIn("id", distinct))
				.stream().map(SysFeedback::getAttachId).distinct().toList();
			List<Long> exclusive = attachIds.stream().filter(id -> !referencedElsewhere.contains(id)).toList();
			if (!exclusive.isEmpty()) {
				attachPort.deleteBatchByIds(exclusive);
			}
		}
		feedbackMapper.deleteBatchByIds(distinct);
		return R.success(I18n.get("已删除 {0} 条反馈。已从列表中移除", rows.size()));
	}
}
