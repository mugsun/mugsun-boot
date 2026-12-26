package com.mugsun.boot.system.entity;

import com.mugsun.boot.log.AuditField;
import com.mugsun.boot.log.DataRecord;
import com.mugsun.core.mybatis.base.BaseEntity;
import com.mugsun.core.tool.tree.INode;
import com.mybatisflex.annotation.Column;
import com.mybatisflex.annotation.Table;

import java.util.List;

/**
 * 部门
 */
@DataRecord(module = "部门管理")
@Table("sys_dept")
public class SysDept extends BaseEntity implements INode<SysDept> {

	@AuditField("上级部门")
	private Long parentId;
	@AuditField("部门名称")
	private String deptName;
	@AuditField("部门全称")
	private String fullName;
	@AuditField("部门类型")
	private String category;
	@AuditField("部门负责人")
	private Long leaderId;
	@AuditField("排序")
	private Integer sort;
	private String tenantId;

	@Column(ignore = true)
	private String leaderName;

	@Column(ignore = true)
	private List<SysDept> children;

	@Override
	public Long getParentId() {
		return parentId;
	}

	public void setParentId(Long parentId) {
		this.parentId = parentId;
	}

	public String getDeptName() {
		return deptName;
	}

	public void setDeptName(String deptName) {
		this.deptName = deptName;
	}

	public String getFullName() {
		return fullName;
	}

	public void setFullName(String fullName) {
		this.fullName = fullName;
	}

	public String getCategory() {
		return category;
	}

	public void setCategory(String category) {
		this.category = category;
	}

	public Long getLeaderId() {
		return leaderId;
	}

	public void setLeaderId(Long leaderId) {
		this.leaderId = leaderId;
	}

	public String getLeaderName() {
		return leaderName;
	}

	public void setLeaderName(String leaderName) {
		this.leaderName = leaderName;
	}

	public Integer getSort() {
		return sort;
	}

	public void setSort(Integer sort) {
		this.sort = sort;
	}

	public String getTenantId() {
		return tenantId;
	}

	public void setTenantId(String tenantId) {
		this.tenantId = tenantId;
	}

	@Override
	public List<SysDept> getChildren() {
		return children;
	}

	@Override
	public void setChildren(List<SysDept> children) {
		this.children = children;
	}
}
