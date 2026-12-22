# example-spring-ai

`example-spring-ai` 是 `guide-rpc-framework` 的可选 Spring AI 示例模块，仅在显式启用 Maven profile `-Pai-examples` 时参与构建。

默认构建（`mvn verify`）不包含本模块；核心模块（`rpc-framework-common`、`rpc-framework-simple`）以及已有 Socket / Netty / Spring 示例均不依赖 Spring AI。

同连接并发、业务线程池与调用上下文见[并发和上下文说明](../rpc-framework-simple/CONCURRENCY_AND_CONTEXT.md)。工具注册、身份校验和回归用例见[订单助手开发方案](./TOOL_VALIDATION_AND_IDENTITY.md)。

## 1. 依赖版本与冲突收敛

- JDK：`25.0.2`（Temurin，`maven.compiler.release=25`）
- Maven：`3.9.14`
- Spring Framework（父 POM 基线）：`7.0.8`
- Spring AI：`org.springframework.ai:spring-ai-model:2.1.0`、`org.springframework.ai:spring-ai-client-chat:2.1.0`

本模块在自身 `<dependencyManagement>` 中收敛了以下传递冲突（不影响核心模块与已有示例）：

| 依赖 | 冲突来源 | 本模块收敛版本 |
| --- | --- | --- |
| `org.springframework:spring-messaging` | `spring-ai-model:2.1.0` 引入 `7.1.0`，父 POM 管理其余 Spring 模块为 `7.0.8` | `7.0.8` |
| `tools.jackson.core:jackson-core` | `victools:jsonschema-generator:5.0.0` 引入 `3.0.3`，`jackson-databind:3.1.8` 引入 `3.1.8` | `3.1.8` |
| `tools.jackson.core:jackson-databind` | `victools:jsonschema-generator:5.0.0` 引入 `3.0.3`，`spring-ai-model:2.1.0` 引入 `3.1.8` | `3.1.8` |
| `io.micrometer:micrometer-observation` | `spring-context:7.0.8` 引入 `1.16.6`，`spring-ai-model:2.1.0` / `micrometer-core:1.18.0` 引入 `1.18.0` | `1.18.0` |
| `org.jspecify:jspecify` | `spring-core:7.0.8` / `context-propagation:1.2.1` 引入 `1.0.0`，`micrometer-core:1.18.0` / `reactor-core:3.9.0` 引入 `1.0.1` | `1.0.1` |

## 2. 示例结构（Mock 离线 + `--real` 真实模型）

- **本机 RPC 服务**。订单、物流和库存服务使用回环地址和系统分配的端口，走真实 Netty 连接，无需注册中心。Mock 和真实模型默认都用第一位用户的会话。
- **基于绑定表的 Spring AI 只读工具自动注册与护栏**（`RpcToolRegistrar`、`ReadOnlyToolGuardrail`、`AuditingRpcTransport`，保留 `OrderQueryTools` 作为手写对照）：
  - `OrderService`、`LogisticsService`、`InventoryService` 三个同步接口直接标注 `@Tool` / `@ToolParam`，由 `RpcToolRegistrar.ORDER_ASSISTANT_BINDINGS` 维护唯一绑定表（限定 `query_order`、`query_logistics`、`query_inventory` 及其声明接口、方法名、预期参数名和返回类型）。启动时校验公开接口直接声明的抽象方法、签名、注解原值与默认选项，全部通过后再按当前会话的 `RpcClientProxy` 创建同步代理并经 `ToolDefinitions.from(method)` 与 `MethodToolCallback.builder()` 组装回调；不扫描类路径、不跨会话缓存代理、注册阶段不发起业务 RPC。物流与库存的并行下游继续复用手动创建的异步代理。
  - `ReadOnlyToolGuardrail` 共用同一绑定表校验注册进来的 `ToolDefinition`（允许测试和局部场景传入合法子集，订单助手默认入口要求三项齐全）：要求映射键与定义名一致、Schema 仅含一个预期名称的必填字符串字段且 `additionalProperties=false`，定义冲突时直接停止初始化。编号格式和数据归属仍由 Java 代码检查。
  - 严格 JSON 解析（启用 Jackson `STRICT_DUPLICATE_DETECTION` 与 `FAIL_ON_TRAILING_TOKENS`，拒绝重复键、尾随内容、非字符串类型、超长输入与伪造身份参数），并将规范化 JSON 传给 `ToolCallback`，保证校验与执行解析一致。
  - 强制要求非空 `TaskBudget`（不接受 `null` 无限额），并行分支与同步调用共享原子限频与总次数预算。
  - 脱敏审计记录任务号、工具名（未知工具名去控制符并截断）、脱敏主体（`u***1`）、真实 RPC `requestId`、耗时、结果与原因。
