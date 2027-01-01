package com.mugsun.boot.app.dto;

import com.mugsun.boot.common.constant.FieldMaskConstants;
import com.mugsun.boot.common.mask.MaskField;

import java.util.List;

public record AppUserVO(
	long userId,
	String userName,
	String nickName,
	List<String> roles,
	List<String> permissions,
	String avatar,
	@MaskField(type = FieldMaskConstants.TYPE_USER_PHONE) String phone,
	String tenantId
) {
}
