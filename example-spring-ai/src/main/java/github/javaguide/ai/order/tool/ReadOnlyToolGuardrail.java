package github.javaguide.ai.order.tool;

import github.javaguide.ai.order.TaskDeadline;
import github.javaguide.ai.order.api.AsyncInventoryService;
import github.javaguide.ai.order.api.AsyncLogisticsService;
import github.javaguide.enums.RpcStatusCode;
import github.javaguide.exception.RpcException;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolExecutionException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Read-only guardrail for Spring AI tools:
 * whitelist, strict JSON validation (rejecting duplicate keys, trailing tokens, extra/forged
 * identity fields, illegal types, and oversized payloads), rate limiting, mandatory non-null
 * per-task call budget (shared across parallel branches), and redacted audit logging correlated
 * with actual RPC {@code requestId}s.
 *
 * <p>Both synchronous {@link ToolCallback} invocations and asynchronous parallel downstream
 * branches reuse the same registered tool map and validation pipeline. Parallel
 * branches dispatch through pre-wired {@link AsyncLogisticsService} / {@link AsyncInventoryService}
 * proxies because Spring AI's {@code ToolCallback.call(String)} is synchronous, while callers
 * cannot supply arbitrary invocation targets.</p>
 */
public final class ReadOnlyToolGuardrail {

    private static final Set<String> ALLOWED_TOOLS = Set.of(
            OrderQueryTools.TOOL_QUERY_ORDER, OrderQueryTools.TOOL_QUERY_LOGISTICS,
            OrderQueryTools.TOOL_QUERY_INVENTORY);

    private static final Set<String> FORBIDDEN_IDENTITY_PARAMS = Set.of(
            "userid", "ownerid", "principal", "tenantid", "role", "accountid", "token", "authorization",
            "credential", "sessionid"
    );

