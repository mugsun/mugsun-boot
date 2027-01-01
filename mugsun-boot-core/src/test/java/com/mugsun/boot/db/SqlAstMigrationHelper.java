package com.mugsun.boot.db;

import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.alter.Alter;
import net.sf.jsqlparser.statement.alter.AlterExpression;
import net.sf.jsqlparser.statement.alter.AlterOperation;
import net.sf.jsqlparser.statement.create.index.CreateIndex;
import net.sf.jsqlparser.statement.create.table.ColDataType;
import net.sf.jsqlparser.statement.create.table.ColumnDefinition;
import net.sf.jsqlparser.statement.create.table.CreateTable;
import net.sf.jsqlparser.statement.create.table.Index;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.PlainSelect;
import org.flywaydb.core.api.MigrationVersion;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** 迁移脚本只做词法切分和方言适配。表、列、约束、键和谓词从 JSqlParser AST 读取。 */
final class SqlAstMigrationHelper {
	static final List<String> MAIN = List.of("migration", "migration-mysql", "migration-dm",
		"migration-og", "migration-oracle", "migration-sqlserver");
	static final List<String> TRACK = List.of("migration", "migration-mysql");

	enum Nullability { REQUIRED, NULLABLE, UNCHANGED }

	record Field(String table, ColumnDefinition column, AlterOperation operation) {
		String name() {
			return id(column.getColumnName());
		}

		String key() {
			return table + "." + name();
		}

		List<String> specs() {
			return column.getColumnSpecs() == null ? List.of() : column.getColumnSpecs().stream()
				.map(s -> s.toUpperCase(Locale.ROOT)).toList();
		}

		String typeName() {
			return column.getColDataType().getDataType().split("[ (]", 2)[0];
		}

		boolean wideEnough() {
			// 5.2 内建 VARCHAR/NVARCHAR 将精度存于 dataType，VARCHAR2 使用 argumentsStringList。
			ColDataType type = column.getColDataType();
			List<String> args = type.getArgumentsStringList();
			if (!typeName().matches("(?i)N?VARCHAR2?")) {
				return false;
			}
			// Oracle 的 255 CHAR / 255 BYTE 在 AST 中均为单个参数。
			if (args != null && args.size() != 1) {
				return false;
			}
			Matcher width = args == null ? INLINE_WIDTH.matcher(type.getDataType())
				: ARGUMENT_WIDTH.matcher(args.getFirst().strip());
			return width.matches() && Integer.parseInt(width.group(1)) >= 255;
		}

		Nullability nullability() {
			List<String> tokens = specs();
			if (Collections.indexOfSubList(tokens, List.of("DROP", "NOT", "NULL")) >= 0) {
				return Nullability.NULLABLE;
			}
			if (Collections.indexOfSubList(tokens, List.of("NOT", "NULL")) >= 0) {
				return Nullability.REQUIRED;
			}
			for (int i = 0; i < tokens.size(); i++) {
				if (tokens.get(i).equals("NULL") && (i == 0 || !tokens.get(i - 1).equals("DEFAULT"))) {
					return Nullability.NULLABLE;
				}
			}
			return Nullability.UNCHANGED;
		}

		boolean required() {
			return nullability() == Nullability.REQUIRED;
		}

		boolean declaresType() {
			// 5.2 把 ALTER COLUMN ... SET NOT NULL 的 SET 放在类型位置，DROP NOT NULL 没有类型。
			return column.getColDataType() != null && !"SET".equalsIgnoreCase(column.getColDataType().getDataType());
		}

		boolean emptyDefault() {
			List<String> tokens = specs();
			int pos = tokens.indexOf("DEFAULT");
			if (pos < 0) {
				return false;
			}
			// 括号可与字面量合并，也可各占一个 token。只剥离成对括号，保留引号内的空格。
			int depth = 0;
			boolean empty = false;
			for (int i = pos + 1; i < tokens.size(); i++) {
				String part = tokens.get(i).strip();
				while (!empty && part.startsWith("(")) {
					depth++;
					part = part.substring(1).stripLeading();
				}
				if (!empty && !part.isEmpty()) {
					if (!part.startsWith("''") && !part.startsWith("N''")) {
						return false;
					}
					empty = true;
					part = part.substring(part.startsWith("N") ? 3 : 2).stripLeading();
				}
				while (empty && depth > 0 && part.startsWith(")")) {
					depth--;
					part = part.substring(1).stripLeading();
				}
				if (!part.isEmpty()) {
					return false;
				}
				if (empty && depth == 0) {
					return true;
				}
			}
			return false;
		}
	}

