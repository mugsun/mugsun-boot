package com.mugsun.boot.client;

import com.mugsun.boot.client.spi.ClientLookupPort;
import com.mugsun.boot.client.spi.ClientPolicy;
import com.mugsun.boot.common.constant.ClientConstants;
import org.springframework.stereotype.Service;

/**
 * 登录客户端策略服务：按 clientId 取差异化策略（并发在线数/令牌有效期；验证码开关列已不参与判定）。
 * 未配置/停用回退默认策略。
 */
@Service
public class ClientService {

	private final ClientLookupPort clientLookup;

	public ClientService(ClientLookupPort clientLookup) {
		this.clientLookup = clientLookup;
	}

	public ClientPolicy loadClient(String clientId) {
		String cid = (clientId == null || clientId.isBlank()) ? ClientConstants.DEFAULT_CLIENT_ID : clientId;
		ClientPolicy client = clientLookup.findByClientId(cid);
		if (client == null || !Integer.valueOf(1).equals(client.status())) {
			// 未配置或停用：回退默认策略（不限在线、access 2 小时；存量大值在签发处钳制）
			return new ClientPolicy(cid, 1, 0, 7200, 1);
		}
		return client;
	}
}
