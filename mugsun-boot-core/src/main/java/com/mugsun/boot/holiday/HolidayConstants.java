package com.mugsun.boot.holiday;

import java.util.Set;

/**
 * 节假日与工作日日历常量。
 */
public interface HolidayConstants {

	/** 配置类型：法定节假日（或自定义放假日） */
	String TYPE_HOLIDAY = "HOLIDAY";
	/** 配置类型：调休补班（周末上班） */
	String TYPE_WORKDAY = "WORKDAY";

	Set<String> VALID_CONFIG_TYPES = Set.of(TYPE_HOLIDAY, TYPE_WORKDAY);

	/** 计算态日期分类：普通工作日 */
	String STATUS_WORKDAY = "WORKDAY";
	/** 计算态日期分类：普通周末 */
	String STATUS_WEEKEND = "WEEKEND";
	/** 计算态日期分类：法定节假日 */
	String STATUS_HOLIDAY = "HOLIDAY";
	/** 计算态日期分类：调休补班日 */
	String STATUS_ADJUSTED_WORKDAY = "ADJUSTED_WORKDAY";
}