- **Spring AI 2.1 `ChatClient` + 显式编排循环**（`OrderQueryOrchestrator`、`OpenAiCompatibleChatModel`、`ScriptedOrderChatModel`）：
  - Mock 模式与 `--real` 真实模型模式共用同一条 Spring AI 2.1 `ChatClient` 编排路径，并在 `ToolCallingAdvisor` 上禁用自动工具执行；`OpenAiCompatibleChatModel` 在构造时直接校验并固化来自 `ReadOnlyToolGuardrail` 的三个 `@Tool` `ToolDefinition` 与 JSON Schema，每轮请求均发送完整 `tools` 与 `tool_choice="auto"`，不向自动调用层交出可执行 `ToolCallback`。
  - 编排层独立于模型强制约束流程：限制每轮工具调用数量（上限 4）与总轮次（上限 4），异常响应（如 `finish_reason=length/content_filter`、重复 `tool_call` ID、非字符串 `arguments`）或轮次耗尽明确失败、不伪造成功；若模型未发起 `query_order` 即直接编造答案，明确标记 `NO_TOOL_CALL_UNVERIFIED` 并提示未经本地 RPC 核验；必须先成功查到一笔订单，才允许按该订单返回的 `trackingNo` / `skuId` 并行发起下游异步 RPC 代理（复用同一份注册校验与单条 Netty `Channel`）；未发货禁止查物流，拒绝乱序、错参及重复分支。
  - `OpenAiCompatibleChatModel` 基于 JDK `HttpClient`（实现 `AutoCloseable` 随演示结束关闭）对接 OpenAI 兼容 Chat Completions 接口：仅允许 `https://`（或明确回环字面量 `localhost` / `127.x.y.z` / `::1` 的 `http://` 测试地址，不通过 DNS 解析放行任意域名），拒绝含换行/控制字符的畸形 API Key，禁用跨站重定向（`Redirect.NEVER`），具备有限连接/请求超时，错误、日志、命令行报错与 `toString()` 均不回显 API Key、完整 URL、原始 CLI 参数或原始错误体。

### 先确认用户要查哪一笔

订单 `10001` 已发货，`10002` 未发货。两笔都属于第一位用户。只检查订单归属，无法发现模型把第一笔写成了第二笔。

[OrderQuestion](./src/main/java/github/javaguide/ai/order/orchestrator/OrderQuestion.java) 按演示数据的五位数字格式识别目标。可以输入 `订单 10001 发货了吗？`、`订单号：10001`、`query order: 10001` 或单独的 `10001`。重复同一个编号只算一笔。这个规则只面向单笔查询，遇到其他独立的五位数时会保守地要求澄清。工具参数本身仍按字符串校验。

| 场景 | 结果 | 模型请求 / 业务 RPC |
| --- | --- | --- |
| 缺少可识别的编号，或只给了日期、SKU、运单号 | `ORDER_ID_MISSING`，提示提供订单号 | 0 / 0 |
| 同时指定 `10001` 和 `10002` | `ORDER_ID_AMBIGUOUS`，提示只选一笔 | 0 / 0 |
| 问 `10001`，模型首轮填了 `10002` | `ARGUMENT_MISMATCH`，本次问答立即结束 | 1 / 0 |

