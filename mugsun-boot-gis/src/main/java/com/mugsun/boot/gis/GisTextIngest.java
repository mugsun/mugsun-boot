package com.mugsun.boot.gis;

import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.tool.exception.ServiceException;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.PrecisionModel;
import org.locationtech.jts.io.WKTReader;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 非 JSON 入站：WKT / CSV / KML / GPX → 与 GeoJSON Feature 同构的 Map 列表。
 */
@Component
public class GisTextIngest {

	/*
	 * 标签里的属性段一律限长并用占有量词：不闭合的标签会让无上限的 [^>]* 从每个起点扫到文末再逐字回溯，
	 * 耗时随长度平方甚至三次方增长（BOOT-113）。占有量词不改变匹配结果：紧跟其后的字符本来就不在字符类里。
	 */
	private static final Pattern KML_COORD = Pattern.compile(
		"<coordinates[^>]{0,256}+>([^<]++)</coordinates>", Pattern.CASE_INSENSITIVE);
	private static final Pattern KML_NAME = Pattern.compile(
		"<name[^>]{0,256}+>([^<]*+)</name>", Pattern.CASE_INSENSITIVE);
	/** GPX 航点 / 轨迹点标签：先取出整段属性，再在里面分别找 lat、lon，属性先后顺序都认 */
	private static final Pattern GPX_POINT = Pattern.compile(
		"<(wpt|trkpt)\\s([^>]{0,256}+)>", Pattern.CASE_INSENSITIVE);
	private static final Pattern GPX_LAT = Pattern.compile(
		"(?:^|\\s)lat\\s*=\\s*[\"']([^\"']{1,64})[\"']", Pattern.CASE_INSENSITIVE);
	private static final Pattern GPX_LON = Pattern.compile(
		"(?:^|\\s)lon\\s*=\\s*[\"']([^\"']{1,64})[\"']", Pattern.CASE_INSENSITIVE);
	/** 行首的 WKT 几何关键字：用作多几何文本的切分点 */
	private static final Pattern WKT_HEAD = Pattern.compile(
		"(?im)(?=^[ \\t]*(?:MULTI)?(?:POINT|LINESTRING|POLYGON)\\b|^[ \\t]*GEOMETRYCOLLECTION\\b)");

	private final GeometryFactory factory = new GeometryFactory(new PrecisionModel(), 4326);
	private final GisGeometryCodec codec;

	public GisTextIngest(GisGeometryCodec codec) {
		this.codec = codec;
	}

	/** 解析结果：要素外带非致命警告（例如多段 WKT 里被跳过的坏块），供入站响应回显，不静默吞 */
	public record ParseResult(List<Map<String, Object>> features, List<String> warnings) {
	}

	public List<Map<String, Object>> parse(String raw) {
		return parseWithWarnings(raw).features();
	}

	public ParseResult parseWithWarnings(String raw) {
		if (raw == null) {
			return new ParseResult(List.of(), List.of());
		}
		if (raw.length() > GisConstants.TEXT_MAX_CHARS) {
			throw new ServiceException(GisConstants.MSG_TEXT_TOO_LARGE);
		}
		String text = raw.trim();
		if (text.isEmpty()) {
			return new ParseResult(List.of(), List.of());
		}
		String lower = text.toLowerCase(Locale.ROOT);
		if (looksWkt(text)) {
			return wkt(text);
		}
		if (lower.contains("<kml") || lower.contains("<placemark")) {
			return new ParseResult(kml(text), List.of());
		}
		if (lower.contains("<gpx") || lower.contains("<wpt") || lower.contains("<trkpt")) {
			return new ParseResult(gpx(text), List.of());
		}
		if (looksCsv(text)) {
			return new ParseResult(csv(text), List.of());
		}
		return new ParseResult(List.of(), List.of());
	}

