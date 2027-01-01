package com.mugsun.boot.track;

import com.mugsun.boot.common.constant.TrackConstants;
import com.mugsun.core.tool.exception.ServiceException;
import org.slf4j.LoggerFactory;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 有界临时文件。流式校验只看令牌类型，不把 mappings 或 sourcesContent 解码成整段字符串。 */
record TrackSourcemapUpload(Path path, long size, String digest) implements AutoCloseable {
	private static final JsonMapper JSON = JsonMapper.builder().build();

	static TrackSourcemapUpload read(MultipartFile file) {
		Path path = null;
		boolean ready = false;
		try {
			path = Files.createTempFile("track-map-", ".map");
			MessageDigest sha = MessageDigest.getInstance("SHA-256");
			long total = 0;
			try (var in = new DigestInputStream(file.getInputStream(), sha);
				 var out = Files.newOutputStream(path)) {
				byte[] chunk = new byte[16384];
				for (int n; (n = in.read(chunk)) != -1;) {
					total += n;
					if (total > TrackConstants.SOURCEMAP_MAX_BYTES) {
						throw new ServiceException("文件超过 20MB。请换一份更小的符号表");
					}
					out.write(chunk, 0, n);
				}
			}
			try (var input = Files.newInputStream(path); JsonParser parser = JSON.createParser(input)) {
				validate(parser);
			} catch (tools.jackson.core.JacksonException ex) {
				throw new ServiceException("这个文件不是合法的 JSON。请确认选的是构建产出的 .map");
			}
			ready = true;
			return new TrackSourcemapUpload(path, total, HexFormat.of().formatHex(sha.digest()));
		} catch (IOException ex) {
			throw new ServiceException("文件读取失败，请重新选择文件上传");
		} catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException(ex);
		} finally {
			if (path != null && !ready) {
				delete(path);
			}
		}
	}

	private static void validate(JsonParser parser) {
		boolean version = false;
		boolean sources = false;
		boolean mappings = false;
		if (parser.nextToken() == JsonToken.START_OBJECT) {
			while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
				String field = parser.currentName();
				JsonToken token = parser.nextToken();
				switch (field) {
					case "version" -> {
						if (version || token != JsonToken.VALUE_NUMBER_INT || parser.getIntValue() != 3) {
							throw invalid();
						}
						version = true;
					}
					case "sources" -> {
						if (sources || token != JsonToken.START_ARRAY) {
							throw invalid();
						}
						while (parser.nextToken() != JsonToken.END_ARRAY) {
							if (parser.currentToken() != JsonToken.VALUE_STRING) {
								throw invalid();
							}
						}
						sources = true;
					}
					case "mappings" -> {
						if (mappings || token != JsonToken.VALUE_STRING) {
							throw invalid();
						}
						mappings = true;
					}
					default -> parser.skipChildren();
				}
			}
		}
		if (!mappings) {
			throw new ServiceException("这个符号表缺少 mappings 字段。请确认选的是构建产出的 .map");
		}
		if (!version || !sources || parser.currentToken() != JsonToken.END_OBJECT
				|| parser.nextToken() != null) {
			throw invalid();
		}
	}

	private static ServiceException invalid() {
		return new ServiceException("请上传版本为 3 且包含 sources 数组和 mappings 字符串的符号表");
	}

	private static void delete(Path path) {
		try {
			Files.deleteIfExists(path);
		} catch (IOException ex) {
			LoggerFactory.getLogger(TrackSourcemapUpload.class).warn("符号表临时文件清理失败");
		}
	}

	@Override
	public void close() {
		delete(path);
	}
}
