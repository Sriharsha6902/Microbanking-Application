package microbank.mcp;

import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public final class GradleRunner {

    private static final Set<String> ALLOWED_TASKS = Set.of(
            "compileJava", "compileTestJava", "test", "check", "classes", "testClasses", "bootJar", "jar"
    );

    private static final Pattern ERROR_LINE = Pattern.compile(
            "(\\.java:\\d+:\\s*error:|FAILURE:|Execution failed for task|Could not resolve|ArchUnit)"
    );

    private final WorkspaceConfig config;

    public GradleRunner(WorkspaceConfig config) {
        this.config = config;
    }

    public Map<String, Object> runOffline(String module, String task) {
        String safeTask = (task == null || task.isBlank()) ? "test" : task.trim();
        if (!ALLOWED_TASKS.contains(safeTask)) {
            return Map.of("error", "Task not allowed: " + safeTask, "allowed_tasks", ALLOWED_TASKS);
        }

        Path moduleDir = (module == null || module.isBlank())
                ? config.projectRoot()
                : config.safeResolve(module.trim());

        boolean isWin = System.getProperty("os.name", "").toLowerCase().contains("win");
        String wrapper = isWin ? "gradlew.bat" : "gradlew";

        Path cwd;
        List<String> cmd = new ArrayList<>();
        if (Files.exists(moduleDir.resolve("settings.gradle")) && Files.exists(moduleDir.resolve(wrapper))) {
            cwd = moduleDir;
            cmd.add(moduleDir.resolve(wrapper).toString());
            cmd.add(safeTask);
        } else {
            cwd = config.projectRoot();
            cmd.add(config.projectRoot().resolve(wrapper).toString());
            cmd.add((module == null || module.isBlank()) ? safeTask : ":" + module.trim() + ":" + safeTask);
        }
        cmd.add("--offline");
        cmd.add("--console=plain");

        WorkspaceConfig.CommandResult res = config.runCommand(cmd, cwd, 300);
        List<String> lines = Arrays.asList(res.output().split("\\R"));

        List<String> compilerErrors = lines.stream()
                .filter(l -> ERROR_LINE.matcher(l).find())
                .limit(40)
                .toList();

        List junitFailures = ("test".equals(safeTask) || "check".equals(safeTask))
                ? parseJunitFailures(moduleDir)
                : List.of();

        int tailStart = Math.max(0, lines.size() - 60);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("exit_code", res.exitCode());
        out.put("command", String.join(" ", cmd));
        out.put("cwd", cwd.equals(config.projectRoot()) ? "." : config.toRelativeUnix(cwd));
        out.put("compiler_errors", compilerErrors);
        out.put("junit_failures", junitFailures);
        out.put("output_tail", lines.subList(tailStart, lines.size()));
        return out;
    }

    public Map<String, Object> validateDockerCompose() {
        var res = config.runCommand(List.of("docker", "compose", "config", "--quiet"), config.projectRoot(), 60);
        return Map.of(
                "exit_code", res.exitCode(),
                "status", res.exitCode() == 0 ? "OK: docker-compose.yaml is valid." : "INVALID",
                "output", res.output()
        );
    }

    private List parseJunitFailures(Path moduleDir) {
        Path resultsDir = moduleDir.resolve("build").resolve("test-results").resolve("test");
        List failures = new ArrayList<>();
        if (!Files.isDirectory(resultsDir)) return failures;

        try (Stream<Path> files = Files.list(resultsDir)) {
            var dbf = DocumentBuilderFactory.newInstance();
            var builder = dbf.newDocumentBuilder();

            for (Path xml : files.filter(p -> p.getFileName().toString().startsWith("TEST-")
                    && p.toString().endsWith(".xml")).toList()) {
                var doc = builder.parse(xml.toFile());
                NodeList cases = doc.getElementsByTagName("testcase");
                for (int i = 0; i < cases.getLength(); i++) {
                    Element tc = (Element) cases.item(i);
                    for (String tag : List.of("failure", "error")) {
                        NodeList errs = tc.getElementsByTagName(tag);
                        if (errs.getLength() > 0) {
                            Element err = (Element) errs.item(0);
                            String trace = err.getTextContent() == null ? "" : err.getTextContent();
                            if (trace.length() > 800) trace = trace.substring(0, 800) + "...";
                            failures.add(Map.of(
                                    "class", tc.getAttribute("classname"),
                                    "test", tc.getAttribute("name"),
                                    "message", err.getAttribute("message"),
                                    "trace", trace
                            ));
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return failures;
    }
}