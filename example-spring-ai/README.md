# example-spring-ai

`example-spring-ai` 是 `guide-rpc-framework` 的可选 Spring AI 示例模块，仅在显式启用 Maven profile `-Pai-examples` 时参与构建。

默认构建（`mvn verify`）不包含本模块；核心模块（`rpc-framework-common`、`rpc-framework-simple`）以及已有 Socket / Netty / Spring 示例均不依赖 Spring AI。

第一阶段（同连接并发基线、有界业务线程池配置项与 `RpcContext` 边界）见 [rpc-framework-simple/CONCURRENCY_AND_CONTEXT.md](../rpc-framework-simple/CONCURRENCY_AND_CONTEXT.md)。

## 1. 依赖版本与冲突收敛

- JDK：`25.0.2`（Temurin，`maven.compiler.release=25`）
- Maven：`3.9.14`
- Spring Framework（父 POM 基线）：`7.0.8`
- Spring AI：`org.springframework.ai:spring-ai-model:2.1.0`

本模块在自身 `<dependencyManagement>` 中收敛了以下传递冲突（不影响核心模块与已有示例）：

| 依赖 | 冲突来源 | 本模块收敛版本 |
| --- | --- | --- |
| `org.springframework:spring-messaging` | `spring-ai-model:2.1.0` 引入 `7.1.0`，父 POM 管理其余 Spring 模块为 `7.0.8` | `7.0.8` |
| `tools.jackson.core:jackson-core` | `victools:jsonschema-generator:5.0.0` 引入 `3.0.3`，`jackson-databind:3.1.8` 引入 `3.1.8` | `3.1.8` |
| `tools.jackson.core:jackson-databind` | `victools:jsonschema-generator:5.0.0` 引入 `3.0.3`，`spring-ai-model:2.1.0` 引入 `3.1.8` | `3.1.8` |
| `io.micrometer:micrometer-observation` | `spring-context:7.0.8` 引入 `1.16.6`，`spring-ai-model:2.1.0` / `micrometer-core:1.18.0` 引入 `1.18.0` | `1.18.0` |
| `org.jspecify:jspecify` | `spring-core:7.0.8` / `context-propagation:1.2.1` 引入 `1.0.0`，`micrometer-core:1.18.0` / `reactor-core:3.9.0` 引入 `1.0.1` | `1.0.1` |

## 2. 示例结构（02 → 07A → 06）

- **本机 RPC 服务**（`LocalOrderServices`）：`OrderService`、`LogisticsService`、`InventoryService` 运行在同一 JVM 的回环地址与端口，使用真实 `NettyRpcServer.startLocal("127.0.0.1", 0)`、真实编解码与 `NettyRpcServerHandler`，不依赖外部注册中心与外部模型 API Key。服务端固定测试主体 `user-1001`，对订单和运单独立校验归属（直连越权同样返回 `PERMISSION_DENIED`）。
- **手写 Spring AI 只读工具与护栏**（`OrderQueryTools`、`ReadOnlyToolGuardrail`、`AuditingRpcTransport`）：
  - 白名单仅含 `query_order`、`query_logistics`、`query_inventory`。
  - 严格 JSON 解析（启用 Jackson `STRICT_DUPLICATE_DETECTION` 与 `FAIL_ON_TRAILING_TOKENS`，拒绝重复键、尾随内容、非字符串类型、超长输入与伪造身份参数），并将规范化 JSON 传给 `ToolCallback`，保证校验与执行解析一致。
  - 强制要求非空 `TaskBudget`（不接受 `null` 无限额），并行分支与同步调用共享原子限频与总次数预算。
  - 脱敏审计记录任务号、工具名（未知工具名去控制符并截断）、脱敏主体（`u***1`）、真实 RPC `requestId`、耗时、结果与原因。
- **并行路径为何走异步代理以及如何复用校验**：
  - Spring AI 的 `ToolCallback.call(String)` 为同步签名，无法直接在同一线程上并行投递两路 RPC；因此 `ReadOnlyToolGuardrail.invokeAsyncDownstream` 复用同一份已注册 `toolCallbacks` 白名单检查、严格 JSON 校验、限频、任务预算与脱敏审计，仅在校验通过后通过预注入的 `AsyncLogisticsService` / `AsyncInventoryService`（`RpcClientProxy.getAsyncProxy`）在同一 Netty `Channel` 上并行投递，且不允许模型或调用方传入任意调用目标。
- **编排层不变量与固定脚本模型**（`OrderQueryOrchestrator`、`ScriptedOrderChatModel`）：
  - 支持直接用中文提问（如 `订单 10001 发货了吗？还有库存吗？`），通过 Jackson 序列化构造工具参数，不拼接用户文本；最终中文摘要引用实际查单/物流/库存结果。
  - 编排层独立于模型强制约束流程：必须先成功查到一笔订单，才允许按该订单返回的 `trackingNo` / `skuId` 发起下游查询；未发货禁止查物流；拒绝乱序、同轮夹带下游、参数不匹配及重复分支，被拒不新增服务端调用并写入脱敏审计。
  - 各分支独立超时（仅结束本地等待，不发远程取消），返回不可变快照 `data / missing / errors`，迟到结果不改写输出。

## 3. 构建、测试与演示命令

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
  -Dtest=SpringAiToolCompatibilityTest,OrderAssistantPhase2Test \
  -Dsurefire.failIfNoSpecifiedTests=false
```

4. **只带 runtime 依赖运行演示入口 `github.javaguide.ai.OrderAssistantDemoMain`**：

```bash
mvn -Pai-examples -pl example-spring-ai -am compile dependency:build-classpath \
  -Dmdep.outputFile=target/runtime-classpath.txt -DincludeScope=runtime
java -cp "example-spring-ai/target/classes:$(cat example-spring-ai/target/runtime-classpath.txt)" \
  github.javaguide.ai.OrderAssistantDemoMain
```

### 预期输出要点

- 启动后打印本地 `NettyRpcServer` 地址与复用的单条 Netty `Channel` ID（全部 4 组演示复用同一 `channelId`）。
- **Demo 1（正常订单 10001）**：中文摘要包含运单 `TRK-9001`、快递节点与库存 `42` 件；服务端计数 `order=1, logistics=1, inventory=1`。
- **Demo 2（未发货 10002）**：中文摘要明确说明尚未发货（未查询物流）并给出库存 `15` 件；服务端计数 `order=1, logistics=0, inventory=1`，`missing=[]`。
- **Demo 3（跨用户 20001）**：中文摘要提示 `PERMISSION_DENIED` 且未发起下游查询；服务端计数 `order=1, logistics=0, inventory=0`。
- **Demo 4（物流超时）**：中文摘要明确物流查询超时/状态未知，同时仍给出库存 `42` 件；`missing=[logistics]`，`errors` 含 `query_logistics` 与 `DEADLINE_EXCEEDED`。
- **Redacted Audit Log**：打印各次调用的脱敏主体 `u***1` 与真实 Netty `requestId`。

### 资源关闭流程

`OrderAssistantDemoMain` 在 `finally` 中依次放行超时演示闩锁、清理服务钩子、关闭 `NettyRpcClient`（取消未完成请求并关闭连接与 `eventLoopGroup`）、关闭 `NettyRpcServer`（关闭监听通道、`bossGroup`、自有业务线程池与 `workerGroup`），进程正常退出（退出码 `0`）。