    private static final Pattern SAFE_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,32}$");
    private static final int MAX_RAW_JSON_CHARS = 256;
    private static final int MAX_AUDIT_UNKNOWN_TOOL_LEN = 24;

    private final ObjectMapper strictObjectMapper = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    private record RegisteredTool(ToolCallback callback, ToolDefinition definition, String parameter) {
    }

    private final Map<String, RegisteredTool> tools;
    private final AsyncLogisticsService asyncLogisticsService;
    private final AsyncInventoryService asyncInventoryService;
    private final AuditingRpcTransport auditingTransport;
    private final String maskedPrincipal;
    private final int maxCallsPerWindow;
    private final long windowNanos;
    private final LongSupplier nanoTimeSource;

    private final Deque<Long> callTimestampsNanos = new ArrayDeque<>();
    private final List<AuditRecord> auditRecords = new CopyOnWriteArrayList<>();

    public ReadOnlyToolGuardrail(Map<String, ToolCallback> toolCallbacks,
                                 AsyncLogisticsService asyncLogisticsService,
                                 AsyncInventoryService asyncInventoryService,
                                 AuditingRpcTransport auditingTransport,
                                 String principal,
                                 int maxCallsPerWindow,
                                 long windowMillis) {
        this(toolCallbacks, asyncLogisticsService, asyncInventoryService, auditingTransport,
                principal, maxCallsPerWindow, windowMillis, System::nanoTime);
    }

    public ReadOnlyToolGuardrail(Map<String, ToolCallback> toolCallbacks,
                                 AsyncLogisticsService asyncLogisticsService,
                                 AsyncInventoryService asyncInventoryService,
                                 AuditingRpcTransport auditingTransport,
                                 String principal,
                                 int maxCallsPerWindow,
                                 long windowMillis,
                                 LongSupplier nanoTimeSource) {
        Map<String, RegisteredTool> registered = new HashMap<>();
        toolCallbacks.forEach((name, callback) -> {
            ToolDefinition definition = callback.getToolDefinition();
            registered.put(name, new RegisteredTool(callback, definition, validateDefinition(name, definition)));
        });
        this.tools = Map.copyOf(registered);
        this.asyncLogisticsService = Objects.requireNonNull(asyncLogisticsService, "asyncLogisticsService");
        this.asyncInventoryService = Objects.requireNonNull(asyncInventoryService, "asyncInventoryService");
        this.auditingTransport = Objects.requireNonNull(auditingTransport, "auditingTransport");
        this.maskedPrincipal = maskPrincipal(principal);
        if (maxCallsPerWindow <= 0 || windowMillis <= 0) {
            throw new IllegalArgumentException("Rate limit parameters must be positive");
        }
        this.maxCallsPerWindow = maxCallsPerWindow;
        this.windowNanos = TimeUnit.MILLISECONDS.toNanos(windowMillis);
        this.nanoTimeSource = Objects.requireNonNull(nanoTimeSource, "nanoTimeSource");
    }

    // This demo only binds a single required string. Reject schema drift before exposing a tool.
    private String validateDefinition(String name, ToolDefinition definition) {
        if (!ALLOWED_TOOLS.contains(name) || !name.equals(definition.name())) {
            throw new IllegalArgumentException("Unexpected read-only tool registration: " + name);
        }
        JsonNode schema = strictObjectMapper.readTree(definition.inputSchema());
        JsonNode properties = schema.path("properties");
        JsonNode required = schema.path("required");
        if (!"object".equals(schema.path("type").asString(""))
                || !properties.isObject() || properties.size() != 1
                || !required.isArray() || required.size() != 1
                || !schema.path("additionalProperties").isBoolean()
                || schema.get("additionalProperties").asBoolean()) {
            throw new IllegalArgumentException("Expected one required property for " + name);
        }
        String parameter = properties.propertyNames().iterator().next();
        boolean matchesMethod = Arrays.stream(OrderQueryTools.class.getDeclaredMethods())
                .filter(method -> method.isAnnotationPresent(Tool.class))
                .filter(method -> name.equals(method.getAnnotation(Tool.class).name()))
                .anyMatch(method -> method.getParameterCount() == 1
                        && method.getParameterTypes()[0] == String.class
                        && parameter.equals(method.getParameters()[0].getName()));
        if (!matchesMethod || !parameter.equals(required.get(0).asString(""))
                || !"string".equals(properties.get(parameter).path("type").asString(""))
                || FORBIDDEN_IDENTITY_PARAMS.contains(parameter.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("Tool schema does not match the query method: " + name);
        }
        return parameter;
    }

    public boolean isWhitelistedTool(String toolName) {
        return toolName != null && tools.containsKey(toolName);
    }

    /** Returns the registered Spring AI {@link ToolDefinition}s in deterministic name order. */
    public List<ToolDefinition> getRegisteredToolDefinitions() {
        return tools.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(entry -> entry.getValue().definition())
                .toList();
    }

    /**
     * Validates raw tool JSON strictly without consuming quota, returning the validated parameter
     * value so the orchestrator can verify workflow invariants (e.g. matching order trackingNo/skuId)
     * before dispatching.
     */
    public ParamValidation validateArguments(String toolName, String rawJsonArgs) {
        if (!isWhitelistedTool(toolName)) {
            return ParamValidation.fail("UNAUTHORIZED_TOOL", "Tool is not in read-only whitelist");
        }
        String expectedParam = tools.get(toolName).parameter();
        if (rawJsonArgs == null || rawJsonArgs.isBlank()) {
            return ParamValidation.fail("INVALID_ARGUMENT", "Tool arguments must not be blank");
        }
        if (rawJsonArgs.length() > MAX_RAW_JSON_CHARS) {
            return ParamValidation.fail("INPUT_TOO_LARGE", "Tool arguments exceed size limit");
        }

        JsonNode root;
        try {
            root = strictObjectMapper.readTree(rawJsonArgs);
        } catch (RuntimeException e) {
            return ParamValidation.fail("INVALID_ARGUMENT",
                    "Tool arguments must be strict JSON without duplicate keys or trailing content");
        }
        if (root == null || !root.isObject()) {
            return ParamValidation.fail("INVALID_ARGUMENT", "Tool arguments must be a JSON object");
        }

        for (String fieldName : root.propertyNames()) {
            if (FORBIDDEN_IDENTITY_PARAMS.contains(fieldName.toLowerCase(Locale.ROOT))) {
                return ParamValidation.fail("FORBIDDEN_IDENTITY_PARAM",
                        "Extra identity parameters are forbidden");
            }
            if (!expectedParam.equals(fieldName)) {
                return ParamValidation.fail("INVALID_ARGUMENT", "Unexpected tool parameter");
            }
        }

        JsonNode valueNode = root.get(expectedParam);
        if (valueNode == null || !valueNode.isString()) {
            return ParamValidation.fail("INVALID_ARGUMENT",
                    "Parameter " + expectedParam + " must be a string");
        }
        String paramValue = valueNode.asString();
        if (!SAFE_ID_PATTERN.matcher(paramValue).matches()) {
            return ParamValidation.fail("INVALID_ARGUMENT",
                    "Parameter " + expectedParam + " has invalid format or length");
        }
        String canonicalJson = strictObjectMapper.writeValueAsString(Map.of(expectedParam, paramValue));
        return ParamValidation.ok(paramValue, canonicalJson);
    }

    /** Records an orchestrator-level workflow rejection in the redacted audit log without RPC. */
    public ToolOutcome recordWorkflowRejection(String taskId, String toolName,
                                               String code, String message) {
        long nowNanos = nanoTimeSource.getAsLong();
        recordAudit(taskId, toolName, "none", nowNanos, "REJECTED", code);
        return ToolOutcome.rejected(sanitizeToolName(toolName), code, message);
    }

    /** Executes a single synchronous Spring AI {@link ToolCallback} under full read-only guardrails. */
    public ToolOutcome invokeSync(String taskId, TaskBudget budget,
                                  String toolName, String rawJsonArgs) {
        Objects.requireNonNull(budget, "TaskBudget cannot be null");
        long startNanos = nanoTimeSource.getAsLong();
        ParamValidation validation = validateAndConsumeQuota(taskId, budget, toolName, rawJsonArgs, startNanos);
        if (!validation.allowed()) {
            return ToolOutcome.rejected(sanitizeToolName(toolName), validation.code(), validation.message());
        }

        ToolCallback callback = tools.get(toolName).callback();
        var invocation = auditingTransport.begin(budget.deadline());
        try {
            // Pass canonical re-serialized JSON so execution parser sees exact validated input.
            String jsonResult = budget.deadline().call(() ->
                    invocation.run(() -> callback.call(validation.canonicalJson())));
            String requestId = invocation.requestId();
            recordAudit(taskId, toolName, requestId, startNanos, "OK", "OK");
            return ToolOutcome.success(toolName, requestId, jsonResult, null);
        } catch (TimeoutException e) {
            return timeout(taskId, toolName, invocation.requestId(), startNanos, "Task deadline exceeded");
        } catch (RuntimeException e) {
            String requestId = invocation.requestId();
            RpcStatusCode statusCode = extractStatusCode(e);
            String code = statusCode != null ? statusCode.name() : "TOOL_ERROR";
            String safeMessage = statusCode != null ? statusCode.getMessage() : "Tool execution failed";
            recordAudit(taskId, toolName, requestId, startNanos, "ERROR", code);
            return ToolOutcome.error(toolName, requestId, code, safeMessage);
        }
    }

    /**
     * Executes an asynchronous RPC branch for a pre-registered downstream tool
     * ({@code query_logistics} or {@code query_inventory}) over the shared Netty connection.
     */
    public CompletableFuture<ToolOutcome> invokeAsyncDownstream(
            String taskId,
            TaskBudget budget,
            String toolName,
            String rawJsonArgs,
            long timeoutMillis) {
        Objects.requireNonNull(budget, "TaskBudget cannot be null");
        long startNanos = nanoTimeSource.getAsLong();
        ParamValidation validation = validateAndConsumeQuota(taskId, budget, toolName, rawJsonArgs, startNanos);
        if (!validation.allowed()) {
            return CompletableFuture.completedFuture(
                    ToolOutcome.rejected(sanitizeToolName(toolName), validation.code(), validation.message()));
        }

        var invocation = auditingTransport.begin(budget.deadline());
        CompletableFuture<?> rpcFuture;
        try {
            rpcFuture = invocation.run(() -> switch (toolName) {
                case OrderQueryTools.TOOL_QUERY_LOGISTICS ->
                        asyncLogisticsService.queryLogistics(validation.paramValue());
                case OrderQueryTools.TOOL_QUERY_INVENTORY ->
                        asyncInventoryService.queryInventory(validation.paramValue());
                default -> {
                    recordAudit(taskId, toolName, "none", startNanos, "REJECTED", "UNAUTHORIZED_TOOL");
                    yield null;
                }
            });
        } catch (RuntimeException e) {
            String requestId = invocation.requestId();
            RpcStatusCode statusCode = extractStatusCode(e);
            String code = statusCode != null ? statusCode.name() : "TOOL_ERROR";
            recordAudit(taskId, toolName, requestId, startNanos, "ERROR", code);
            return CompletableFuture.completedFuture(ToolOutcome.error(toolName, requestId, code, code));
        }

        if (rpcFuture == null) {
            return CompletableFuture.completedFuture(
                    ToolOutcome.rejected(sanitizeToolName(toolName),
                            "UNAUTHORIZED_TOOL", "Tool does not support async downstream dispatch"));
        }

        String requestId = invocation.requestId();
        long waitNanos = Math.min(TimeUnit.MILLISECONDS.toNanos(timeoutMillis), budget.deadline().remainingNanos());
        // Timeout the waiting copy so cancellation can still reach the original RPC future.
        return rpcFuture.copy()
                .orTimeout(waitNanos, TimeUnit.NANOSECONDS)
                .handle((value, throwable) -> {
                    if (budget.deadline().expired()) {
                        rpcFuture.cancel(true);
                        return timeout(taskId, toolName, requestId, startNanos, "Task deadline exceeded");
                    }
                    if (throwable == null) {
                        String json = strictObjectMapper.writeValueAsString(value);
                        recordAudit(taskId, toolName, requestId, startNanos, "OK", "OK");
                        return ToolOutcome.success(toolName, requestId, json, value);
                    }
                    Throwable cause = unwrap(throwable);
                    if (cause instanceof TimeoutException) {
                        rpcFuture.cancel(true);
                        return timeout(taskId, toolName, requestId, startNanos,
                                "Tool timed out after " + timeoutMillis + " ms");
                    }
                    RpcStatusCode statusCode = extractStatusCode(cause);
                    String code = statusCode != null ? statusCode.name() : "TOOL_ERROR";
                    String safeMessage = statusCode != null ? statusCode.getMessage() : "Tool execution failed";
                    recordAudit(taskId, toolName, requestId, startNanos, "ERROR", code);
                    return ToolOutcome.error(toolName, requestId, code, safeMessage);
                });
    }

    private ToolOutcome timeout(String taskId, String toolName, String requestId, long startNanos, String message) {
        String code = RpcStatusCode.DEADLINE_EXCEEDED.name();
        recordAudit(taskId, toolName, requestId, startNanos, "TIMEOUT", code);
        return ToolOutcome.error(toolName, requestId, code, message);
    }

    public List<AuditRecord> getAuditRecords() {
        return List.copyOf(auditRecords);
    }

    private ParamValidation validateAndConsumeQuota(String taskId, TaskBudget budget,
                                                    String toolName, String rawJsonArgs,
                                                    long nowNanos) {
        ParamValidation validation = validateArguments(toolName, rawJsonArgs);
        if (!validation.allowed()) {
            recordAudit(taskId, toolName, "none", nowNanos, "REJECTED", validation.code());
            return validation;
        }
        if (budget.deadline().expired()) {
            recordAudit(taskId, toolName, "none", nowNanos, "TIMEOUT", "DEADLINE_EXCEEDED");
            return ParamValidation.fail("DEADLINE_EXCEEDED", "Task deadline exceeded");
        }
        if (!tryAcquireRateLimit(nowNanos)) {
            recordAudit(taskId, toolName, "none", nowNanos, "REJECTED", "RATE_LIMITED");
            return ParamValidation.fail("RATE_LIMITED", "Tool call rate limit exceeded");
        }
        if (!budget.tryConsume()) {
            if (budget.deadline().expired()) {
                recordAudit(taskId, toolName, "none", nowNanos, "TIMEOUT", "DEADLINE_EXCEEDED");
                return ParamValidation.fail("DEADLINE_EXCEEDED", "Task deadline exceeded");
            }
            recordAudit(taskId, toolName, "none", nowNanos, "REJECTED", "BUDGET_EXHAUSTED");
            return ParamValidation.fail("BUDGET_EXHAUSTED", "Per-task tool call budget exhausted");
        }
        return validation;
    }

    private synchronized boolean tryAcquireRateLimit(long nowNanos) {
        long cutoff = nowNanos - windowNanos;
        while (!callTimestampsNanos.isEmpty() && callTimestampsNanos.peekFirst() <= cutoff) {
            callTimestampsNanos.pollFirst();
        }
        if (callTimestampsNanos.size() >= maxCallsPerWindow) {
            return false;
        }
        callTimestampsNanos.addLast(nowNanos);
        return true;
    }

    private void recordAudit(String taskId, String toolName, String requestId,
                             long startNanos, String outcome, String reason) {
        long elapsedMillis = Math.max(0L,
                TimeUnit.NANOSECONDS.toMillis(nanoTimeSource.getAsLong() - startNanos));
        auditRecords.add(new AuditRecord(
                taskId, sanitizeToolName(toolName), maskedPrincipal, requestId,
                elapsedMillis, outcome, reason));
    }

    static String sanitizeToolName(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return "unknown:<empty>";
        }
        if (ALLOWED_TOOLS.contains(toolName)) {
            return toolName;
        }
        StringBuilder safe = new StringBuilder("unknown:");
        int appended = 0;
        for (int i = 0; i < toolName.length() && appended < MAX_AUDIT_UNKNOWN_TOOL_LEN; i++) {
            char c = toolName.charAt(i);
            if (c >= 0x20 && c <= 0x7E) {
                safe.append(c);
            } else {
                safe.append('_');
            }
            appended++;
        }
        if (toolName.length() > MAX_AUDIT_UNKNOWN_TOOL_LEN) {
            safe.append("...");
        }
        return safe.toString();
    }

    private static RpcStatusCode extractStatusCode(Throwable throwable) {
        Throwable cur = throwable;
        while (cur != null) {
            if (cur instanceof RpcException rpcException) {
                return rpcException.getStatusCode();
            }
            if (cur instanceof ToolExecutionException && cur.getCause() != null) {
                cur = cur.getCause();
                continue;
            }
            cur = cur.getCause();
        }
        return null;
    }

    private static Throwable unwrap(Throwable throwable) {
        Throwable cur = throwable;
        while (cur instanceof CompletionException && cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur;
    }

    static String maskPrincipal(String principal) {
        if (principal == null || principal.isBlank()) {
            return "anonymous";
        }
        if (principal.length() <= 2) {
            return "**";
        }
        return principal.charAt(0) + "***" + principal.charAt(principal.length() - 1);
    }

    /** Construct once per question. The clock starts here, never once per turn. */
    public static final class TaskBudget {
        private final AtomicInteger remaining;
        private final TaskDeadline deadline;

        public TaskBudget(int maxCalls) {
            this(maxCalls, Duration.ofSeconds(45));
        }

        public TaskBudget(int maxCalls, Duration timeout) {
            this.deadline = new TaskDeadline(timeout);
            if (maxCalls < 0) {
                throw new IllegalArgumentException("maxCalls must be >= 0");
            }
            this.remaining = new AtomicInteger(maxCalls);
        }

        public TaskDeadline deadline() {
            return deadline;
        }

        public boolean tryConsume() {
            while (!deadline.expired()) {
                int current = remaining.get();
                if (current <= 0) {
                    return false;
                }
                if (remaining.compareAndSet(current, current - 1)) {
                    return true;
                }
            }
            return false;
        }

        public int remaining() {
            return remaining.get();
        }
    }

    public record AuditRecord(String taskId,
                              String toolName,
                              String maskedPrincipal,
                              String requestId,
                              long elapsedMillis,
                              String outcome,
                              String reason) {
    }

    public record ToolOutcome(String toolName,
                              String requestId,
                              boolean success,
                              String code,
                              String message,
                              String jsonPayload,
                              Object typedPayload) {
        static ToolOutcome success(String toolName, String requestId,
                                   String jsonPayload, Object typedPayload) {
            return new ToolOutcome(toolName, requestId, true, "OK", "OK", jsonPayload, typedPayload);
        }

        static ToolOutcome rejected(String toolName, String code, String message) {
            return new ToolOutcome(toolName, "none", false, code, message, null, null);
        }

        static ToolOutcome error(String toolName, String requestId, String code, String message) {
            return new ToolOutcome(toolName, requestId, false, code, message, null, null);
        }
    }

    public record ParamValidation(boolean allowed, String paramValue, String canonicalJson,
                                  String code, String message) {
        static ParamValidation ok(String paramValue, String canonicalJson) {
            return new ParamValidation(true, paramValue, canonicalJson, "OK", "OK");
        }

        static ParamValidation fail(String code, String message) {
            return new ParamValidation(false, null, null, code, message);
        }
    }
}
