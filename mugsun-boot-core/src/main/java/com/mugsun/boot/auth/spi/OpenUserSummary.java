package com.mugsun.boot.auth.spi;

/**
 * 开放接口返回的用户非敏感基础信息。
 */
public record OpenUserSummary(String username, String nickname) {
}
