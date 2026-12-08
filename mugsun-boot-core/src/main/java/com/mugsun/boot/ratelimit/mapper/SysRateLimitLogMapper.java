package com.mugsun.boot.ratelimit.mapper;

import com.mugsun.boot.ratelimit.entity.SysRateLimitLog;
import com.mybatisflex.core.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/**
 * 动态限流触发日志 Mapper。
 */
@Mapper
public interface SysRateLimitLogMapper extends BaseMapper<SysRateLimitLog> {
}
