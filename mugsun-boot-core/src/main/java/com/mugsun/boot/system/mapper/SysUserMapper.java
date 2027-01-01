package com.mugsun.boot.system.mapper;

import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.annotations.Select;

import com.mugsun.boot.system.entity.SysUser;
import com.mybatisflex.core.BaseMapper;

public interface SysUserMapper extends BaseMapper<SysUser> {

	@Update("UPDATE sys_user SET session_epoch = session_epoch + 1 WHERE id = #{id} AND is_deleted = 0")
	int incrementSessionEpoch(@Param("id") Long id);

	/** 注销操作也需要读取同一事务内的最终版本。 */
	@Select("SELECT session_epoch FROM sys_user WHERE id = #{id}")
	long sessionEpoch(@Param("id") Long id);
}