	record IndexAst(CreateIndex statement, List<Expression> keys, Expression filter) {
		String table() {
			return id(statement.getTable().getName());
		}

		String name() {
			return id(statement.getIndex().getName());
		}

		boolean unique() {
			return "UNIQUE".equalsIgnoreCase(statement.getIndex().getType());
		}
	}

	// fields 保留原始 DDL 顺序，避免把后续 CREATE 的列声明提前到 ALTER 之前。
	record Script(String source, List<CreateTable> tables, List<Alter> alters, List<IndexAst> indexes, List<Field> fields) {
		Script(String source) {
			this(source, new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
		}
	}

	record Migration(String dialect, boolean track, Script script) {}

	static List<Migration> migrations() {
		return Baselines.ALL;
	}

	// 同一个测试 JVM 只解析一次，合成 SQL 则始终走相同的解析入口。
	private static class Baselines {
		static final List<Migration> ALL = read();

		private static List<Migration> read() {
			Path root = Path.of("").toAbsolutePath().normalize();
			while (root != null && !Files.isDirectory(root.resolve("mugsun-boot-core"))) {
				root = root.getParent();
			}
			if (root == null) {
				throw new IllegalStateException("找不到 mugsun-boot 仓库根目录");
			}
			List<Migration> result = new ArrayList<>();
			for (boolean track : List.of(false, true)) {
				Path db = root.resolve(track ? "mugsun-boot-track/src/main/resources/db/track"
					: "mugsun-boot-core/src/main/resources/db");
				for (String dir : track ? TRACK : MAIN) {
					try (var files = Files.list(db.resolve(dir))) {
						var paths = files.filter(Files::isRegularFile)
							.filter(p -> p.toString().toLowerCase(Locale.ROOT).endsWith(".sql"))
							.sorted(Comparator.comparing(Baselines::version)).toList();
						if (paths.isEmpty()) {
							throw new AssertionError("缺少迁移脚本 " + db.resolve(dir));
						}
						for (Path file : paths) {
							Script script = parse(root.relativize(file).toString(), Files.readString(file));
							result.add(new Migration(dir, track, script));
						}
					}
					catch (IOException e) {
						throw new UncheckedIOException(e);
					}
				}
			}
			return List.copyOf(result);
		}

		private static MigrationVersion version(Path path) {
			String file = path.getFileName().toString();
			int end = file.indexOf("__");
			return end > 1 && (file.startsWith("V") || file.startsWith("T"))
				? MigrationVersion.fromVersion(file.substring(1, end))
				: MigrationVersion.LATEST;
		}
	}

	static String id(String name) {
		String value = name.strip();
		if (value.startsWith("\"") || value.startsWith("`") || value.startsWith("[")) {
			value = value.substring(1, value.length() - 1);
		}
		return value.toLowerCase(Locale.ROOT);
	}