首次查单先检查 JSON、身份字段和参数格式，再精确比较订单号。错号不会占用工具额度，审计记录里的 `requestId` 为 `none`。可用 `OrderAssistantPhase2Test.wrongOrderOfSameUserStopsBeforeAnyRpcOrRetry` 和本机 HTTP 测试中的 `real-mismatch` 复现。

### 在同一条连接上验证两个用户

在仓库根目录运行 [OrderIdentityTest](./src/test/java/github/javaguide/ai/order/OrderIdentityTest.java)，无需模型密钥。搜索输出中的 `共享 Channel`，可以看到连接编号和双向越权结果。

```bash
mvn -Pai-examples -pl example-spring-ai -am -Dtest=OrderIdentityTest -Dsurefire.failIfNoSpecifiedTests=false test
```

应用启动时，[DemoSessions](./src/main/java/github/javaguide/ai/order/server/DemoSessions.java) 为两个模拟用户各生成一份随机凭证，默认有效期 15 分钟。两个代理分别绑定自己的会话，共用同一个 Netty 客户端。服务端逐次验证凭证，只把查到的用户标识放进本次调用的 `RpcContext`。订单和物流按用户核对归属，已登录用户共享库存目录。

| 请求 | 拒绝位置与结果 | 业务调用次数 |
| --- | --- | --- |
| 模型传入 `role`、`userId` 或凭证 | 工具参数校验返回 `FORBIDDEN_IDENTITY_PARAM`，审计编号为 `none` | 0 |
| 直连时凭证缺失、无效或过期 | Netty 服务端返回 `UNAUTHENTICATED` | 0 |
| 第一位用户查第二位用户的订单 `20001` | 订单服务返回 `PERMISSION_DENIED` | 1 |
| 两人同时查自己的物流 | 分别查到订单 `10001`、`20001` 的物流 | 各 1 次 |

凭证只在本机回环连接上传递。示例没有 TLS、真实登录或跨进程共享的会话存储。普通 RPC 客户端继续使用原请求格式。详见[协议和上下文边界](../rpc-framework-simple/CONCURRENCY_AND_CONTEXT.md)。

### 回答依据与整次问答的截止时间

模型提出工具调用，返回非空的最终文本后对话结束。程序用 [OrderSummary](./src/main/java/github/javaguide/ai/order/orchestrator/OrderSummary.java) 从本次任务实际取得的订单、物流和库存生成 `finalSummary`。CLI 和结构化结果都不展示模型原文。即使模型把 42 件写成 24 件，用户看到的也是库存服务返回的 42 件。没有取得库存时提示无法确认，物流超时也不会改变订单的发货状态。没有查单就直接回答时保留 `NO_TOOL_CALL_UNVERIFIED`，越权查单保留 `PERMISSION_DENIED`。

每次提问都创建一个 `TaskBudget`。`new ReadOnlyToolGuardrail.TaskBudget(5)` 默认允许 5 次工具调用，从预算创建起共 45 秒。需要缩短等待时可传入第二个参数，例如 `Duration.ofSeconds(15)`。这个时间不包含启动和关闭本机 Netty 服务的开销。

- 每轮模型调用和同步查单共用剩余时间。真实模型的单次 HTTP 请求上限为 30 秒，RPC 客户端请求上限为 5 秒。
- 并行查物流和库存时，每个分支取本地上限与剩余时间中的较小值。Mock 分支默认最多等待 300 毫秒，真实模型模式为 3 秒。
- 仅一个分支超时，仍可把其他结果交给模型。总时间用完后停止新调用，保留已经取得的数据，`errors` 中增加 `toolName=task`、`code=DEADLINE_EXCEEDED`。取消本地等待不能保证已经开始的远端方法停止执行。

## 3. 构建与测试命令

先配置 JDK 25：

```bash
export JAVA_HOME=$HOME/.sdkman/candidates/java/25.0.2-tem
export PATH="$JAVA_HOME/bin:$PATH"
```

1. **默认构建（不启用 AI 示例）**：

```bash
mvn verify
```

2. **含可选 Spring AI 示例的完整构建**：

```bash
mvn verify -Pai-examples
```

