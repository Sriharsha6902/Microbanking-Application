package microbank.mcp;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

public final class ArchitectureAuditor {

    public record Finding(String severity, String category, String module,
                          String file, int line, String issue, String recommended_fix) {}
    private record ConfigEntry(String module, String file, String key, String value) {}
    private record ClassRow(String module, String name, String file, int line, CodeGraphIndexer.SymbolMeta meta) {}

    private static final Pattern MONEY_FIELD = Pattern.compile(
            "(amount|balance|fee|interest|principal|credit|debit|limit|rate)", Pattern.CASE_INSENSITIVE);

    private final WorkspaceConfig config;
    private final CodeGraphIndexer indexer;

    public ArchitectureAuditor(WorkspaceConfig config, CodeGraphIndexer indexer) {
        this.config = config;
        this.indexer = indexer;
    }

    /**
     * STRICT FILE_SCOPE: Audits ONLY the specified file in isolation.
     * Never opens the SQLite code graph or inspects any other project file.
     */
    public Map<String, Object> auditSingleFile(String relPath) throws Exception {
        Path file = config.safeResolve(relPath);
        if (!Files.isRegularFile(file)) {
            return Map.of("scope", "FILE_SCOPE", "error", "File not found: " + relPath);
        }

        List<Finding> findings = new ArrayList<>();
        String unixPath = config.toRelativeUnix(file);
        String module = config.moduleOf(unixPath);
        String name = file.getFileName().toString();

        if (name.endsWith(".java")) {
            CompilationUnit cu = StaticJavaParser.parse(file, StandardCharsets.UTF_8);
            for (TypeDeclaration<?> type : cu.getTypes()) {
                Set<String> anns = new HashSet<>();
                type.getAnnotations().forEach(a -> anns.add(simpleName(a.getNameAsString())));
                int typeLine = type.getBegin().map(p -> p.line).orElse(1);

                if ("common-lib".equals(module) && anns.contains("SpringBootApplication")) {
                    addFinding(findings, "ERROR", "ARCHITECTURE", module, unixPath, typeLine,
                            "Shared library 'common-lib' declares @SpringBootApplication.",
                            "Remove @SpringBootApplication and disable bootJar in common-lib.");
                }

                for (FieldDeclaration fd : type.getFields()) {
                    int fLine = fd.getBegin().map(p -> p.line).orElse(typeLine);
                    String fType = fd.getElementType().asString();
                    String fRaw = fd.toString().replaceAll("\\s+", " ").trim();
                    if (Set.of("double", "Double", "float", "Float").contains(fType)
                            && MONEY_FIELD.matcher(fRaw).find()) {
                        addFinding(findings, "ERROR", "FINANCIAL_CORRECTNESS", module, unixPath, fLine,
                                "Floating-point type '" + fType + "' used for monetary field: " + fRaw,
                                "Use BigDecimal with explicit scale and RoundingMode.HALF_EVEN.");
                    }
                    boolean hasFieldInject = fd.getAnnotations().stream()
                            .anyMatch(a -> simpleName(a.getNameAsString()).equals("Autowired"));
                    if (hasFieldInject) {
                        addFinding(findings, "WARN", "SPRING_STYLE", module, unixPath, fLine,
                                "Field injection (@Autowired) used on: " + fRaw,
                                "Use constructor injection (final fields + @RequiredArgsConstructor or explicit constructor) for immutability and unit testability.");
                    }
                }

                boolean isController = anns.contains("RestController") || anns.contains("Controller");
                boolean isService = anns.contains("Service");

                for (MethodDeclaration md : type.getMethods()) {
                    int mLine = md.getBegin().map(p -> p.line).orElse(typeLine);
                    Set<String> mAnns = new HashSet<>();
                    md.getAnnotations().forEach(a -> mAnns.add(simpleName(a.getNameAsString())));
                    String body = md.getBody().map(Object::toString).orElse("");

                    if (isService && mAnns.contains("Transactional") && body.contains(".send(")) {
                        addFinding(findings, "WARN", "KAFKA_CONSISTENCY", module, unixPath, mLine,
                                "@Transactional method '" + md.getNameAsString() + "' publishes to Kafka directly (dual-write risk).",
                                "Use Transactional Outbox or TransactionSynchronizationManager.afterCommit().");
                    }
                    if (isController && (md.getTypeAsString().contains("Entity")
                            || md.getParameters().toString().contains("Entity"))) {
                        addFinding(findings, "ERROR", "SPRING_ARCHITECTURE", module, unixPath, mLine,
                                "Controller method '" + md.getNameAsString() + "' appears to expose a JPA Entity in its API signature.",
                                "Map JPA entities to dedicated DTOs/records at the service boundary.");
                    }
                }
            }
        } else if (name.endsWith(".yml") || name.endsWith(".yaml") || name.endsWith(".properties")) {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                if (line.contains("localhost") && !line.contains("${")
                        && (line.contains("9092") || line.contains("5432") || line.contains("8500") || line.contains("datasource"))) {
                    addFinding(findings, "WARN", "DOCKER_NETWORKING", module, unixPath, i + 1,
                            "Hardcoded localhost connection without env-var fallback: " + line.trim(),
                            "Wrap with an environment variable fallback, e.g., ${KAFKA_BOOTSTRAP_SERVERS:localhost:9092}.");
                }
                if (line.contains("ddl-auto") && (line.contains("update") || line.contains("create"))) {
                    addFinding(findings, "ERROR", "POSTGRESQL", module, unixPath, i + 1,
                            "Unsafe Hibernate ddl-auto setting in banking config: " + line.trim(),
                            "Use ddl-auto: validate with Flyway or Liquibase migrations.");
                }
            }
        }