	private static final String WIDTH = "(\\d+)(?:\\s+(?:CHAR|BYTE))?";
	private static final Pattern ARGUMENT_WIDTH = Pattern.compile(WIDTH, Pattern.CASE_INSENSITIVE);
	private static final Pattern INLINE_WIDTH = Pattern.compile("(?i)N?VARCHAR2?\\s*\\(" + WIDTH + "\\)");
	private static final Pattern ADD_INDEX = Pattern.compile("(?is)^ALTER\\s+TABLE\\s+(\\w+)\\s+"
		+ "(?:DROP\\s+INDEX\\s+\\w+\\s*,\\s*)?ADD\\s+UNIQUE\\s+INDEX\\s+(\\w+)\\s*(\\(.*\\))$");
	private static final Pattern NAMED_DEFAULT = Pattern.compile("(?is)^(ALTER\\s+TABLE\\s+\\w+)\\s+ADD\\s+CONSTRAINT"
		+ "\\s+\\w+\\s+DEFAULT\\s+([0-9]+)\\s+FOR\\s+(\\w+)$");
	private static final Pattern DYNAMIC_DROP = Pattern.compile("(?i)N'(ALTER\\s+TABLE\\s+\\w+\\s+DROP\\s+CONSTRAINT\\s+)'"
		+ "\\s*\\+\\s*QUOTENAME\\(@\\w+\\)");
	private static final String QUOTED = "'(?:[^']++|'')*+'|\"(?:[^\"]++|\"\")*+\"|`[^`]*`|\\[[^\\]]*\\]";
	private static final Pattern COMMENTS = Pattern.compile(QUOTED + "|--[^\\r\\n]*|/\\*[\\s\\S]*?\\*/");
	// 先宽匹配候选，再按支持的方言词法分类。未知修饰词也必须进入 accept 并报错。
	private static final Pattern TABLE_HEAD = Pattern.compile("(?i)^CREATE\\s+(?:OR\\s+REPLACE\\s+)?"
		+ "(?:(?:(?:GLOBAL|LOCAL)\\s+)?TEMP(?:ORARY)?\\s+|UNLOGGED\\s+)?TABLE\\b");
	private static final Pattern INDEX_HEAD = Pattern.compile("(?i)^CREATE\\s+(?<unique>UNIQUE\\s+)?"
		+ "(?:(?:CLUSTERED|NONCLUSTERED|BITMAP|CONCURRENTLY)\\s+)?INDEX\\b(?:\\s+CONCURRENTLY\\b)?");
	private static final Pattern ALTER_HEAD = Pattern.compile("(?i)^ALTER\\s+TABLE\\b");
	private static final Pattern TOKEN = Pattern.compile("(?im)"
		+ "(?<dynamic>\\bEXECUTE\\s+(?:IMMEDIATE\\s+|format\\s*\\(\\s*)?)(?=')"
		+ "|(?<quoted>" + QUOTED + ")"
		+ "|(?<ddl>\\b(?:CREATE\\s+(?:[\\w$]+\\s+)*?(?:INDEX|TABLE)|ALTER\\s+TABLE)\\b)"
		+ "|(?<end>;|^[\\t ]*GO[\\t ]*$|\\$\\w*\\$)");
	private static final Pattern PARTITION = Pattern.compile(
		"(?is)\\s+PARTITION\\s+OF\\s+(\\w+)\\s+(?:DEFAULT|FOR VALUES FROM \\(%L\\) TO \\(%L\\))(?:\\s+WITH\\s*\\(fillfactor\\s*=\\s*100\\))?$");
	private static final Pattern INDEX_TOKEN = Pattern.compile("(?i)" + QUOTED + "|\\(|\\)|\\bWHERE\\b");
	// JSqlParser 5.2 将逗号后的 key VARCHAR(n) 当作 MySQL 表内 KEY 索引。仅给这个歧义标识符加引号。
	private static final Pattern KEY = Pattern.compile("(?i)" + QUOTED
		+ "|\\b(?<col>key)(?=\\s+(?:N?VARCHAR2?|CHAR|BIGINT|INT|TEXT)\\b)");

	private final ExecutorService executor;
	private final Script script;

	private SqlAstMigrationHelper(String source, ExecutorService executor) {
		this.executor = executor;
		this.script = new Script(source);
	}

	static Script parse(String source, String sql) {
		try (var executor = Executors.newSingleThreadExecutor()) {
			SqlAstMigrationHelper parser = new SqlAstMigrationHelper(source, executor);
			parser.scan(sql, 1);
			return parser.script;
		}
	}

	// 只在引号外识别分隔符。DO、BEGIN、IF 等外壳里的 DDL 也进入解析器，包括 EXECUTE 的字符串。
	private void scan(String sql, int firstLine) {
		String clean = COMMENTS.matcher(sql).replaceAll(m -> {
			String token = m.group();
			return token.startsWith("--") || token.startsWith("/*")
				? Matcher.quoteReplacement(token.replaceAll("[^\\r\\n]", " ")) : Matcher.quoteReplacement(token);
		});
		// SQL Server 使用 QUOTENAME 拼接运行时查询出的默认约束名。
		clean = DYNAMIC_DROP.matcher(clean).replaceAll("$1dynamic_constraint");
		Matcher tokens = TOKEN.matcher(clean);
		int start = -1;
		int line = firstLine;
		int cursor = 0;
		int ddlLine = line;
		boolean dynamic = false;
		while (tokens.find()) {
			for (; cursor < tokens.start(); cursor++) {
				if (clean.charAt(cursor) == '\n') {
					line++;
				}
			}
			if (tokens.group("dynamic") != null) {
				dynamic = true;
			}
			else if (tokens.group("quoted") != null) {
				if (dynamic) {
					String value = tokens.group();
					scan(value.substring(1, value.length() - 1).replace("''", "'").replace("%I", "dynamic_table"), line);
					dynamic = false;
				}
			}
			else if (tokens.group("ddl") != null) {
				if (start != -1) {
					throw new AssertionError(script.source + ":" + ddlLine + " DDL 缺少分隔符");
				}
				start = tokens.start();
				ddlLine = line;
			}
			else if (start != -1) {
				accept(clean.substring(start, tokens.start()).strip(), ddlLine);
				start = -1;
			}
		}
		if (start != -1) {
			accept(clean.substring(start).strip(), ddlLine);
		}
	}

