package com.mugsun.boot.system.service;

import com.mugsun.boot.system.entity.SysParam;
import com.mugsun.boot.system.mapper.SysParamMapper;
import com.mugsun.boot.system.spi.ParamLookupPort;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.stereotype.Service;

/**
 * 系统参数本地查库实现：单体版与微服务 system 服务内生效。
 */
@Service
public class LocalParamLookupPort implements ParamLookupPort {

	private final SysParamMapper paramMapper;

	public LocalParamLookupPort(SysParamMapper paramMapper) {
		this.paramMapper = paramMapper;
	}

	@Override
	public String getValue(String paramKey) {
		SysParam param = paramMapper.selectOneByQuery(QueryWrapper.create().eq("param_key", paramKey));
		return param == null ? null : param.getParamValue();
	}

	@Override
	public void upsertValue(String paramKey, String paramValue) {
		SysParam param = paramMapper.selectOneByQuery(QueryWrapper.create().eq("param_key", paramKey));
		if (param == null) {
			param = new SysParam();
			param.setParamKey(paramKey);
			param.setParamValue(paramValue);
			param.setParamName(paramKey);
			paramMapper.insertSelective(param);
		} else {
			param.setParamValue(paramValue);
			paramMapper.update(param);
		}
	}
}