        return formatReport("FILE_SCOPE", unixPath, findings);
    }

    /**
     * FULL PROJECT_SCOPE: Cross-module architectural audit backed by the SQLite code graph.
     */
    public Map<String, Object> auditProject(String targetModule) throws Exception {
        indexer.ensureIndexExists();
        List<Finding> findings = new ArrayList<>();
        String filterMod = (targetModule == null) ? "" : targetModule.trim();

        try (Connection conn = indexer.openConnection(); Statement st = conn.createStatement()) {
            // 1. Gradle wrapper drift
            Set<String> wrapperVersions = new TreeSet<>();
            try (ResultSet rs = st.executeQuery(
                    "SELECT value FROM gradle_info WHERE key = 'gradle_wrapper_version'")) {
                while (rs.next()) wrapperVersions.add(rs.getString(1));
            }
            if (wrapperVersions.size() > 1 && filterMod.isEmpty()) {
                addFinding(findings, "ERROR", "GRADLE", "workspace", "gradle-wrapper.properties", 1,
                        "Gradle wrapper version drift across modules: " + wrapperVersions,
                        "Standardize on one root Gradle wrapper and remove per-service wrappers.");
            }

            // 2. Duplicate settings.gradle check
            int subSettings = 0;
            boolean hasRootSettings = false;
            try (ResultSet rs = st.executeQuery(
                    "SELECT module FROM gradle_info WHERE key = 'settings_gradle_present'")) {
                while (rs.next()) {
                    if ("root".equals(rs.getString(1))) hasRootSettings = true;
                    else subSettings++;
                }
            }
            if (hasRootSettings && subSettings > 0 && filterMod.isEmpty()) {
                addFinding(findings, "WARN", "GRADLE", "workspace", "settings.gradle", 1,
                        "Both root settings.gradle and " + subSettings + " nested subproject settings.gradle files exist.",
                        "Use a single multi-project root settings.gradle (remove nested settings.gradle) or explicit includeBuild().");
            }

            // 3. Spring Boot version drift
            Map<String, String> bootVersions = new LinkedHashMap<>();
            try (ResultSet rs = st.executeQuery(
                    "SELECT module, value FROM gradle_info WHERE key = 'spring_boot_version'")) {
                while (rs.next()) bootVersions.put(rs.getString(1), rs.getString(2));
            }
            if (new HashSet<>(bootVersions.values()).size() > 1 && filterMod.isEmpty()) {
                addFinding(findings, "ERROR", "SPRING_CLOUD", "workspace", "build.gradle", 1,
                        "Mismatched Spring Boot versions across modules: " + bootVersions,
                        "Align all microservices to one Spring Boot version matching your Spring Cloud release train.");
            }

            // 4. Config checks + Consul/Gateway route matching
            Map<String, String> appNames = new HashMap<>();
            List<ConfigEntry> allConfigs = new ArrayList<>();
            try (ResultSet rs = st.executeQuery("SELECT module, file_path, key, value FROM configs")) {
                while (rs.next()) {
                    String mod = rs.getString(1);
                    String fp = rs.getString(2);
                    String k = rs.getString(3);
                    String v = rs.getString(4) == null ? "" : rs.getString(4);
                    allConfigs.add(new ConfigEntry(mod, fp, k, v));
                    if ("spring.application.name".equals(k)) appNames.put(mod, v);
                }
            }

            for (ConfigEntry c : allConfigs) {
                String mod = c.module(), fp = c.file(), k = c.key(), v = c.value();
                if (!filterMod.isEmpty() && !filterMod.equals(mod)) continue;

                if ("__CONFIG_PARSE_ERROR__".equals(k)) {
                    addFinding(findings, "ERROR", "CONFIG", mod, fp, 1, "Config parse error: " + v, "Fix YAML/properties syntax.");
                }
                if ((k.contains("bootstrap-servers") || k.contains("datasource.url") || k.contains("consul.host"))
                        && v.contains("localhost") && !v.contains("${")) {
                    addFinding(findings, "WARN", "DOCKER_NETWORKING", mod, fp, 1,
                            "Hardcoded localhost in " + k + "=" + v + " without env var override.",
                            "Use ${ENV_VAR:localhost:...} so Docker Compose service names work cleanly.");
                }
                if (k.endsWith("hibernate.ddl-auto") && Set.of("create", "create-drop", "update").contains(v)
                        && !fp.contains("test")) {
                    addFinding(findings, "ERROR", "POSTGRESQL", mod, fp, 1,
                            "Unsafe Hibernate ddl-auto='" + v + "' in microbanking service.",
                            "Switch to ddl-auto=validate and manage PostgreSQL schemas with Flyway or Liquibase.");
                }
                if (mod.contains("gateway") && k.contains("uri") && v.startsWith("lb://")) {
                    String targetSvc = v.substring(5).replace("/", "");
                    if (!appNames.isEmpty() && !appNames.containsValue(targetSvc)) {
                        addFinding(findings, "ERROR", "CONSUL_GATEWAY", mod, fp, 1,
                                "Gateway route 'lb://" + targetSvc + "' does not match any indexed spring.application.name " + appNames.values(),
                                "Match lb://<service-id> exactly to the target microservice's spring.application.name in Consul.");
                    }
                }
            }

            // 5. Java AST checks across indexed types
            Set<String> entityNames = new HashSet<>();
            List<ClassRow> classRows = new ArrayList<>();
            try (ResultSet rs = st.executeQuery(
                    "SELECT module, name, file_path, start_line, metadata_json FROM symbols WHERE kind IN ('class', 'record')")) {
                while (rs.next()) {
                    CodeGraphIndexer.SymbolMeta meta = WorkspaceConfig.JSON.readValue(
                            rs.getString(5), CodeGraphIndexer.SymbolMeta.class);
                    if (meta.stereotypes().contains("Entity")) {
                        entityNames.add(rs.getString(2));
                    }
                    classRows.add(new ClassRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4), meta));
                }
            }

            for (ClassRow row : classRows) {
                String mod = row.module();
                if (!filterMod.isEmpty() && !filterMod.equals(mod)) continue;
                String fp = row.file();
                String cname = row.name();
                int line = row.line();
                CodeGraphIndexer.SymbolMeta meta = row.meta();

                if ("common-lib".equals(mod) && meta.stereotypes().contains("SpringBootApplication")) {
                    addFinding(findings, "ERROR", "ARCHITECTURE", mod, fp, line,
                            "Shared library 'common-lib' declares @SpringBootApplication.",
                            "Remove @SpringBootApplication from common-lib and package as a plain JAR (bootJar.enabled = false).");
                }

                for (CodeGraphIndexer.FieldInfo f : meta.fields()) {
                    if (Set.of("double", "Double", "float", "Float").contains(f.type())
                            && MONEY_FIELD.matcher(f.raw()).find()) {
                        addFinding(findings, "ERROR", "FINANCIAL_CORRECTNESS", mod, fp, f.line(),
                                "Floating-point type '" + f.type() + "' used for monetary field: " + f.raw(),
                                "Use BigDecimal mapped to PostgreSQL NUMERIC(19,4).");
                    }
                }

                boolean isController = meta.stereotypes().contains("RestController") || meta.stereotypes().contains("Controller");
                boolean isService = meta.stereotypes().contains("Service");

                for (CodeGraphIndexer.MethodInfo m : meta.methods()) {
                    String sig = m.return_type() + " " + m.params();
                    if (isController && m.is_mapping()) {
                        for (String ename : entityNames) {
                            if (Pattern.compile("\\b" + Pattern.quote(ename) + "\\b").matcher(sig).find()) {
                                addFinding(findings, "ERROR", "SPRING_ARCHITECTURE", mod, fp, m.line(),
                                        "Controller endpoint '" + cname + "." + m.name() + "' exposes JPA @Entity '" + ename + "' directly.",
                                        "Return/accept DTOs (Java records) instead of JPA entities.");
                            }
                        }
                    }
                    if (isService && m.annotations().contains("Transactional") && m.has_kafka_send()) {
                        addFinding(findings, "WARN", "KAFKA_CONSISTENCY", mod, fp, m.line(),
                                "@Transactional method '" + cname + "." + m.name() + "' calls KafkaTemplate.send() directly (dual-write risk).",
                                "Use Transactional Outbox or TransactionSynchronizationManager.afterCommit() to prevent PostgreSQL/Kafka divergence.");
                    }
                }
            }
        }

        return formatReport("PROJECT_SCOPE", filterMod.isEmpty() ? "all-modules" : filterMod, findings);
    }

    private void addFinding(List<Finding> list, String sev, String cat, String mod,
                            String file, int line, String issue, String fix) {
        list.add(new Finding(sev, cat, mod, file, line, issue, fix));
    }

    private Map<String, Object> formatReport(String scope, String target, List<Finding> findings) {
        long errors = findings.stream().filter(f -> "ERROR".equals(f.severity())).count();
        long warns = findings.stream().filter(f -> "WARN".equals(f.severity())).count();
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("scope", scope);
        report.put("target", target);
        report.put("total_findings", findings.size());
        report.put("errors", errors);
        report.put("warnings", warns);
        report.put("findings", findings);
        return report;
    }

    private String simpleName(String fq) {
        int idx = fq.lastIndexOf('.');
        return idx >= 0 ? fq.substring(idx + 1) : fq;
    }
}