3. **单模块运行 Spring AI 测试（带 `-am` 避免依赖本地 `mvn install`）**：

```bash
mvn test -Pai-examples -pl example-spring-ai -am \
  -Dtest=SpringAiToolCompatibilityTest,RpcToolRegistrarTest,ToolDefinitionTest,OrderIdentityTest,OrderAssistantPhase2Test,RealLlmChatClientIntegrationTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```

## 4. 运行演示（默认离线 Mock 与 `--real` 真实模型）

先用同一次 reactor 生成 `runtime` classpath（不引入 `test` 依赖）：

```bash
mvn -Pai-examples -pl example-spring-ai -am compile dependency:build-classpath \
  -Dmdep.outputFile=target/runtime-classpath.txt -DincludeScope=runtime
```

### 4.1 默认离线 Mock 模式（无参数，无需 Key，不外连）

```bash
java -cp "example-spring-ai/target/classes:$(cat example-spring-ai/target/runtime-classpath.txt)" \
  github.javaguide.ai.OrderAssistantDemoMain
```

预期输出要点：
- 全程复用单条 Netty 通道（打印 `Channel reused across all demos: true`）。
- **Demo 1（正常订单 10001）**：中文摘要含运单 `TRK-9001`、快递节点与库存 `42` 件；`order=1, logistics=1, inventory=1`。
- **Demo 2（未发货 10002）**：中文摘要说明尚未发货并给库存 `15` 件；`order=1, logistics=0, inventory=1`，`missing=[]`。
- **Demo 3（跨用户 20001）**：提示 `PERMISSION_DENIED`；`order=1, logistics=0, inventory=0`。
- **Demo 4（物流超时）**：提示物流状态未知且保留库存 `42` 件；`missing=[logistics]`，`errors` 含 `query_logistics` 与 `DEADLINE_EXCEEDED`。
- **Redacted Audit Log**：打印脱敏主体 `u***1` 与真实 Netty `requestId`。

### 4.2 真实大模型模式（`--real`，阿里云百炼 `qwen-plus` 示例）

> **费用与数据外发提醒**：启用 `--real` 后，程序会向 `RPC_AI_BASE_URL` 配置的外部大模型接口发起真实 HTTPS 请求，将产生实际 Token 调用费用；同时会将您输入的中文问题、三个只读工具定义/Schema 以及本地模拟 RPC 返回的订单/物流/库存数据发送给该服务商。请勿在真实模式中输入敏感个人或生产数据，并妥善保管环境变量中的 API Key。

配置环境变量（以阿里云百炼 OpenAI 兼容端点 + `qwen-plus` 为例）：

```bash
export RPC_AI_BASE_URL="https://dashscope.aliyuncs.com/compatible-mode/v1"
export RPC_AI_MODEL="qwen-plus"
export RPC_AI_API_KEY="请替换为您的百炼 API Key"
```

默认问题（查询订单 `10001` 物流与库存）：

```bash
java -cp "example-spring-ai/target/classes:$(cat example-spring-ai/target/runtime-classpath.txt)" \
  github.javaguide.ai.OrderAssistantDemoMain --real
```

自定义中文问题（可选第二个参数，如查询未发货 `10002` 或越权 `20001`）：

```bash
java -cp "example-spring-ai/target/classes:$(cat example-spring-ai/target/runtime-classpath.txt)" \
  github.javaguide.ai.OrderAssistantDemoMain --real "订单 10002 发货了吗？还有库存吗？"
```

行为说明：
- 缺少任一环境变量（`RPC_AI_BASE_URL`、`RPC_AI_MODEL`、`RPC_AI_API_KEY`）、URL 非 `https://`（非回环测试地址）或模式拼错（如 `--reall`）时，程序会立即友好报错并以非零退出码退出，**绝不静默回退到 Mock 模式**。
- 演示结束后在 `finally` 中依次关闭 `NettyRpcClient` 与 `NettyRpcServer`（释放监听通道、`bossGroup`、业务线程池与 `workerGroup`），进程正常退出。