	private static boolean looksWkt(String text) {
		String head = text.length() > 24 ? text.substring(0, 24).toUpperCase(Locale.ROOT) : text.toUpperCase(Locale.ROOT);
		return head.startsWith("POINT") || head.startsWith("LINESTRING") || head.startsWith("POLYGON")
			|| head.startsWith("MULTIPOINT") || head.startsWith("MULTILINESTRING") || head.startsWith("MULTIPOLYGON")
			|| head.startsWith("GEOMETRYCOLLECTION");
	}

	private static boolean looksCsv(String text) {
		String first = text.lines().findFirst().orElse("");
		String low = first.toLowerCase(Locale.ROOT);
		return (low.contains("lon") || low.contains("lng") || low.contains("longitude") || low.contains("x"))
			&& (low.contains("lat") || low.contains("latitude") || low.contains("y"));
	}

	/**
	 * 一段文本里可以有多个 WKT：每行一个。WKTReader 只认第一个几何，所以先按行首的
	 * 几何关键字切块，再逐块解析——跨行书写的单个几何不会被切开（续行以坐标开头）。
	 */
	private ParseResult wkt(String text) {
		WKTReader reader = new WKTReader(factory);
		List<Map<String, Object>> out = new ArrayList<>();
		int skipped = 0;
		for (String chunk : WKT_HEAD.split(text)) {
			String one = chunk.trim();
			if (one.isEmpty()) {
				continue;
			}
			try {
				Geometry geom = reader.read(one);
				if (geom == null || geom.isEmpty()) {
					skipped++;
					continue;
				}
				Map<String, Object> props = new LinkedHashMap<>();
				props.put("name", geom.getGeometryType());
				props.put("kind", kindOf(geom));
				out.add(codec.toFeature(geom, props, null));
			} catch (Exception ignored) {
				// 单块解析不了就跳过，别拖累其它几何——但要计数回显，不能静默少要素还报成功
				skipped++;
			}
		}
		List<String> warnings = skipped > 0 && !out.isEmpty()
			? List.of(I18n.get("有 {0} 段无法解析，已跳过。保存后请核对要素数量", skipped))
			: List.of();
		return new ParseResult(out, warnings);
	}

	private List<Map<String, Object>> csv(String text) {
		List<String> lines = text.lines().filter(s -> !s.isBlank()).toList();
		if (lines.size() < 2) {
			return List.of();
		}
		char sep = lines.get(0).contains("\t") ? '\t' : ',';
		String[] head = split(lines.get(0), sep);
		int lon = indexOf(head, "lon", "lng", "longitude", "x");
		int lat = indexOf(head, "lat", "latitude", "y");
		if (lon < 0 || lat < 0) {
			return List.of();
		}
		List<Map<String, Object>> out = new ArrayList<>();
		for (int i = 1; i < lines.size(); i++) {
			String[] cols = split(lines.get(i), sep);
			if (cols.length <= Math.max(lon, lat)) {
				continue;
			}
			try {
				double x = Double.parseDouble(cols[lon].trim());
				double y = Double.parseDouble(cols[lat].trim());
				Map<String, Object> props = new LinkedHashMap<>();
				for (int c = 0; c < Math.min(head.length, cols.length); c++) {
					if (c == lon || c == lat) {
						continue;
					}
					String key = head[c].trim();
					if (!key.isEmpty()) {
						props.put(key, cols[c].trim());
					}
				}
				props.putIfAbsent("name", I18n.translate("点"));
				props.put("kind", "point");
				Geometry pt = factory.createPoint(new Coordinate(x, y));
				out.add(codec.toFeature(pt, props, null));
			} catch (NumberFormatException ignored) {
				// skip row
			}
		}
		return out;
	}

	private static final Pattern KML_PLACEMARK_HEAD = Pattern.compile("<placemark\\b", Pattern.CASE_INSENSITIVE);

