package microbank.mcp;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.JsonSchema;
import io.modelcontextprotocol.spec.McpSchema.ServerCapabilities;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.function.Function;

public final class MicrobankMcpServer {

    public static void main(String[] args) throws Exception {
        // Critical for STDIO MCP: never pollute stdout with logs
        System.setProperty("org.slf4j.simpleLogger.logFile", "System.err");
        System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "warn");

        WorkspaceConfig config = new WorkspaceConfig();
        CodeGraphIndexer indexer = new CodeGraphIndexer(config);
        ArchitectureAuditor auditor = new ArchitectureAuditor(config, indexer);
        GradleRunner gradle = new GradleRunner(config);

        var transport = new StdioServerTransportProvider(McpJsonDefaults.getMapper());

        McpSyncServer server = McpServer.sync(transport)
                .serverInfo("microbank-architect-mcp", "1.0.0")
                .capabilities(ServerCapabilities.builder()
                        .tools(true)
                        .build())
                .tools(
                        tool("refresh_index",
                                "Rebuild the local JavaParser AST, Spring config, Gradle, and Docker Compose code graph.",
                                schema(Map.of(), List.of()),
                                a -> indexer.rebuildIndex()),

                        tool("get_architecture_map",
                                "PROJECT_SCOPE: Return a compact overview of all microservices, Spring app names, ports, Kafka flows, and Docker Compose services.",
                                schema(Map.of(), List.of()),
                                a -> indexer.getArchitectureMap()),

                        tool("query_graph",
                                "PROJECT_SCOPE: Query the local code graph for Java classes, methods, Spring annotations, Kafka topics, and configs.",
                                schema(Map.of(
                                        "keyword", Map.of("type", "string", "description", "Class, topic, config key, or symbol keyword"),
                                        "module", Map.of("type", "string", "description", "Optional Gradle module filter, e.g., ledger_service")
                                ), List.of("keyword")),
                                a -> indexer.querySubgraph(str(a, "keyword"), str(a, "module"))),

                        tool("audit_project",
                                "PROJECT_SCOPE: Run deterministic full-project architectural checks (Gradle, Spring Boot/Cloud, Consul, Gateway, PostgreSQL, Kafka, Docker).",
                                schema(Map.of(
                                        "module", Map.of("type", "string", "description", "Optional module filter; leave empty for all services")
                                ), List.of()),
                                a -> auditor.auditProject(str(a, "module"))),

                        tool("audit_single_file",
                                "FILE_SCOPE ONLY: Audit one single file in complete isolation without reading the graph DB or any other project file.",
                                schema(Map.of(
                                        "rel_path", Map.of("type", "string", "description", "Relative path to the single file inside the project")
                                ), List.of("rel_path")),
                                a -> auditor.auditSingleFile(str(a, "rel_path"))),

                        tool("run_gradle_offline",
                                "Run an allowlisted offline Gradle task (compileJava, compileTestJava, test, check, bootJar, jar) on ONE module and parse JUnit failures.",
                                schema(Map.of(
                                        "module", Map.of("type", "string", "description", "Target Gradle module, e.g., ledger_service or transaction_service"),
                                        "task", Map.of("type", "string", "description", "Gradle task: compileJava, test, check, bootJar, jar")
                                ), List.of("module")),
                                a -> gradle.runOffline(str(a, "module"), str(a, "task"))),

                        tool("validate_docker_compose",
                                "Validate docker-compose.yaml syntax and configuration locally without internet access.",
                                schema(Map.of(), List.of()),
                                a -> gradle.validateDockerCompose())
                )
                .build();

        // Keep JVM alive cleanly until IDE closes stdin/process
        CountDownLatch shutdown = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.closeGracefully();
            shutdown.countDown();
        }));
        shutdown.await();
    }

    @FunctionalInterface
    private interface ThrowingHandler {
        Object handle(Map<String, Object> args) throws Exception;
    }

    private static SyncToolSpecification tool(String name, String desc, JsonSchema schema, ThrowingHandler handler) {
        Tool def = Tool.builder()
                .name(name)
                .description(desc)
                .inputSchema(schema)
                .build();

        return SyncToolSpecification.builder()
                .tool(def)
                .callHandler((exchange, request) -> {
                    try {
                        Object res = handler.handle(request.arguments() != null ? request.arguments() : Map.of());
                        String json = WorkspaceConfig.JSON.writeValueAsString(res);
                        return CallToolResult.builder()
                                .content(List.of(new TextContent(json)))
                                .isError(false)
                                .build();
                    } catch (Exception e) {
                        return CallToolResult.builder()
                                .content(List.of(new TextContent("ERROR: " + e.getMessage())))
                                .isError(true)
                                .build();
                    }
                })
                .build();
    }

    private static JsonSchema schema(Map<String, Object> properties, List<String> required) {
        return new JsonSchema("object", properties, required, false, null, null);
    }

    private static String str(Map<String, Object> args, String key) {
        Object v = args.get(key);
        return v == null ? "" : String.valueOf(v);
    }
}