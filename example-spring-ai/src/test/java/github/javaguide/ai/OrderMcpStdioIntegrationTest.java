package github.javaguide.ai;

import github.javaguide.ai.order.api.InventoryDto;
import github.javaguide.ai.order.api.LogisticsDto;
import github.javaguide.ai.order.api.OrderDto;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Child-process stdio integration tests for {@link OrderMcpServerMain}:
 * SDK client handshake, tool listing, full order-10001 flow, unknown tool error code,
 * stdout JSON-RPC purity, EOF self-exit, and raw invalid/duplicate-key rejection without leaking
 * raw frames to stderr.
 */
class OrderMcpStdioIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Duration IO_TIMEOUT = Duration.ofSeconds(10);

    @Test
    void officialSdkClientShouldCompleteOrder10001FlowAndRejectUnknownTool() {
        List<String> stderrLines = new CopyOnWriteArrayList<>();
        ServerParameters params = ServerParameters.builder(javaBinary())
                .args(List.of("-cp", System.getProperty("java.class.path"),
                        OrderMcpServerMain.class.getName(), "--order-id", "10001"))
                .build();
        StdioClientTransport transport = new StdioClientTransport(
                params, OrderMcpServerMain.createStrictMcpJsonMapper());
        transport.setStdErrorHandler(stderrLines::add);

        try (McpSyncClient client = McpClient.sync(transport)
                .requestTimeout(Duration.ofSeconds(15))
                .initializationTimeout(Duration.ofSeconds(15))
                .build()) {
            McpSchema.InitializeResult init = client.initialize();
            assertEquals("2025-11-25", init.protocolVersion());
            assertEquals(OrderMcpServerMain.SERVER_NAME, init.serverInfo().name());

            McpSchema.ListToolsResult list1 = client.listTools();
            McpSchema.ListToolsResult list2 = client.listTools();
            List<String> names = list1.tools().stream().map(McpSchema.Tool::name).toList();
            assertEquals(List.of("query_inventory", "query_logistics", "query_order"), names);
            assertEquals(names, list2.tools().stream().map(McpSchema.Tool::name).toList());

            McpSchema.CallToolResult orderRes = client.callTool(
                    McpSchema.CallToolRequest.builder("query_order")
                            .arguments(Map.of("orderId", "10001"))
                            .build());
            assertFalse(Boolean.TRUE.equals(orderRes.isError()));
            OrderDto order = MAPPER.readValue(textOf(orderRes), OrderDto.class);
            assertEquals("10001", order.getOrderId());
            assertEquals("SHIPPED", order.getStatus());
            assertEquals("TRK-9001", order.getTrackingNo());
            assertEquals("SKU-BOOK-01", order.getSkuId());

            McpSchema.CallToolResult logisticsRes = client.callTool(
                    McpSchema.CallToolRequest.builder("query_logistics")
                            .arguments(Map.of("trackingNo", order.getTrackingNo()))
                            .build());
            assertFalse(Boolean.TRUE.equals(logisticsRes.isError()));
            LogisticsDto logistics = MAPPER.readValue(textOf(logisticsRes), LogisticsDto.class);
            assertEquals("SF-Express", logistics.getCarrier());
            assertEquals("Hangzhou Hub", logistics.getLatestCheckpoint());

            McpSchema.CallToolResult inventoryRes = client.callTool(
                    McpSchema.CallToolRequest.builder("query_inventory")
                            .arguments(Map.of("skuId", order.getSkuId()))
                            .build());
            assertFalse(Boolean.TRUE.equals(inventoryRes.isError()));
            InventoryDto inventory = MAPPER.readValue(textOf(inventoryRes), InventoryDto.class);
            assertEquals(42, inventory.getAvailableStock());

            McpError unknown = assertThrows(McpError.class, () -> client.callTool(
                    McpSchema.CallToolRequest.builder("delete_order")
                            .arguments(Map.of("orderId", "10001"))
                            .build()));
            assertEquals(McpSchema.ErrorCodes.INVALID_PARAMS, unknown.getJsonRpcError().code());
        }

        String joinedStderr = String.join("\n", stderrLines);
        assertTrue(joinedStderr.contains("counts=0/0/0"), joinedStderr);
        assertTrue(joinedStderr.contains("counts=1/1/1"), joinedStderr);
        assertFalse(joinedStderr.contains("SKU-BOOK-01"), joinedStderr);
        assertFalse(joinedStderr.contains("TRK-9001"), joinedStderr);
    }

    @Test
    void rawStdioShouldKeepStdoutPureJsonRpcAndExitCleanlyOnEof() throws Exception {
        Process proc = startServerProcess("10001");
        List<String> stdoutLines = new ArrayList<>();
        try {
            var writer = new OutputStreamWriter(proc.getOutputStream(), StandardCharsets.UTF_8);
            var stdout = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
            CompletableFuture<String> stderrFuture = drainAsync(proc.getErrorStream());

            writer.write("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{},\"clientInfo\":{\"name\":\"raw-test\",\"version\":\"1.0\"}}}\n");
            writer.flush();
            String initLine = readLineWithin(stdout, IO_TIMEOUT);
            assertValidJsonRpc(initLine, 1);
            stdoutLines.add(initLine);

            writer.write("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}\n");
            writer.write("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"query_order\",\"arguments\":{\"orderId\":\"10001\"}}}\n");
            writer.flush();
            String orderLine = readLineWithin(stdout, IO_TIMEOUT);
            assertValidJsonRpc(orderLine, 2);
            stdoutLines.add(orderLine);

            // Close stdin write end without killing the child; wait for exit BEFORE draining trailing streams.
            writer.close();
            assertTrue(proc.waitFor(IO_TIMEOUT.toSeconds(), TimeUnit.SECONDS), "MCP server must exit on stdin EOF");
            assertEquals(0, proc.exitValue(), "MCP server must exit with code 0 on stdin EOF");

            String extra;
            while ((extra = readLineWithin(stdout, IO_TIMEOUT)) != null) {
                stdoutLines.add(extra);
                assertValidJsonRpc(extra, -1);
            }
            String stderr = stderrFuture.get(IO_TIMEOUT.toSeconds(), TimeUnit.SECONDS);

            assertEquals(2, stdoutLines.size(), "Stdout must contain only JSON-RPC response lines");
            assertTrue(stderr.contains("counts=0/0/0"), stderr);
            assertTrue(stderr.contains("counts=1/0/0"), stderr);
        } finally {
            if (proc.isAlive()) {
                proc.destroyForcibly();
            }
        }
    }

    @Test
    void rawDuplicateKeyAndInvalidJsonRpcShouldExitWithOpenStdinWithoutLeakingPayload() throws Exception {
        assertDisconnectedCleanlyWithoutLeak(
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"query_order\",\"arguments\":{\"orderId\":\"10001\",\"orderId\":\"DUP_PRIVATE_SENTINEL\"}}}",
                "DUP_PRIVATE_SENTINEL");

        assertDisconnectedCleanlyWithoutLeak(
                "{\"jsonrpc\":\"2.0\",\"other\":\"TEST_PRIVATE_SENTINEL\"}",
                "TEST_PRIVATE_SENTINEL");
    }

    private static void assertDisconnectedCleanlyWithoutLeak(String malformedFrame, String sentinel) throws Exception {
        Process proc = startServerProcess("10001");
        try {
            var writer = new OutputStreamWriter(proc.getOutputStream(), StandardCharsets.UTF_8);
            var stdout = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
            CompletableFuture<String> stderrFuture = drainAsync(proc.getErrorStream());

            writer.write("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{},\"clientInfo\":{\"name\":\"raw-test\",\"version\":\"1.0\"}}}\n");
            writer.flush();
            assertValidJsonRpc(readLineWithin(stdout, IO_TIMEOUT), 1);

            writer.write("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}\n");
            writer.write(malformedFrame + "\n");
            writer.flush();

            // Keep stdin intentionally open: the server must exit on transport close rather than hanging.
            assertTrue(proc.waitFor(IO_TIMEOUT.toSeconds(), TimeUnit.SECONDS),
                    "Server must exit promptly even while stdin remains open");
            assertEquals(0, proc.exitValue());
            String stderr = stderrFuture.get(IO_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            assertTrue(stderr.contains("counts=0/0/0"), stderr);
            assertFalse(stderr.contains("tool=query_order"), "Malformed frame must never reach tool workflow: " + stderr);
            assertFalse(stderr.contains("counts=1/"), "Malformed frame must trigger zero RPCs: " + stderr);
            assertFalse(stderr.contains(sentinel), "stderr must not leak raw inbound frame: " + stderr);
        } finally {
            if (proc.isAlive()) {
                proc.destroyForcibly();
            }
        }
    }

    private static Process startServerProcess(String orderId) throws Exception {
        return new ProcessBuilder(
                javaBinary(),
                "-cp", System.getProperty("java.class.path"),
                OrderMcpServerMain.class.getName(),
                "--order-id", orderId)
                .start();
    }

    private static String readLineWithin(BufferedReader reader, Duration timeout) throws Exception {
        CompletableFuture<String> line = new CompletableFuture<>();
        Thread.startVirtualThread(() -> {
            try {
                line.complete(reader.readLine());
            } catch (Throwable t) {
                line.completeExceptionally(t);
            }
        });
        return line.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    private static CompletableFuture<String> drainAsync(InputStream stream) {
        CompletableFuture<String> result = new CompletableFuture<>();
        Thread.startVirtualThread(() -> {
            try {
                result.complete(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        });
        return result;
    }

    private static String javaBinary() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    private static String textOf(McpSchema.CallToolResult result) {
        assertFalse(result.content().isEmpty());
        return ((McpSchema.TextContent) result.content().getFirst()).text();
    }

    private static void assertValidJsonRpc(String line, int expectedId) {
        assertFalse(line == null || line.isBlank(), "Expected JSON-RPC line on stdout");
        JsonNode node = MAPPER.readTree(line);
        assertEquals("2.0", node.path("jsonrpc").asString(""), line);
        if (expectedId >= 0) {
            assertEquals(expectedId, node.path("id").asInt(-1), line);
        }
    }
}