	private Statement statement(String sql) throws JSQLParserException {
		return CCJSqlParserUtil.parse(sql, executor, p -> p.withSquareBracketQuotation(true));
	}

	private void accept(String sql, int line) {
		try {
			Matcher indexHead = INDEX_HEAD.matcher(sql);
			if (indexHead.find()) {
				String prefix = indexHead.group("unique") == null ? "CREATE INDEX" : "CREATE UNIQUE INDEX";
				script.indexes.add(index(indexHead.replaceFirst(prefix)));
				return;
			}
			Matcher tableHead = TABLE_HEAD.matcher(sql);
			if (tableHead.find()) {
				sql = tableHead.replaceFirst("CREATE TABLE");
			}
			else if (!ALTER_HEAD.matcher(sql).find()) {
				throw new IllegalArgumentException("无法识别的建表或索引修饰词");
			}
			// 子分区继承父表列；保留表名和父表引用。分区键和物理存储选项不改变列声明。
			String ddl = PARTITION.matcher(sql).replaceFirst(" AS SELECT * FROM $1")
				.replaceFirst("(?is)\\s+PARTITION\\s+BY\\s+RANGE\\s*\\(\\w+\\)$", "");
			ddl = KEY.matcher(ddl).replaceAll(m -> Matcher.quoteReplacement(
				m.group("col") == null ? m.group() : "\"key\""));
			// SQL Server 命名 DEFAULT 与 MySQL ALTER 内的函数索引。
			ddl = NAMED_DEFAULT.matcher(ddl).replaceFirst("$1 ALTER COLUMN $3 SET DEFAULT $2");
			Matcher addIndex = ADD_INDEX.matcher(ddl);
			IndexAst prepared = null;
			if (addIndex.matches()) {
				prepared = index("CREATE UNIQUE INDEX " + addIndex.group(2) + " ON "
					+ addIndex.group(1) + " " + addIndex.group(3));
				ddl = ddl.substring(0, addIndex.start(3)) + "("
					+ String.join(", ", prepared.statement().getIndex().getColumnsNames()) + ")";
			}
			switch (statement(ddl)) {
				case CreateTable table -> {
					if (table.getColumnDefinitions() == null && table.getSelect() == null) {
						throw new IllegalArgumentException("CREATE TABLE 缺少列定义");
					}
					script.tables.add(table);
					columns(table.getTable(), table.getColumnDefinitions(), null);
					if (table.getIndexes() != null) {
						for (Index constraint : table.getIndexes()) {
							tableConstraint(table.getTable(), constraint);
						}
					}
				}
				case Alter alter -> {
					script.alters.add(alter);
					for (AlterExpression action : alter.getAlterExpressions()) {
						if (action.getOperation() == AlterOperation.UNSPECIFIC) {
							throw new IllegalArgumentException("未解析的 ALTER TABLE 子句");
						}
						alterAction(alter.getTable(), action, prepared);
					}
				}
				default -> throw new IllegalArgumentException("DDL AST 类型不匹配");
			}
		}
		catch (JSQLParserException | RuntimeException e) {
			String detail = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
			throw new AssertionError(script.source + ":" + line + " DDL 解析失败 "
				+ sql.split("\\s+", 3)[0] + " " + detail.lines().findFirst().orElse(""), e);
		}
	}

