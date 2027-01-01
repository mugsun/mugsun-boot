package com.mugsun.boot.track;

import org.dromara.x.file.storage.core.FileStorageService;
import org.dromara.x.file.storage.spring.SpringFileStorageProperties;

final class TrackStoragePaths {
	private TrackStoragePaths() {}

	/** FileStorage 接口没有统一的根路径方法。优先使用本地配置，其他适配器读取公开的 basePath 属性。 */
	static String basePath(FileStorageService fileStorageService, SpringFileStorageProperties properties,
						   String platform) {
		for (var config : properties.getLocalPlus()) {
			if (platform.equals(config.getPlatform())) {
				return java.util.Objects.toString(config.getBasePath(), "");
			}
		}
		var adapter = org.springframework.beans.PropertyAccessorFactory.forBeanPropertyAccess(
			fileStorageService.getFileStorage(platform));
		if (!adapter.isReadableProperty("basePath")) {
			throw new IllegalStateException("存储平台未提供可预留的对象根路径");
		}
		return java.util.Objects.toString(adapter.getPropertyValue("basePath"), "");
	}
}
