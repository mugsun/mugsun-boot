package com.mugsun.boot.ai.support;

import com.mugsun.boot.common.i18n.StoredSentence;
import org.apache.tika.exception.TikaException;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.sax.BodyContentHandler;
import org.springframework.stereotype.Component;
import org.xml.sax.SAXException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * 用 Apache Tika 从 PDF/DOCX/PPTX 字节抽纯文本。不做 OCR；空文或解析异常返回失败原因。
 * 已校验白名单后会带 {@link TikaCoreProperties#CONTENT_TYPE_USER_OVERRIDE}，
 * 避免个别环境下 Zip 探测器对 PDF 误抛 ArchiveException。
 */
@Component
public class AiDocumentTextExtractor {

	/** 单文档抽文上限：约 20MB 文本缓冲，防止畸形文件撑爆内存 */
	private static final int WRITE_LIMIT = 20 * 1024 * 1024;

	/**
	 * @return 非空正文；失败返回 null（reasonOut[0] 写入可读原因）。原因会被存进资料记录，所以给的是原句，
	 * 要给人看时用 {@link StoredSentence#render} 按读的人的语言拼出来
	 */
	public String extractOrNull(byte[] bytes, String filename, String mime, String[] reasonOut) {
		if (bytes == null || bytes.length == 0) {
			if (reasonOut != null && reasonOut.length > 0) {
				reasonOut[0] = "文件是空的。请换一份有正文的资料再上传";
			}
			return null;
		}
		try {
			String text = extract(bytes, filename, mime);
			if (text == null || text.isBlank()) {
				if (reasonOut != null && reasonOut.length > 0) {
					reasonOut[0] = "没从文件里抽出正文。可能是扫描件或空文档，当前不支持 OCR";
				}
				return null;
			}
			return text;
		} catch (Exception e) {
			if (reasonOut != null && reasonOut.length > 0) {
				String msg = e.getMessage();
				reasonOut[0] = (msg == null || msg.isBlank())
					? "文件解析失败。请确认是可用的 PDF / DOCX / PPTX"
					: StoredSentence.pack("文件解析失败：{0}", msg);
			}
			return null;
		}
	}

	/** 抽文成功返回正文；失败抛 IOException / TikaException / SAXException */
	public String extract(byte[] bytes, String filename, String mime)
		throws IOException, TikaException, SAXException {
		String effectiveMime = mime;
		if (effectiveMime == null || effectiveMime.isBlank()) {
			String ext = AiKbDocumentTypes.extOf(filename);
			if (AiKbDocumentTypes.ALLOWED_EXT.contains(ext)) {
				effectiveMime = AiKbDocumentTypes.mimeOf(ext);
			}
		}
		// 审计核-23：不依赖 Tika 版本默认的外部实体策略——XML/OOXML 里出现 DOCTYPE 声明直接拒绝解析
		// （正常 Office 文档部件从不需要 DTD；带 DTD 的就是冲着 XXE 来的）
		if (containsDoctype(bytes)) {
			throw new IOException("文档包含 DTD 声明，已拒绝解析");
		}
		AutoDetectParser parser = new AutoDetectParser();
		BodyContentHandler handler = new BodyContentHandler(WRITE_LIMIT);
		Metadata metadata = new Metadata();
		if (filename != null && !filename.isBlank()) {
			metadata.set(TikaCoreProperties.RESOURCE_NAME_KEY, filename);
		}
		if (effectiveMime != null && !effectiveMime.isBlank()) {
			metadata.set(Metadata.CONTENT_TYPE, effectiveMime);
			metadata.set(TikaCoreProperties.CONTENT_TYPE_USER_OVERRIDE, effectiveMime);
		}
		ParseContext context = new ParseContext();
		try (InputStream in = new ByteArrayInputStream(bytes)) {
			parser.parse(in, handler, metadata, context);
		}
		String text = handler.toString();
		return text == null ? "" : text.replace('\u0000', ' ').trim();
	}

	/** 扫描字节（OOXML 包则解压看 XML 部件）里有没有不区分大小写的 {@code <!DOCTYPE} */
	private static boolean containsDoctype(byte[] bytes) {
		if (bytes.length >= 2 && bytes[0] == 'P' && bytes[1] == 'K') {
			try (java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(new ByteArrayInputStream(bytes))) {
				java.util.zip.ZipEntry entry;
				byte[] buf = new byte[8192];
				while ((entry = zip.getNextEntry()) != null) {
					String name = entry.getName().toLowerCase(java.util.Locale.ROOT);
					if (!(name.endsWith(".xml") || name.endsWith(".rels") || name.endsWith(".vml"))) {
						continue;
					}
					// 只看每部件前 256KiB：DOCTYPE 必在 XML 声明之后不久，超限部分不读防解压炸弹
					int budget = 256 * 1024;
					java.io.ByteArrayOutputStream part = new java.io.ByteArrayOutputStream();
					int n;
					while (budget > 0 && (n = zip.read(buf, 0, Math.min(buf.length, budget))) > 0) {
						part.write(buf, 0, n);
						budget -= n;
					}
					if (indexOfDoctype(part.toByteArray()) >= 0) {
						return true;
					}
				}
				return false;
			} catch (IOException ignored) {
				// 不是合法 zip 时回退到对原始字节的扫描
				return indexOfDoctype(bytes) >= 0;
			}
		}
		int limit = Math.min(bytes.length, 512 * 1024);
		return indexOfDoctype(bytes, limit) >= 0;
	}

	private static int indexOfDoctype(byte[] data) {
		return indexOfDoctype(data, data.length);
	}

	private static int indexOfDoctype(byte[] data, int limit) {
		String needle = "<!doctype";
		for (int i = 0; i + needle.length() <= limit; i++) {
			boolean match = true;
			for (int j = 0; j < needle.length(); j++) {
				if (Character.toLowerCase((char) data[i + j]) != needle.charAt(j)) {
					match = false;
					break;
				}
			}
			if (match) {
				return i;
			}
		}
		return -1;
	}
}
