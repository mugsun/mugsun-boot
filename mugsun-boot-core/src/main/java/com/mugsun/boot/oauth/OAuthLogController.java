package com.mugsun.boot.oauth;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.mugsun.boot.common.web.PageBounds;
import com.mugsun.boot.oauth.entity.SysOauthClient;
import com.mugsun.boot.oauth.entity.SysOauthLog;
import com.mugsun.boot.oauth.mapper.SysOauthClientMapper;
import com.mugsun.boot.oauth.mapper.SysOauthLogMapper;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.tool.api.R;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 开放接口调用日志查询：平台超管可看全平台，租户管理员仅可看本租户客户端的日志。
 */
@RestController
@RequestMapping("/system/oauth-log")
@SaCheckPermission("sys:oauth:manage")
public class OAuthLogController {

	private final SysOauthLogMapper logMapper;
	private final SysOauthClientMapper clientMapper;

	public OAuthLogController(SysOauthLogMapper logMapper, SysOauthClientMapper clientMapper) {
		this.logMapper = logMapper;
		this.clientMapper = clientMapper;
	}

	@GetMapping("/page")
	public R<Page<SysOauthLog>> page(@RequestParam(defaultValue = "1") long pageNum,
									 @RequestParam(defaultValue = "10") long pageSize,
									 @RequestParam(required = false) Integer status,
									 @RequestParam(required = false) String clientId) {
		long num = PageBounds.num(pageNum);
		long size = PageBounds.size(pageSize);
		QueryWrapper query = QueryWrapper.create().orderBy("id", false);
		if (status != null) {
			query.and("status = ?", status);
		}
		if (!TenantContext.isPlatformSuperAdmin()) {
			List<String> tenantClients = clientMapper.selectListByQuery(QueryWrapper.create().select("client_id"))
				.stream().map(SysOauthClient::getClientId).filter(id -> id != null && !id.isBlank()).toList();
			if (tenantClients.isEmpty()) {
				return R.data(new Page<>(List.of(), num, size, 0));
			}
			if (clientId != null && !clientId.isBlank()) {
				if (!tenantClients.contains(clientId.trim())) {
					return R.data(new Page<>(List.of(), num, size, 0));
				}
				query.and("client_id = ?", clientId.trim());
			} else {
				query.in("client_id", tenantClients);
			}
		} else if (clientId != null && !clientId.isBlank()) {
			query.and("client_id = ?", clientId.trim());
		}
		Page<SysOauthLog> page = TenantContext.ignore(() ->
			logMapper.paginate(PageBounds.num(pageNum), PageBounds.size(pageSize), query));
		return R.data(page);
	}
}
