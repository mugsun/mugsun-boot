package com.mugsun.boot.holiday.entity;

import com.mugsun.core.mybatis.base.BaseEntity;
import com.mybatisflex.annotation.Table;

import java.time.LocalDate;

/**
 * 节假日与调休补班配置（平台级全局配置，全租户可读、平台超管维护）。
 */
@Table("sys_holiday")
public class SysHoliday extends BaseEntity {

	/** 具体日期（yyyy-MM-dd，全局唯一） */
	private LocalDate holidayDate;
	/** 所属年份（冗余便于按年查询与缓存） */
	private Integer holidayYear;
	/** 名称（如「国庆节」「国庆调休补班」） */
	private String holidayName;
	/** 类型：HOLIDAY（节假日）/ WORKDAY（调休补班） */
	private String dayType;
	/** 备注 */
	private String remark;

	public LocalDate getHolidayDate() {
		return holidayDate;
	}

	public void setHolidayDate(LocalDate holidayDate) {
		this.holidayDate = holidayDate;
	}

	public Integer getHolidayYear() {
		return holidayYear;
	}

	public void setHolidayYear(Integer holidayYear) {
		this.holidayYear = holidayYear;
	}

	public String getHolidayName() {
		return holidayName;
	}

	public void setHolidayName(String holidayName) {
		this.holidayName = holidayName;
	}

	public String getDayType() {
		return dayType;
	}

	public void setDayType(String dayType) {
		this.dayType = dayType;
	}

	public String getRemark() {
		return remark;
	}

	public void setRemark(String remark) {
		this.remark = remark;
	}
}
