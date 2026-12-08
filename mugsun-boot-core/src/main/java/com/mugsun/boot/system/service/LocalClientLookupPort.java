package com.mugsun.boot.system.service;

import com.mugsun.boot.client.entity.SysClient;
import com.mugsun.boot.client.mapper.SysClientMapper;
import com.mugsun.boot.client.spi.ClientLookupPort;
import com.mugsun.boot.client.spi.ClientPolicy;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.stereotype.Service;

/**
 * 登录客户端策略本地查库实现：单体版与微服务 system 服务内生效。
 */
@Service
public class LocalClientLookupPort implements ClientLookupPort {

	private final SysClientMapper clientMapper;

	public LocalClientLookupPort(SysClientMapper clientMapper) {
		this.clientMapper = clientMapper;
	}

	@Override
	public ClientPolicy findByClientId(String clientId) {
		if (clientId == null || clientId.isBlank()) {
			return null;
		}
		SysClient client = clientMapper.selectOneByQuery(QueryWrapper.create().eq("client_id", clientId));
		if (client == null) {
			return null;
		}
		return new ClientPolicy(
			client.getClientId(),
			client.getCaptchaEnabled(),
			client.getMaxOnline(),
			client.getTokenTimeout(),
			client.getStatus()
		);
	}
}
