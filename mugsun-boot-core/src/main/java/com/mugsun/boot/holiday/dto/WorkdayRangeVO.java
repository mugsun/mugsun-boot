package com.mugsun.boot.holiday.dto;

import java.time.LocalDate;

/**
 * 日期区间内的工作日统计结果（两端均包含）。
 */
public record WorkdayRangeVO(
	LocalDate startDate,
	LocalDate endDate,
	long totalDays,
	long workdayCount,
	long restDayCount,
	long holidayCount
) {
}
