package com.mugsun.boot.holiday.dto;

import java.time.LocalDate;

/**
 * 单日日历状态（节假日/周末/调休补班/普通工作日）。
 */
public record HolidayDayVO(
	LocalDate date,
	int dayOfWeek,
	String dayType,
	boolean workday,
	String holidayName,
	boolean configured
) {
}