	private List<Map<String, Object>> kml(String text) {
		List<Map<String, Object>> out = new ArrayList<>();
		// 按 Placemark 成对取自己的 name 与 coordinates：此前 name 只取全文第一个，
		// 多个地标时后面的全套上第一个名字再加序号（景山公园、北海公园会变成景山公园、景山公园-2）
		List<String> segments = new ArrayList<>();
		Matcher heads = KML_PLACEMARK_HEAD.matcher(text);
		int from = -1;
		while (heads.find()) {
			if (from >= 0) {
				segments.add(text.substring(from, heads.start()));
			}
			from = heads.start();
		}
		if (from >= 0) {
			segments.add(text.substring(from));
		}
		if (segments.isEmpty()) {
			segments.add(text);
		}
		Map<String, Integer> usedNames = new LinkedHashMap<>();
		for (String segment : segments) {
			Matcher coord = KML_COORD.matcher(segment);
			if (!coord.find()) {
				continue;
			}
			Geometry geom = parseCoordBlock(coord.group(1), geometryTagBefore(segment, coord.start()));
			if (geom == null || geom.isEmpty()) {
				continue;
			}
			String baseName = "KML";
			Matcher name = KML_NAME.matcher(segment);
			if (name.find() && !name.group(1).trim().isEmpty()) {
				baseName = name.group(1).trim();
			}
			int seen = usedNames.merge(baseName, 1, Integer::sum);
			Map<String, Object> props = new LinkedHashMap<>();
			props.put("name", seen == 1 ? baseName : baseName + "-" + seen);
			props.put("kind", kindOf(geom));
			out.add(codec.toFeature(geom, props, null));
		}
		return out;
	}

	/** coordinates 之前最近的几何标签（point/linestring/polygon），没有为 null */
	private static String geometryTagBefore(String segment, int coordStart) {
		String head = segment.substring(0, coordStart).toLowerCase(Locale.ROOT);
		int point = head.lastIndexOf("<point");
		int line = head.lastIndexOf("<linestring");
		int polygon = head.lastIndexOf("<polygon");
		int nearest = Math.max(point, Math.max(line, polygon));
		if (nearest < 0) {
			return null;
		}
		if (nearest == polygon) {
			return "polygon";
		}
		return nearest == line ? "linestring" : "point";
	}

	private static final Pattern GPX_TRKSEG_HEAD = Pattern.compile("<trkseg\\b[^>]{0,256}+>", Pattern.CASE_INSENSITIVE);

	private List<Map<String, Object>> gpx(String text) {
		List<Map<String, Object>> out = new ArrayList<>();
		// 航点独立成要素（与轨迹段无关，全文扫一遍）
		Matcher tag = GPX_POINT.matcher(text);
		while (tag.find()) {
			if (!"wpt".equalsIgnoreCase(tag.group(1))) {
				continue;
			}
			Coordinate c = gpxCoordinate(tag.group(2));
			if (c == null) {
				continue;
			}
			Map<String, Object> props = new LinkedHashMap<>();
			props.put("name", I18n.translate("航点"));
			props.put("kind", "point");
			out.add(codec.toFeature(factory.createPoint(c), props, null));
		}
		// 每个 trkseg 单独成一条线：此前各段按出现顺序拼成一条折线，多段之间凭空多出一条没走过的边。
		// 没有 trkseg 标签的宽松文本（直接一串 trkpt）按整段一条处理，与旧行为兼容；不足 2 点的段丢掉不报错
		List<String> segments = new ArrayList<>();
		Matcher segs = GPX_TRKSEG_HEAD.matcher(text);
		int from = -1;
		while (segs.find()) {
			if (from >= 0) {
				segments.add(text.substring(from, segs.start()));
			}
			from = segs.end();
		}
		if (from >= 0) {
			segments.add(text.substring(from));
		}
		if (segments.isEmpty()) {
			segments.add(text);
		}
		int trackIdx = 0;
		for (String segment : segments) {
			List<Coordinate> track = new ArrayList<>();
			Matcher pt = GPX_POINT.matcher(segment);
			while (pt.find()) {
				if (!"trkpt".equalsIgnoreCase(pt.group(1))) {
					continue;
				}
				Coordinate c = gpxCoordinate(pt.group(2));
				if (c != null) {
					track.add(c);
				}
			}
			if (track.size() < 2) {
				continue;
			}
			trackIdx++;
			Map<String, Object> props = new LinkedHashMap<>();
			props.put("name", trackIdx == 1 ? I18n.translate("轨迹") : I18n.translate("轨迹") + "-" + trackIdx);
			props.put("kind", "line");
			out.add(codec.toFeature(factory.createLineString(track.toArray(Coordinate[]::new)), props, null));
		}
		return out;
	}

