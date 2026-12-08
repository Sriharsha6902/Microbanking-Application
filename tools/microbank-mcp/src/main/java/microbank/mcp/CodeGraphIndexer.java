package microbank.mcp;

import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public final class CodeGraphIndexer {

    public record AnnotationInfo(String name, String raw, int line) {}
    public record FieldInfo(String type, String raw, int line, List<String> annotations) {}
    public record MethodInfo(String name, String return_type, String params, int line,
                             List<String> annotations, boolean has_kafka_send, boolean is_mapping) {}
    public record SymbolMeta(List<String> stereotypes, List<FieldInfo> fields, List<MethodInfo> methods) {}

    public record SymbolRow(String id, String module, String kind, String name,
                            String file_path, int start_line, int end_line, String signature) {}
    public record EdgeRow(String src_id, String dst_id, String edge_type, String file_path, int line_no) {}
    public record ConfigRow(String module, String file_path, String key, String value) {}
    public record ComposeRow(String service_name, String image_or_build, String ports_json) {}

    private static final Pattern QUOTED_STRING = Pattern.compile("\"([^\"]+)\"");
    private static final Pattern KAFKA_SEND = Pattern.compile("\\.send\\s*\\(\\s*([^,\\)]+)");
    private static final Pattern BOOT_VER = Pattern.compile("id\\s+['\"]org\\.springframework\\.boot['\"]\\s+version\\s+['\"]([^'\"]+)['\"]");
    private static final Pattern CLOUD_VER = Pattern.compile("springCloudVersion['\"\\s,=]+['\"]([^'\"]+)['\"]");
    private static final Pattern PROJECT_DEP = Pattern.compile("project\\(\\s*['\"](:[^'\"]+)['\"]\\s*\\)");
    private static final Pattern GRADLE_WRAPPER_VER = Pattern.compile("gradle-([\\d.]+)-");

    private final WorkspaceConfig config;

    public CodeGraphIndexer(WorkspaceConfig config) {
        this.config = config;
        StaticJavaParser.getParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.CURRENT);
    }

    public Connection openConnection() throws SQLException, IOException {
        Files.createDirectories(config.dbPath().getParent());
        return DriverManager.getConnection("jdbc:sqlite:" + config.dbPath());
    }

    private void initSchema(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("DROP TABLE IF EXISTS symbols");
            st.executeUpdate("DROP TABLE IF EXISTS edges");
            st.executeUpdate("DROP TABLE IF EXISTS configs");
            st.executeUpdate("DROP TABLE IF EXISTS gradle_info");
            st.executeUpdate("DROP TABLE IF EXISTS compose_services");

            st.executeUpdate("""
                CREATE TABLE symbols (
                    id TEXT PRIMARY KEY,
                    module TEXT NOT NULL,
                    kind TEXT NOT NULL,
                    name TEXT NOT NULL,
                    package_name TEXT,
                    file_path TEXT NOT NULL,
                    start_line INTEGER,
                    end_line INTEGER,
                    annotations_json TEXT,
                    signature TEXT,
                    metadata_json TEXT
                )
                """);
            st.executeUpdate("""
                CREATE TABLE edges (
                    src_id TEXT NOT NULL,
                    dst_id TEXT NOT NULL,
                    edge_type TEXT NOT NULL,
                    file_path TEXT,
                    line_no INTEGER
                )
                """);
            st.executeUpdate("""
                CREATE TABLE configs (
                    module TEXT NOT NULL,
                    file_path TEXT NOT NULL,
                    key TEXT NOT NULL,
                    value TEXT
                )
                """);
            st.executeUpdate("""
                CREATE TABLE gradle_info (
                    module TEXT NOT NULL,
                    file_path TEXT NOT NULL,
                    key TEXT NOT NULL,
                    value TEXT
                )
                """);
            st.executeUpdate("""
                CREATE TABLE compose_services (
                    service_name TEXT PRIMARY KEY,
                    image_or_build TEXT,
                    ports_json TEXT,
                    env_json TEXT,
                    depends_on_json TEXT
                )
                """);
            st.executeUpdate("CREATE INDEX idx_sym_mod ON symbols(module)");
            st.executeUpdate("CREATE INDEX idx_sym_name ON symbols(name)");
            st.executeUpdate("CREATE INDEX idx_edges_src ON edges(src_id)");
            st.executeUpdate("CREATE INDEX idx_edges_dst ON edges(dst_id)");
            st.executeUpdate("CREATE INDEX idx_cfg_mod ON configs(module)");
        }
    }

    public Map<String, Object> rebuildIndex() throws Exception {
        try (Connection conn = openConnection()) {
            conn.setAutoCommit(false);
            initSchema(conn);

            int javaFiles = 0;
            try (Stream<Path> walk = Files.walk(config.projectRoot())) {
                List<Path> allFiles = walk.filter(Files::isRegularFile)
                        .filter(p -> !config.isIgnored(p))
                        .toList();

                for (Path file : allFiles) {
                    String name = file.getFileName().toString();
                    if (name.endsWith(".java")) {
                        indexJavaFile(file, conn);
                        javaFiles++;
                    } else if (isSpringConfigFile(name)) {
                        indexConfigFile(file, conn);
                    } else if (name.equals("build.gradle") || name.equals("build.gradle.kts")) {
                        indexBuildGradle(file, conn);
                    } else if (name.equals("settings.gradle") || name.equals("settings.gradle.kts")) {
                        insertGradleInfo(conn, config.moduleOf(config.toRelativeUnix(file)),
                                config.toRelativeUnix(file), "settings_gradle_present", config.toRelativeUnix(file));
                    } else if (name.equals("gradle-wrapper.properties")) {
                        indexWrapperProps(file, conn);
                    } else if (name.equals("docker-compose.yaml") || name.equals("docker-compose.yml")
                            || name.equals("compose.yaml") || name.equals("compose.yml")) {
                        indexDockerCompose(file, conn);
                    }
                }
            }

            conn.commit();
            Map<String, Object> stats = new LinkedHashMap<>();
            stats.put("status", "indexed");
            stats.put("java_files", javaFiles);
            stats.put("symbols", countTable(conn, "symbols"));
            stats.put("edges", countTable(conn, "edges"));
            stats.put("configs", countTable(conn, "configs"));
            stats.put("compose_services", countTable(conn, "compose_services"));
            return stats;
        }
    }

    private boolean isSpringConfigFile(String name) {
        return (name.startsWith("application") || name.startsWith("bootstrap"))
                && (name.endsWith(".yml") || name.endsWith(".yaml") || name.endsWith(".properties"));
    }

    private void indexJavaFile(Path file, Connection conn) {
        String rel = config.toRelativeUnix(file);
        String module = config.moduleOf(rel);
        try {
            CompilationUnit cu = StaticJavaParser.parse(file, StandardCharsets.UTF_8);
            String pkg = cu.getPackageDeclaration().map(p -> p.getNameAsString()).orElse("");
            List<String> imports = cu.getImports().stream()
                    .map(i -> i.getNameAsString() + (i.isAsterisk() ? ".*" : ""))
                    .toList();

            for (TypeDeclaration<?> type : cu.getTypes()) {
                indexType(type, pkg, null, module, rel, imports, conn);
            }
        } catch (Exception e) {
            try {
                insertSymbol(conn, "parse-error:" + rel, module, "parse_error",
                        file.getFileName().toString(), "", rel, 1, 1, "[]",
                        "Parse error: " + e.getMessage(), "{}");
            } catch (SQLException ignored) {}
        }
    }

    private void indexType(TypeDeclaration<?> type, String pkg, String outerFqcn,
                           String module, String rel, List<String> imports, Connection conn) throws Exception {
        String tname = type.getNameAsString();
        String fqcn = outerFqcn != null ? outerFqcn + "." + tname : (pkg.isBlank() ? tname : pkg + "." + tname);
        int startLine = type.getBegin().map(p -> p.line).orElse(1);
        int endLine = type.getEnd().map(p -> p.line).orElse(startLine);

        List<AnnotationInfo> anns = extractAnnotations(type.getAnnotations());
        List<String> stereotypes = anns.stream()
                .map(AnnotationInfo::name)
                .filter(WorkspaceConfig.SPRING_STEREOTYPES::contains)
                .toList();

        for (String imp : imports) {
            if (imp.startsWith("microbank.")) {
                insertEdge(conn, fqcn, imp, "IMPORTS", rel, startLine);
            }
        }

        List<FieldInfo> fieldsMeta = new ArrayList<>();
        for (FieldDeclaration fd : type.getFields()) {
            int fLine = fd.getBegin().map(p -> p.line).orElse(startLine);
            String fType = fd.getElementType().asString();
            String fRaw = fd.toString().replaceAll("\\s+", " ").trim();
            List<String> fAnns = fd.getAnnotations().stream().map(this::simpleAnnName).toList();

            fieldsMeta.add(new FieldInfo(fType, fRaw, fLine, fAnns));
            insertEdge(conn, fqcn, fType, "HAS_FIELD_TYPE", rel, fLine);
        }

        List<MethodInfo> methodsMeta = new ArrayList<>();
        for (MethodDeclaration md : type.getMethods()) {
            int mLine = md.getBegin().map(p -> p.line).orElse(startLine);
            int mEnd = md.getEnd().map(p -> p.line).orElse(mLine);
            String mName = md.getNameAsString();
            String mRet = md.getTypeAsString();
            String mParams = md.getParameters().toString();
            List<AnnotationInfo> mAnns = extractAnnotations(md.getAnnotations());
            List<String> mAnnNames = mAnns.stream().map(AnnotationInfo::name).toList();
            String bodyStr = md.getBody().map(Object::toString).orElse("");

            for (AnnotationInfo a : mAnns) {
                if ("KafkaListener".equals(a.name())) {
                    Matcher tm = QUOTED_STRING.matcher(a.raw());
                    while (tm.find()) {
                        insertEdge(conn, fqcn + "#" + mName, "topic:" + tm.group(1),
                                "CONSUMES_TOPIC", rel, a.line());
                    }
                }
            }

            Matcher sm = KAFKA_SEND.matcher(bodyStr);
            boolean hasKafkaSend = false;
            while (sm.find()) {
                hasKafkaSend = true;
                insertEdge(conn, fqcn + "#" + mName, "topic:" + sm.group(1).trim(),
                        "PRODUCES_TOPIC", rel, mLine);
            }

            boolean isMapping = mAnnNames.stream().anyMatch(WorkspaceConfig.MAPPING_ANNOTATIONS::contains);
            methodsMeta.add(new MethodInfo(mName, mRet, mParams, mLine, mAnnNames, hasKafkaSend, isMapping));

            insertSymbol(conn, fqcn + "#" + mName + ":" + mLine, module, "method", mName, pkg, rel,
                    mLine, mEnd, WorkspaceConfig.JSON.writeValueAsString(mAnns),
                    mRet + " " + mName + mParams,
                    WorkspaceConfig.JSON.writeValueAsString(Map.of("parent", fqcn, "has_kafka_send", hasKafkaSend)));
        }

        SymbolMeta meta = new SymbolMeta(stereotypes, fieldsMeta, methodsMeta);
        String kind = type.isRecordDeclaration() ? "record"
                : type.isEnumDeclaration() ? "enum"
                : (type.isClassOrInterfaceDeclaration() && type.asClassOrInterfaceDeclaration().isInterface() ? "interface" : "class");

        String sig = stereotypes.isEmpty() ? tname : tname + " " + stereotypes;
        insertSymbol(conn, fqcn, module, kind, tname, pkg, rel, startLine, endLine,
                WorkspaceConfig.JSON.writeValueAsString(anns), sig,
                WorkspaceConfig.JSON.writeValueAsString(meta));
    }

    private List<AnnotationInfo> extractAnnotations(List<AnnotationExpr> anns) {
        List<AnnotationInfo> out = new ArrayList<>();
        for (AnnotationExpr a : anns) {
            out.add(new AnnotationInfo(
                    simpleAnnName(a),
                    a.toString(),
                    a.getBegin().map(p -> p.line).orElse(1)
            ));
        }
        return out;
    }

    private String simpleAnnName(AnnotationExpr a) {
        String name = a.getNameAsString();
        int dot = name.lastIndexOf('.');
        return dot >= 0 ? name.substring(dot + 1) : name;
    }

    private void indexConfigFile(Path file, Connection conn) {
        String rel = config.toRelativeUnix(file);
        String module = config.moduleOf(rel);
        try {
            String content = Files.readString(file, StandardCharsets.UTF_8);
            if (rel.endsWith(".properties")) {
                Properties props = new Properties();
                props.load(new StringReader(content));
                for (String key : props.stringPropertyNames()) {
                    insertConfig(conn, module, rel, key, props.getProperty(key));
                }
            } else {
                Yaml yaml = new Yaml();
                for (Object doc : yaml.loadAll(content)) {
                    if (doc instanceof Map<?, ?> map) {
                        flattenYaml(map, "", module, rel, conn);
                    }
                }
            }
        } catch (Exception e) {
            try {
                insertConfig(conn, module, rel, "__CONFIG_PARSE_ERROR__", e.getMessage());
            } catch (SQLException ignored) {}
        }
    }

    private void flattenYaml(Object obj, String prefix, String module, String rel, Connection conn) throws Exception {
        if (obj instanceof Map<?, ?> map) {
            for (var entry : map.entrySet()) {
                String nextKey = prefix.isEmpty() ? String.valueOf(entry.getKey()) : prefix + "." + entry.getKey();
                flattenYaml(entry.getValue(), nextKey, module, rel, conn);
            }
        } else if (obj instanceof List<?> list) {
            insertConfig(conn, module, rel, prefix, WorkspaceConfig.JSON.writeValueAsString(list));
        } else {
            insertConfig(conn, module, rel, prefix, obj == null ? "" : String.valueOf(obj));
        }
    }

    private void indexBuildGradle(Path file, Connection conn) throws IOException, SQLException {
        String rel = config.toRelativeUnix(file);
        String module = config.moduleOf(rel);
        String txt = Files.readString(file, StandardCharsets.UTF_8);

        Matcher bm = BOOT_VER.matcher(txt);
        while (bm.find()) insertGradleInfo(conn, module, rel, "spring_boot_version", bm.group(1));

        Matcher cm = CLOUD_VER.matcher(txt);
        while (cm.find()) insertGradleInfo(conn, module, rel, "spring_cloud_version", cm.group(1));

        Matcher pm = PROJECT_DEP.matcher(txt);
        while (pm.find()) {
            String dep = pm.group(1);
            insertGradleInfo(conn, module, rel, "project_dep", dep);
            insertEdge(conn, "module:" + module, "module:" + dep.replaceFirst("^:", ""), "DEPENDS_ON_MODULE", rel, 1);
        }
    }

    private void indexWrapperProps(Path file, Connection conn) throws IOException, SQLException {
        String rel = config.toRelativeUnix(file);
        String module = config.moduleOf(rel);
        Matcher m = GRADLE_WRAPPER_VER.matcher(Files.readString(file, StandardCharsets.UTF_8));
        if (m.find()) {
            insertGradleInfo(conn, module, rel, "gradle_wrapper_version", m.group(1));
        }
    }

    private void indexDockerCompose(Path file, Connection conn) {
        try {
            Object loaded = new Yaml().load(Files.readString(file, StandardCharsets.UTF_8));
            if (!(loaded instanceof Map<?, ?> root)) return;
            Object servicesObj = root.get("services");
            if (!(servicesObj instanceof Map<?, ?> services)) return;

            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT OR REPLACE INTO compose_services VALUES (?, ?, ?, ?, ?)")) {
                for (var entry : services.entrySet()) {
                    if (!(entry.getValue() instanceof Map<?, ?> sdef)) continue;
                    Object imgOrBuild = sdef.containsKey("image") ? sdef.get("image") : sdef.get("build");
                    ps.setString(1, String.valueOf(entry.getKey()));
                    ps.setString(2, imgOrBuild == null ? "" : String.valueOf(imgOrBuild));
                    ps.setString(3, WorkspaceConfig.JSON.writeValueAsString(sdef.get("ports") != null ? sdef.get("ports") : List.of()));
                    ps.setString(4, WorkspaceConfig.JSON.writeValueAsString(sdef.get("environment") != null ? sdef.get("environment") : Map.of()));
                    ps.setString(5, WorkspaceConfig.JSON.writeValueAsString(sdef.get("depends_on") != null ? sdef.get("depends_on") : List.of()));
                    ps.executeUpdate();
                }
            }
        } catch (Exception ignored) {}
    }

    public Map<String, Object> getArchitectureMap() throws Exception {
        ensureIndexExists();
        try (Connection conn = openConnection()) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("modules", querySingleColumn(conn, "SELECT DISTINCT module FROM symbols ORDER BY module"));
            result.put("key_configs", queryConfigRows(conn, """
                SELECT module, file_path, key, value FROM configs
                WHERE key IN ('spring.application.name', 'server.port',
                              'spring.datasource.url', 'spring.cloud.consul.host',
                              'spring.kafka.bootstrap-servers', 'spring.jpa.hibernate.ddl-auto')
                ORDER BY module, key
                """));
            result.put("kafka_flows", queryEdgeRows(conn,
                    "SELECT src_id, dst_id, edge_type, file_path, line_no FROM edges WHERE edge_type IN ('PRODUCES_TOPIC', 'CONSUMES_TOPIC')"));
            result.put("docker_compose_services", queryComposeRows(conn,
                    "SELECT service_name, image_or_build, ports_json FROM compose_services"));
            return result;
        }
    }

    public Map<String, Object> querySubgraph(String keyword, String module) throws Exception {
        ensureIndexExists();
        try (Connection conn = openConnection()) {
            String kw = "%" + (keyword == null ? "" : keyword.toLowerCase()) + "%";
            boolean hasMod = module != null && !module.isBlank();

            String symSql = """
                SELECT id, module, kind, name, file_path, start_line, end_line, signature
                FROM symbols
                WHERE (LOWER(name) LIKE ? OR LOWER(id) LIKE ? OR LOWER(file_path) LIKE ?)
                """ + (hasMod ? " AND module = ? " : "") + " LIMIT 25";

            List<SymbolRow> symbols = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(symSql)) {
                ps.setString(1, kw);
                ps.setString(2, kw);
                ps.setString(3, kw);
                if (hasMod) ps.setString(4, module);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        symbols.add(new SymbolRow(
                                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                                rs.getString(5), rs.getInt(6), rs.getInt(7), rs.getString(8)));
                    }
                }
            }

            List<EdgeRow> edges = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement("""
                SELECT DISTINCT src_id, dst_id, edge_type, file_path, line_no
                FROM edges WHERE LOWER(src_id) LIKE ? OR LOWER(dst_id) LIKE ? LIMIT 40
                """)) {
                ps.setString(1, kw);
                ps.setString(2, kw);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        edges.add(new EdgeRow(rs.getString(1), rs.getString(2), rs.getString(3),
                                rs.getString(4), rs.getInt(5)));
                    }
                }
            }

            List<ConfigRow> configs = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement("""
                SELECT module, file_path, key, value FROM configs
                WHERE LOWER(key) LIKE ? OR LOWER(value) LIKE ? OR LOWER(module) LIKE ? LIMIT 30
                """)) {
                ps.setString(1, kw);
                ps.setString(2, kw);
                ps.setString(3, kw);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        configs.add(new ConfigRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)));
                    }
                }
            }

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("matched_symbols", symbols);
            out.put("related_edges", edges);
            out.put("related_configs", configs);
            return out;
        }
    }

    public void ensureIndexExists() throws Exception {
        if (!Files.exists(config.dbPath())) {
            rebuildIndex();
        }
    }

    private void insertSymbol(Connection conn, String id, String mod, String kind, String name,
                              String pkg, String fp, int start, int end, String anns, String sig, String meta) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT OR REPLACE INTO symbols VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, id); ps.setString(2, mod); ps.setString(3, kind); ps.setString(4, name);
            ps.setString(5, pkg); ps.setString(6, fp); ps.setInt(7, start); ps.setInt(8, end);
            ps.setString(9, anns); ps.setString(10, sig); ps.setString(11, meta);
            ps.executeUpdate();
        }
    }

    private void insertEdge(Connection conn, String src, String dst, String type, String fp, int line) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO edges VALUES (?, ?, ?, ?, ?)")) {
            ps.setString(1, src); ps.setString(2, dst); ps.setString(3, type); ps.setString(4, fp); ps.setInt(5, line);
            ps.executeUpdate();
        }
    }

    private void insertConfig(Connection conn, String mod, String fp, String key, String val) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO configs VALUES (?, ?, ?, ?)")) {
            ps.setString(1, mod); ps.setString(2, fp); ps.setString(3, key); ps.setString(4, val);
            ps.executeUpdate();
        }
    }

    private void insertGradleInfo(Connection conn, String mod, String fp, String key, String val) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO gradle_info VALUES (?, ?, ?, ?)")) {
            ps.setString(1, mod); ps.setString(2, fp); ps.setString(3, key); ps.setString(4, val);
            ps.executeUpdate();
        }
    }

    private int countTable(Connection conn, String table) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private List<String> querySingleColumn(Connection conn, String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) out.add(rs.getString(1));
        }
        return out;
    }

    private List<ConfigRow> queryConfigRows(Connection conn, String sql) throws SQLException {
        List<ConfigRow> out = new ArrayList<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) out.add(new ConfigRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)));
        }
        return out;
    }

    private List<EdgeRow> queryEdgeRows(Connection conn, String sql) throws SQLException {
        List<EdgeRow> out = new ArrayList<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) out.add(new EdgeRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getInt(5)));
        }
        return out;
    }

    private List<ComposeRow> queryComposeRows(Connection conn, String sql) throws SQLException {
        List<ComposeRow> out = new ArrayList<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) out.add(new ComposeRow(rs.getString(1), rs.getString(2), rs.getString(3)));
        }
        return out;
    }
}