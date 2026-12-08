package microbank.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

public final class WorkspaceConfig {

    public static final ObjectMapper JSON = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    public static final Set<String> IGNORED_DIRS = Set.of(
            ".git", ".gradle", "build", "target", ".idea", "node_modules",
            ".agent_state", "tools", ".venv", "__pycache__"
    );

    public static final Set<String> SPRING_STEREOTYPES = Set.of(
            "RestController", "Controller", "Service", "Repository", "Entity",
            "Configuration", "RestControllerAdvice", "ControllerAdvice",
            "Component", "SpringBootApplication", "EnableDiscoveryClient", "EnableConfigServer"
    );

    public static final Set<String> MAPPING_ANNOTATIONS = Set.of(
            "RequestMapping", "GetMapping", "PostMapping",
            "PutMapping", "DeleteMapping", "PatchMapping"
    );

    private final Path projectRoot;
    private final Path dbPath;

    public WorkspaceConfig() {
        String envRoot = System.getenv("MICROBANK_ROOT");
        if (envRoot != null && !envRoot.isBlank()) {
            this.projectRoot = Path.of(envRoot).toAbsolutePath().normalize();
        } else {
            this.projectRoot = Path.of("").toAbsolutePath().normalize();
        }
        this.dbPath = this.projectRoot.resolve(".agent_state").resolve("code_graph.db");
    }

    public Path projectRoot() {
        return projectRoot;
    }

    public Path dbPath() {
        return dbPath;
    }

    public Path safeResolve(String relPath) {
        if (relPath == null || relPath.isBlank()) {
            return projectRoot;
        }
        Path candidate = Path.of(relPath);
        Path resolved = candidate.isAbsolute()
                ? candidate.normalize()
                : projectRoot.resolve(candidate).normalize();
        if (!resolved.equals(projectRoot) && !resolved.startsWith(projectRoot)) {
            throw new IllegalArgumentException("Blocked path escape outside project root: " + relPath);
        }
        return resolved;
    }

    public String toRelativeUnix(Path path) {
        return projectRoot.relativize(path.toAbsolutePath().normalize())
                .toString()
                .replace('\\', '/');
    }

    public boolean isIgnored(Path path) {
        Path rel = path.isAbsolute() ? projectRoot.relativize(path.normalize()) : path;
        for (Path part : rel) {
            if (IGNORED_DIRS.contains(part.toString())) {
                return true;
            }
        }
        return false;
    }

    public String moduleOf(String relUnixPath) {
        int idx = relUnixPath.indexOf('/');
        return idx > 0 ? relUnixPath.substring(0, idx) : "root";
    }

    public record CommandResult(int exitCode, String output) {}

    public CommandResult runCommand(List<String> command, Path workDir, int timeoutSeconds) {
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.directory(workDir.toFile());
            pb.redirectErrorStream(true);
            Process process = pb.start();

            StringBuilder out = new StringBuilder();
            Thread reader = Thread.ofVirtual().start(() -> {
                try (var is = process.getInputStream()) {
                    out.append(new String(is.readAllBytes(), StandardCharsets.UTF_8));
                } catch (IOException ignored) {}
            });

            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                return new CommandResult(124, "Timed out after " + timeoutSeconds + "s\n" + out);
            }
            reader.join(5000);
            return new CommandResult(process.exitValue(), out.toString().trim());
        } catch (Exception e) {
            return new CommandResult(1, "Command execution failed: " + e.getMessage());
        }
    }
}