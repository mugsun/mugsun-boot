package com.mugsun.boot.feedback.entity;

import com.fasterxml.jackson.annotation.JsonFormat;
import tools.jackson.databind.annotation.JsonDeserialize;
import com.mugsun.core.mybatis.base.BaseEntity;
import com.mybatisflex.annotation.Table;

import java.time.LocalDateTime;

/**
 * 版本更新记录：版本号 + 类型分类 + 富文本内容 + 发布时间。
 */
@Table("sys_changelog")
public class SysChangelog extends BaseEntity {

	/** 版本号，如 v1.2.0 */
	private String version;
	/** 类型：feature新增/optimize优化/fix修复 */
	private String changeType;
	/** 标题 */
	private String title;
	/** 富文本内容 */
	private String content;
	/** 发布时间。页面日期控件提交 yyyy-MM-dd HH:mm:ss，空串视为未填。 */
	@JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
	@JsonDeserialize(using = ChangelogTimeDeserializer.class)
	private LocalDateTime publishTime;
	/** 排序 */
	private Integer sort;

	public String getVersion() {
		return version;
	}

	public void setVersion(String version) {
		this.version = version;
	}

	public String getChangeType() {
		return changeType;
	}

	public void setChangeType(String changeType) {
		this.changeType = changeType;
	}

	public String getTitle() {
		return title;
	}

	public void setTitle(String title) {
		this.title = title;
	}

	public String getContent() {
		return content;
	}

	public void setContent(String content) {
		this.content = content;
	}

	public LocalDateTime getPublishTime() {
		return publishTime;
	}

	public void setPublishTime(LocalDateTime publishTime) {
		this.publishTime = publishTime;
	}

	public Integer getSort() {
		return sort;
	}

	public void setSort(Integer sort) {
		this.sort = sort;
	}
}