	/** 标签属性段里的 lat / lon；缺一个或不是数字返回 null，这个点跳过 */
	private static Coordinate gpxCoordinate(String attrs) {
		Matcher lat = GPX_LAT.matcher(attrs);
		Matcher lon = GPX_LON.matcher(attrs);
		if (!lat.find() || !lon.find()) {
			return null;
		}
		try {
			return new Coordinate(Double.parseDouble(lon.group(1).trim()), Double.parseDouble(lat.group(1).trim()));
		} catch (NumberFormatException e) {
			return null;
		}
	}

	private Geometry parseCoordBlock(String raw) {
		return parseCoordBlock(raw, null);
	}

	/**
	 * 按父级几何标签定类型（标签决定类型，不看坐标首尾）：闭合的线不再被当多边形，
	 * 没重复首点的多边形环由这里补上闭合点。无标签时退回旧启发式（首尾相同且 >=4 点当多边形）。
	 */
	private Geometry parseCoordBlock(String raw, String geometryTag) {
		String[] tuples = raw.trim().split("\\s+");
		List<Coordinate> pts = new ArrayList<>();
		for (String tuple : tuples) {
			String[] p = tuple.split(",");
			if (p.length < 2) {
				continue;
			}
			try {
				pts.add(new Coordinate(Double.parseDouble(p[0]), Double.parseDouble(p[1])));
			} catch (NumberFormatException ignored) {
				// skip
			}
		}
		if (pts.isEmpty()) {
			return null;
		}
		if ("point".equals(geometryTag) || pts.size() == 1) {
			return factory.createPoint(pts.get(0));
		}
		if ("polygon".equals(geometryTag)) {
			if (!pts.get(0).equals2D(pts.get(pts.size() - 1))) {
				pts.add(new Coordinate(pts.get(0)));
			}
			return pts.size() >= 4
				? factory.createPolygon(factory.createLinearRing(pts.toArray(Coordinate[]::new)))
				: factory.createLineString(pts.toArray(Coordinate[]::new));
		}
		if ("linestring".equals(geometryTag)) {
			return factory.createLineString(pts.toArray(Coordinate[]::new));
		}
		Coordinate first = pts.get(0);
		Coordinate last = pts.get(pts.size() - 1);
		if (pts.size() >= 4 && first.equals2D(last)) {
			return factory.createPolygon(factory.createLinearRing(pts.toArray(Coordinate[]::new)));
		}
		return factory.createLineString(pts.toArray(Coordinate[]::new));
	}

	private static String[] split(String line, char sep) {
		return line.split(String.valueOf(sep), -1);
	}

	private static int indexOf(String[] head, String... keys) {
		for (int i = 0; i < head.length; i++) {
			String h = head[i].trim().toLowerCase(Locale.ROOT);
			for (String key : keys) {
				if (h.equals(key)) {
					return i;
				}
			}
		}
		return -1;
	}

	private static String kindOf(Geometry geom) {
		String t = geom.getGeometryType();
		if (t.contains("Point")) {
			return "point";
		}
		if (t.contains("Line")) {
			return "line";
		}
		return "polygon";
	}
}
