package github.javaguide.ai;

import github.javaguide.ai.order.orchestrator.OrderToolWorkflow;
import github.javaguide.ai.order.tool.ReadOnlyToolGuardrail;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpServerSession;
import io.modelcontextprotocol.spec.McpServerTransport;
import org.springframework.ai.tool.definition.ToolDefinition;
import reactor.core.publisher.Mono;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Local stdio MCP server exposing the three read-only order assistant RPC tools over
 * {@link OrderToolWorkflow} and {@link ReadOnlyToolGuardrail}.
 */
public final class OrderMcpServerMain {

    static final String SERVER_NAME = "guide-rpc-demo";
    static final String SERVER_VERSION = "1.0.0";
    static final int DEFAULT_MAX_TOOL_CALLS = 5;
    static final long DEFAULT_BRANCH_TIMEOUT_MILLIS = 3000L;

    private static final Pattern FIVE_DIGIT_ORDER_ID = Pattern.compile("^[0-9]{5}$");
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };
    private static final JsonMapper STRICT_JSON_MAPPER = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();
    private static final String USAGE = "Usage: OrderMcpServerMain --order-id <5-digit-order-id>";

    private OrderMcpServerMain() {
    }

    public static void main(String[] args) {
        // Disable MCP SDK logs before SLF4J initializes so raw frames/parse exceptions never leak to stderr.
        System.setProperty("org.slf4j.simpleLogger.log.io.modelcontextprotocol", "off");

        String targetOrderId;
        try {
            targetOrderId = parseOrderId(args);
        } catch (IllegalArgumentException e) {
            System.err.println("Error: " + e.getMessage());
            System.err.println(USAGE);
            System.exit(1);
            return;
        }

        try {
            runStdio(targetOrderId, System.in, System.out, System.err);
        } catch (RuntimeException e) {
            System.err.println("Error: failed to start MCP server.");
            System.exit(1);
        }
    }

    static String parseOrderId(String[] args) {
        if (args == null || args.length != 2 || !"--order-id".equals(args[0])) {
            throw new IllegalArgumentException(
                    "Expected '--order-id <5-digit-order-id>' as the only arguments.");
        }
        return validateOrderId(args[1]);
    }

    static void runStdio(String targetOrderId, InputStream in, OutputStream out, PrintStream err) {
        OrderAssistantDemoMain.LocalDemoRuntime runtime = OrderAssistantDemoMain.LocalDemoRuntime.start();
        CountDownLatch terminated = new CountDownLatch(1);
        AtomicBoolean closed = new AtomicBoolean(false);
        McpSyncServer[] serverRef = new McpSyncServer[1];

        Runnable shutdown = () -> {
            if (closed.compareAndSet(false, true)) {
                try {
                    if (serverRef[0] != null) {
                        serverRef[0].closeGracefully();
                    }
                } catch (RuntimeException ignored) {
                    // Best-effort graceful close during shutdown.
                } finally {
                    runtime.close();
                    terminated.countDown();
                }
            }
        };

        Thread shutdownHook = new Thread(shutdown, "order-mcp-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdownHook);
        try {
            McpJsonMapper mapper = createStrictMcpJsonMapper();
            StdioServerTransportProvider transport =
                    new LifecycleStdioTransport(mapper, in, out, terminated::countDown);
            OrderMcpHandler handler = new OrderMcpHandler(
                    runtime,
                    targetOrderId,
                    () -> new ReadOnlyToolGuardrail.TaskBudget(DEFAULT_MAX_TOOL_CALLS),
                    DEFAULT_BRANCH_TIMEOUT_MILLIS,
                    err);
            serverRef[0] = buildSyncServer(transport, mapper, handler);
            handler.logStartup();
            terminated.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            shutdown.run();
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException ignored) {
                // JVM is already shutting down via signal.
            }
        }
    }

    static McpSyncServer buildSyncServer(StdioServerTransportProvider transport,
                                         McpJsonMapper jsonMapper,
                                         OrderMcpHandler handler) {
        var spec = McpServer.sync(transport)
                .jsonMapper(jsonMapper)
                .serverInfo(SERVER_NAME, SERVER_VERSION)
                .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
                // All registered tools enforce strict JSON, type/identity checks, workflow rules,
                // and redacted audit inside OrderToolWorkflow / ReadOnlyToolGuardrail.
                .validateToolInputs(false);
        for (McpSchema.Tool tool : handler.tools()) {
            final String registeredName = tool.name();
            spec.toolCall(tool, (exchange, request) -> handler.callTool(registeredName, request.arguments()));
        }
        return spec.build();
    }

    static McpJsonMapper createStrictMcpJsonMapper() {
        return new JacksonMcpJsonMapper(STRICT_JSON_MAPPER);
    }

    private static McpSchema.Tool toMcpTool(ToolDefinition definition) {
        Map<String, Object> schema = STRICT_JSON_MAPPER.readValue(definition.inputSchema(), MAP_TYPE);
        return McpSchema.Tool.builder(definition.name(), schema)
                .description(definition.description())
                .build();
    }

    private static String validateOrderId(String value) {
        if (value == null || !FIVE_DIGIT_ORDER_ID.matcher(value).matches()) {
            throw new IllegalArgumentException(
                    "Invalid --order-id value: expected a 5-digit order number (e.g. 10001).");
        }
        return value;
    }

    /** Serializes single-order MCP tool calls without adding global locks to {@link OrderToolWorkflow}. */
    static final class OrderMcpHandler {
        private final OrderAssistantDemoMain.LocalDemoRuntime runtime;
        private final String expectedOrderId;
        private final Supplier<ReadOnlyToolGuardrail.TaskBudget> budgetSupplier;
        private final long branchTimeoutMillis;
        private final PrintStream err;
        private final List<McpSchema.Tool> tools;
        private OrderToolWorkflow activeWorkflow;

        OrderMcpHandler(OrderAssistantDemoMain.LocalDemoRuntime runtime,
                        String expectedOrderId,
                        Supplier<ReadOnlyToolGuardrail.TaskBudget> budgetSupplier,
                        long branchTimeoutMillis,
                        PrintStream err) {
            this.runtime = Objects.requireNonNull(runtime, "runtime");
            this.expectedOrderId = validateOrderId(expectedOrderId);
            this.budgetSupplier = Objects.requireNonNull(budgetSupplier, "budgetSupplier");
            if (branchTimeoutMillis <= 0) {
                throw new IllegalArgumentException("branchTimeoutMillis must be positive");
            }
            this.branchTimeoutMillis = branchTimeoutMillis;
            this.err = Objects.requireNonNull(err, "err");
            this.tools = runtime.guardrail.getRegisteredToolDefinitions().stream()
                    .map(OrderMcpServerMain::toMcpTool)
                    .toList();
        }

        List<McpSchema.Tool> tools() {
            return tools;
        }

        void logStartup() {
            String toolNames = tools.stream().map(McpSchema.Tool::name).collect(Collectors.joining(","));
            err.printf("[%s] ready tools=%s counts=%d/%d/%d%n",
                    SERVER_NAME,
                    toolNames,
                    runtime.localServices.getOrderCallCount(),
                    runtime.localServices.getLogisticsCallCount(),
                    runtime.localServices.getInventoryCallCount());
            err.flush();
        }

        synchronized McpSchema.CallToolResult callTool(String registeredToolName, Map<String, Object> arguments) {
            if (activeWorkflow == null) {
                String taskId = "mcp-" + UUID.randomUUID().toString().substring(0, 8);
                activeWorkflow = new OrderToolWorkflow(
                        runtime.guardrail,
                        taskId,
                        expectedOrderId,
                        budgetSupplier.get(),
                        branchTimeoutMillis);
            }
            String rawJsonArgs = STRICT_JSON_MAPPER.writeValueAsString(
                    arguments == null ? Map.of() : arguments);
            ReadOnlyToolGuardrail.ToolOutcome outcome = activeWorkflow.executeSingle(registeredToolName, rawJsonArgs);
            err.printf("[%s] tool=%s code=%s requestId=%s counts=%d/%d/%d%n",
                    SERVER_NAME,
                    outcome.toolName(),
                    outcome.code(),
                    outcome.requestId(),
                    runtime.localServices.getOrderCallCount(),
                    runtime.localServices.getLogisticsCallCount(),
                    runtime.localServices.getInventoryCallCount());
            err.flush();
            String payload = OrderToolWorkflow.formatOutcomePayload(outcome);
            return McpSchema.CallToolResult.builder(
                            List.of(McpSchema.TextContent.builder(payload).build()))
                    .isError(!outcome.success())
                    .build();
        }
    }

    /**
     * Wraps the SDK session transport so EOF, malformed/duplicate JSON, max-size failure, or
     * explicit close all trigger the same shutdown latch via {@link McpServerSession#close()}.
     */
    private static final class LifecycleStdioTransport extends StdioServerTransportProvider {
        private final Runnable onClosed;

        private LifecycleStdioTransport(McpJsonMapper mapper,
                                        InputStream in,
                                        OutputStream out,
                                        Runnable onClosed) {
            super(mapper, in, out);
            this.onClosed = onClosed;
        }

        @Override
        public void setSessionFactory(McpServerSession.Factory sessionFactory) {
            super.setSessionFactory(transport -> sessionFactory.create(new McpServerTransport() {
                @Override
                public void close() {
                    try {
                        transport.close();
                    } finally {
                        onClosed.run();
                    }
                }

                @Override
                public Mono<Void> closeGracefully() {
                    return transport.closeGracefully().doFinally(signal -> onClosed.run());
                }

                @Override
                public Mono<Void> sendMessage(McpSchema.JSONRPCMessage message) {
                    return transport.sendMessage(message);
                }

                @Override
                public <T> T unmarshalFrom(Object data, TypeRef<T> typeRef) {
                    return transport.unmarshalFrom(data, typeRef);
                }
            }));
        }
    }
}