	private void alterAction(Table table, AlterExpression action, IndexAst prepared) {
		columns(table, action.getColDataTypeList(), action.getOperation());
		if (action.getColumnDropNotNullList() != null) {
			for (var drop : action.getColumnDropNotNullList()) {
				ColumnDefinition column = new ColumnDefinition();
				column.setColumnName(drop.getColumnName());
				column.setColumnSpecs(List.of("DROP", "NOT", "NULL"));
				script.fields.add(new Field(id(table.getName()), column, action.getOperation()));
			}
		}
		if (action.getOperation() != AlterOperation.ADD) {
			return;
		}
		if (prepared != null) {
			// MySQL ADD UNIQUE INDEX 的原始函数表达式已由 index() 解析，不再记录占位键。
			script.indexes.add(prepared);
		}
		else if (action.getIndex() != null) {
			tableConstraint(table, action.getIndex());
		}
		else if (action.getUkColumns() != null) {
			unique(table, action.getUkName(), action.getUkColumns());
		}
	}

	private void columns(Table table, List<? extends ColumnDefinition> definitions, AlterOperation operation) {
		if (definitions == null) {
			return;
		}
		for (ColumnDefinition column : definitions) {
			Field field = new Field(id(table.getName()), column, operation);
			script.fields.add(field);
			List<String> specs = field.specs();
			int pos = specs.indexOf("UNIQUE");
			if (pos >= 0 && !specs.contains("PRIMARY")) {
				String name = pos >= 2 && specs.get(pos - 2).equals("CONSTRAINT")
					? column.getColumnSpecs().get(pos - 1) : "__inline_unique";
				unique(table, name, List.of(column.getColumnName()));
			}
		}
	}

	private void tableConstraint(Table table, Index index) {
		// 5.2 的 NamedConstraint 用 UNIQUE，MySQL 的 Index 用 UNIQUE KEY。
		if (index.getType() != null && index.getType().matches("(?i)UNIQUE(?: KEY| INDEX)?")) {
			unique(table, index.getName(), index.getColumnsNames());
		}
	}

	private void unique(Table table, String name, List<String> columns) {
		if (columns == null || columns.isEmpty()) {
			throw new IllegalArgumentException("唯一约束缺少键列");
		}
		Index index = new Index().withType("UNIQUE").withName(name == null ? "__unique" : name)
			.withColumnsNames(columns);
		CreateIndex create = new CreateIndex().withTable(table).withIndex(index);
		script.indexes.add(new IndexAst(create, columns.stream().<Expression>map(Column::new).toList(), null));
	}

	// 5.2 的 Index 只接收列名，复合 WHERE 也无法完整保留。用 ORDER BY 解析表达式键，
	// 以一一对应的占位列交回 CreateIndex 解析头部，再由表达式 AST 校验原始键与谓词。
	private IndexAst index(String sql) throws JSQLParserException {
		String ddl = sql.replaceFirst("(?i)\\bON\\s+ONLY\\s+", "ON ");
		Matcher tokens = INDEX_TOKEN.matcher(ddl);
		int open = -1;
		int close = -1;
		int depth = 0;
		Expression filter = null;
		while (tokens.find()) {
			if (tokens.group().equals("(") && depth++ == 0 && open < 0) {
				open = tokens.start();
			}
			else if (tokens.group().equals(")") && --depth == 0 && close < 0) {
				close = tokens.start();
			}
			else if (depth == 0 && tokens.group().equalsIgnoreCase("WHERE")) {
				filter = CCJSqlParserUtil.parseCondExpression(ddl.substring(tokens.end()).strip(), false);
				ddl = ddl.substring(0, tokens.start()).strip();
				break;
			}
		}
		if (open < 0 || close <= open || depth != 0) {
			throw new IllegalArgumentException("索引键括号不完整");
		}
		String body = ddl.substring(open + 1, close);
		List<Expression> keys = null;
		if (body.contains("(") || body.matches("(?is).*\\bCASE\\b.*")) {
			PlainSelect projection = (PlainSelect) statement("SELECT 1 ORDER BY " + body);
			keys = projection.getOrderByElements().stream().map(OrderByElement::getExpression).toList();
			String names = IntStream.range(0, keys.size()).mapToObj(i -> "k" + i).collect(Collectors.joining(","));
			ddl = ddl.substring(0, open + 1) + names + ddl.substring(close);
		}
		CreateIndex create = (CreateIndex) statement(ddl);
		Index index = create.getIndex();
		if (keys == null) {
			keys = index.getColumnsNames().stream().<Expression>map(Column::new).toList();
		}
		if (keys.isEmpty() || keys.size() != index.getColumns().size()) {
			throw new IllegalArgumentException("索引键缺失");
		}
		return new IndexAst(create, keys, filter);
	}
}
