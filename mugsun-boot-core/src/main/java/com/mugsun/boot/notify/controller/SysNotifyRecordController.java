package com.mugsun.boot.notify.controller;

import com.mugsun.boot.common.web.HighVolumePageHelper;
import com.mugsun.boot.common.web.PageBounds;
import com.mugsun.core.datasource.ReadOnly;
import com.mugsun.boot.tenant.TenantContext;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.annotation.SaCheckPermission;
import com.mugsun.boot.notify.entity.SysNotifyRecord;
import com.mugsun.boot.notify.mapper.SysNotifyRecordMapper;
import com.mugsun.core.tool.api.R;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 通知发送流水查询：按租户隔离（流水表带 tenant_id，租户条件由租户工厂自动注入）。
 */
@RestController
@RequestMapping("/system/notify/record")
@SaCheckLogin
public class SysNotifyRecordController {

	private static final String[] LIST_COLUMNS = {
		"id", "batch_id", "tenant_id", "template_code", "channel", "receiver_id", "receiver_contact",
		"subject", "content_summary", "status", "error_msg", "cost_ms", "retry_count",
		"next_retry_time", "create_time", "update_time"
	};

	private final SysNotifyRecordMapper recordMapper;

	public SysNotifyRecordController(SysNotifyRecordMapper recordMapper) {
		this.recordMapper = recordMapper;
	}

	@GetMapping("/page")
	@ReadOnly
	@SaCheckPermission("sys:notify-record:list")
	public R<Page<NotifyRecordVO>> page(@RequestParam(defaultValue = "1") long pageNum,
										 @RequestParam(defaultValue = "10") long pageSize,
										 @RequestParam(required = false) Long batchId,
										 @RequestParam(required = false) String channel,
										 @RequestParam(required = false) String status,
										 @RequestParam(required = false) String templateCode) {
		String filterKey = String.join("|",
			batchId == null ? "" : String.valueOf(batchId),
			channel == null ? "" : channel.trim(),
			status == null ? "" : status.trim(),
			templateCode == null ? "" : templateCode.trim());
		Page<SysNotifyRecord> page = HighVolumePageHelper.paginateByIdDesc(
			recordMapper, "sys_notify_record", TenantContext.current(), filterKey,
			PageBounds.num(pageNum), PageBounds.size(pageSize), () -> {
				QueryWrapper query = QueryWrapper.create();
				if (batchId != null) {
					query.eq("batch_id", batchId);
				}
				if (channel != null && !channel.isBlank()) {
					query.eq("channel", channel);
				}
				if (status != null && !status.isBlank()) {
					query.eq("status", status);
				}
				if (templateCode != null && !templateCode.isBlank()) {
					query.eq("template_code", templateCode);
				}
				return query;
			}, SysNotifyRecord::getId, LIST_COLUMNS);
		return R.data(new Page<>(page.getRecords().stream().map(NotifyRecordVO::from).toList(),
			page.getPageNumber(), page.getPageSize(), page.getTotalRow()));
	}

	@GetMapping("/detail")
	@ReadOnly
	@SaCheckPermission("sys:notify-record:list")
	public R<NotifyRecordVO> detail(@RequestParam Long id) {
		return R.data(NotifyRecordVO.from(recordMapper.selectOneById(id)));
	}
}
