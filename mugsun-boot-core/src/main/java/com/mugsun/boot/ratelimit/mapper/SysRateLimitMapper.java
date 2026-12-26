package com.mugsun.boot.ratelimit.mapper;

import com.mugsun.boot.ratelimit.entity.SysRateLimit;
import com.mybatisflex.core.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/**
 * 动态限流规则 Mapper。
 */
@Mapper
public interface SysRateLimitMapper extends BaseMapper<SysRateLimit> {
}
