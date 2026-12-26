package com.mugsun.boot.holiday.controller;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.annotation.SaCheckPermission;
import com.mugsun.boot.common.repeat.RepeatSubmit;
import com.mugsun.boot.holiday.dto.HolidayDayVO;
import com.mugsun.boot.holiday.dto.WorkdayRangeVO;
import com.mugsun.boot.holiday.entity.SysHoliday;
import com.mugsun.boot.holiday.service.HolidayBuiltinPresets;
import com.mugsun.boot.holiday.service.HolidayService;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.paginate.Page;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 节假日与工作日日历管理：查询接口全租户登录可用，维护接口仅平台超管可写。
 */
@RestController
@RequestMapping("/system/holiday")
@SaCheckLogin
public class HolidayController {

	private final HolidayService holidayService;

	public HolidayController(HolidayService holidayService) {
		this.holidayService = holidayService;
	}

	@SaCheckPermission("sys:holiday:list")
	@GetMapping("/page")
	public R<Page<SysHoliday>> page(@RequestParam(defaultValue = "1") long pageNum,
									@RequestParam(defaultValue = "20") long pageSize,
									@RequestParam(required = false) Integer year,
									@RequestParam(required = false) String dayType,
									@RequestParam(required = false) String name) {
		return R.data(holidayService.page(pageNum, pageSize, year, dayType, name));
	}

	@GetMapping("/calendar")
	public R<List<HolidayDayVO>> calendar(@RequestParam int year,
										  @RequestParam(required = false) Integer month) {
		return R.data(holidayService.calendar(year, month));
	}

	@GetMapping("/check")
	public R<HolidayDayVO> check(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
		return R.data(holidayService.check(date));
	}

	@GetMapping("/workdays")
	public R<WorkdayRangeVO> workdays(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate start,
									  @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate end) {
		return R.data(holidayService.countWorkdays(start, end));
	}

	@GetMapping("/add-workdays")
	public R<Map<String, Object>> addWorkdays(
			@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate start,
			@RequestParam int days) {
		LocalDate target = holidayService.addWorkdays(start, days);
		return R.data(Map.of(
			"startDate", start,
			"offset", days,
			"targetDate", target,
			"dayInfo", holidayService.check(target)
		));
	}

	@GetMapping("/preset-years")
	public R<List<Integer>> presetYears() {
		return R.data(HolidayBuiltinPresets.supportedYears());
	}

	@SaCheckPermission("sys:holiday:save")
	@PostMapping("/submit")
	@RepeatSubmit(message = "请勿重复保存节假日配置")
	public R<Void> submit(@RequestBody SysHoliday holiday) {
		assertPlatform();
		holidayService.submit(holiday);
		return R.success("节假日配置已保存");
	}

	@SaCheckPermission("sys:holiday:remove")
	@PostMapping("/remove")
	@RepeatSubmit(message = "请勿重复删除节假日配置")
	public R<Void> remove(@RequestBody List<Long> ids) {
		assertPlatform();
		holidayService.remove(ids);
		return R.success("节假日配置已删除");
	}

	@SaCheckPermission("sys:holiday:save")
	@PostMapping("/init-year")
	@RepeatSubmit(message = "请勿重复导入节假日")
	public R<Map<String, Integer>> initYear(@RequestParam int year) {
		assertPlatform();
		int inserted = holidayService.initYear(year);
		R<Map<String, Integer>> result = R.data(Map.of("year", year, "inserted", inserted));
		result.setMsg(inserted > 0
			? I18n.get("已导入 {0} 年节假日共 {1} 条", year, inserted)
			: I18n.get("{0} 年内置节假日已全部存在，无需重复导入", year));
		return result;
	}

	private void assertPlatform() {
		if (!TenantContext.isPlatformSuperAdmin()) {
			throw new ServiceException("只有平台超级管理员才能维护节假日配置");
		}
	}
}
