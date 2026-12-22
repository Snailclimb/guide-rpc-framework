# 订单助手工具校验与身份鉴权

本次只处理订单助手的三件事，按下面的顺序交付。保留 Mock、真实模型、现有超时与审计逻辑。普通 RPC 请求沿用现有协议，不新增依赖。

## 1. 统一工具参数定义

- 以 Spring AI 生成的 ToolDefinition 为输入。在构建只读工具集时检查注册名、允许的工具、参数名、类型和必填约束。只支持当前示例用到的单个必填字符串。
- 请求校验使用注册时解析的参数名。保留显式只读白名单、业务编号格式校验、重复字段与额外字段拒绝规则。模型无权传入身份。
- 验收时分别传入正确、冲突、缺失和错误类型的定义。配置错误在初始化时失败，非法调用在发 RPC 之前被拒绝。

## 2. 按请求验证身份和数据归属

- 本地示例在可信启动代码中为两个用户准备有过期时间的随机凭证。客户端为代理绑定凭证，共享同一个 Netty 客户端和连接。凭证只随受保护的请求传递，不放进工具参数、日志和返回值。
- 受保护的本地服务在调用业务方法前验证凭证，只把验证得到的用户写入本次请求的 RpcContext。请求结束恢复上下文。普通请求访问受保护服务、伪造和过期凭证都返回 UNAUTHENTICATED。
- 订单、物流服务按已验证身份核对归属，库存服务也要求登录。通过直接代理调用验证绕过工具仍然受限。
- 验收覆盖正常查询、未登录、过期和越权。检查业务计数、错误码和既有 RPC 兼容性。凭证仅限回环地址演示，不引入登录系统、跨主机明文认证或通用权限框架。

## 3. 回归、并发演示与文档

- 用两个用户在同一连接并发查询真实的本地服务，验证各自的结果、交叉访问、后续请求与身份隔离。
- 覆盖伪造工具、身份字段、错误单号、重复调用。分别检查工具审计、RPC 请求和服务执行情况，区分拒绝发生在哪一层。
- 提供可复现的本地演示命令，同步 README、上下文说明和专栏配套示例。运行包含 AI 示例的 Maven verify 和离线 Mock 演示，不需要模型密钥。

## 4. 收尾复核与真实联调

- 修复前已复现提问指定 `10001`、模型填入同用户的 `10002` 时服务端执行了一次查单。服务端授权检查放行，但查到的发货状态与用户要查的订单相反。
- 在编排入口解析原始提问，缺号和多号先澄清。只识别演示使用的五位订单号。模型给出的参数通过原有校验后，查单前比对目标。错号中止同轮其余调用与后续模型轮次。Mock 与真实模型共用规则，不新增协议字段或依赖。
- 用脚本测试同轮错号后再发正确号码，用本地 HTTP 替身测试真实适配路径。两种情况都应产生零次业务 RPC。旧用例使用与场景对应的用户提问，继续核对已有错误码。
- 使用百炼 `qwen-plus` 各查询一次模拟订单 `10001`、`10002` 和 `20001`。按订单、物流、库存计数，实测分别为 1/1/1、1/0/1、1/0/0。前两笔库存为 42 件和 15 件，第三笔返回 `PERMISSION_DENIED`。每次问答各自复用连接，6 个审计编号均与服务端日志匹配。真实样本只用于联调，自动化使用离线替身。

## 验收对照

| 关注点 | 实现入口 | 回归用例 |
| --- | --- | --- |
| 启动时识别冲突，运行时保留业务格式检查 | `ReadOnlyToolGuardrail.validateDefinition`、`validateArguments` | `ToolDefinitionTest` |
| 代理携带凭证，服务端生成本次调用的身份 | `DemoSessions.Session.bind`、`NettyRpcServerHandler.handleRequest` | `OrderIdentityTest` |
| 普通 RPC 格式保持不变，带凭证的消息使用类型 5 | `RpcMessageCodec`、`CredentialedRequest` | `RpcMessageCodecTest`，覆盖 Kryo、Protostuff 和 Hessian |
| 订单与运单归属、非法工具与参数、重复请求的审计 | `LocalOrderServices`、`OrderQueryOrchestrator` | `OrderAssistantPhase2Test` |
| 两个用户共用一条连接，服务端并发处理后仍能各自查单 | `NettyRpcClient.withLocalCredential`、`RpcContext` | `OrderIdentityTest.twoUsersShareOneChannel` |

在项目根目录执行以下命令即可单独运行本次涉及的测试。

```bash
mvn -Pai-examples -pl example-spring-ai -am test \
  -Dtest=ToolDefinitionTest,RpcMessageCodecTest,OrderIdentityTest,OrderAssistantPhase2Test \
  -Dsurefire.failIfNoSpecifiedTests=false
```

完整回归执行 `mvn verify -Pai-examples`。本机 HTTP 模拟服务覆盖模型接口交互，离线演示的运行步骤见 [README](./README.md)。

## 范围限制

- 只支持本示例的单个必填字符串参数。新增多参数工具时需要一起调整注册和运行时校验。
- 仅本机 Netty 回环连接启用示例凭证，默认 15 分钟过期。没有 TLS，也没有跨进程会话服务。普通 Netty 和 Socket 示例继续按原方式运行。
- 受保护服务先验证凭证，再在业务层判断归属。库存是已登录用户共享的目录。按用户隔离的数据包括订单和运单。
