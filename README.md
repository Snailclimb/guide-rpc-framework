# guide-rpc-framework

中文 | [English](./README-EN.md) · [配套教程](https://javaguide.cn/zhuanlan/handwritten-rpc-framework.html) · [GitHub](https://github.com/Snailclimb/guide-rpc-framework) · [Gitee](https://gitee.com/SnailClimb/guide-rpc-framework)

**guide-rpc-framework** 是一个用 Java 和 Netty 从零实现的教学型 RPC 框架。从一行 `helloService.hello(...)` 开始，你可以跟着代码看客户端如何找到服务、发出请求，以及多个请求共用一条连接时，客户端如何把乱序返回的结果交给正确的调用方。

## 介绍

可以从下面三个入口开始读代码。

- **跑通一次远程调用**。跟着 [HelloService 示例](#快速开始) 启动服务端和客户端，观察 Spring 注解、动态代理和 ZooKeeper 或 Nacos 如何配合完成服务注册与发现。
- **看懂同一连接上的并发请求**。在[并发测试](./rpc-framework-simple/src/test/java/github/javaguide/remoting/transport/netty/server/NettySameConnectionConcurrencyTest.java)中，让请求 A 等待，观察请求 B 如何先返回。再看[服务端调度与调用上下文](./rpc-framework-simple/CONCURRENCY_AND_CONTEXT.md)。
- **用自然语言查询订单**。运行 [Spring AI 订单助手](#spring-ai-订单助手)，看一次提问如何触发订单、物流和库存三次 RPC 调用。默认使用 Mock 模型，无需 API Key 或外部注册中心。

![Guide RPC Framework 整体架构](https://oss.javaguide.cn/github/javaguide/distributed-system/rpc/guide-rpc-framework-architecture.webp)

### 🚀 项目特性

- **网络与协议**。Netty 复用长连接，支持心跳检测、自定义协议、gzip 压缩，以及 Hessian、Kryo、Protostuff 序列化。
- **服务治理**。通过 SPI 切换 ZooKeeper（默认）和 Nacos，通过分组和版本区分服务。提供随机和一致性哈希两种负载均衡实现，默认使用一致性哈希。
- **代理与 Spring 集成**。用 `@RpcService` 发布服务，用 `@RpcReference` 注入同步代理。异步代理由 [`getAsyncProxy`](#同步异步调用与错误处理) 创建，其方法返回 `CompletableFuture<T>`。
- **并发与过载保护**。服务端把每个请求交给有界业务线程池处理，同一连接上的请求可以乱序返回。线程池和队列都满时返回 `RESOURCE_EXHAUSTED`，心跳仍由 Netty I/O 线程处理。
- **调用上下文与错误处理**。`RpcContext` 管理进程内的调用上下文。用 `requestId` 关联请求和响应，用 `RpcStatusCode` 和类型化异常区分超时、取消、传输及业务错误。

### Spring AI 订单助手

> 订单 10001 发货了吗？还有库存吗？

助手先调用 `query_order`。默认的 Mock 脚本拿到运单号就会查物流，方便观察物流和库存如何共用一条 Netty 连接并行查询。

加上 `--real` 后，提示词引导模型按问题选工具。上面的问题查订单和库存就够了。如果改问“订单 10001 到哪儿了？同款还有货吗？”，模型可以在同一轮提出物流和库存两项查询。程序会核对参数，未发货时禁止查物流，查单被拒后禁止继续查询。

模型只能选择三个只读工具。[编排器](./example-spring-ai/src/main/java/github/javaguide/ai/order/orchestrator/OrderQueryOrchestrator.java)校验调用顺序和参数，服务端独立检查订单与运单归属。示例使用模拟业务数据，客户端和服务端通过本机回环地址进行真实 RPC 通信。

**在项目根目录运行**（JDK 25+、Maven 3.9+，以下命令适用于 macOS 和 Linux）。

```bash
mvn -Pai-examples -pl example-spring-ai -am compile dependency:build-classpath \
  -Dmdep.outputFile=target/runtime-classpath.txt -DincludeScope=runtime
java -cp "example-spring-ai/target/classes:$(cat example-spring-ai/target/runtime-classpath.txt)" \
  github.javaguide.ai.OrderAssistantDemoMain
```

默认运行四组 Mock 场景，分别演示正常发货、未发货、越权查询和物流超时。正常场景中，订单 `10001` 的运单号为 `TRK-9001`，库存为 42 件。物流超时时仍能看到库存，物流状态标为未知。

订单助手按 RPC 返回的业务字段生成最终答复，避免直接展示模型写错的库存数字。每次问答默认最多等待 45 秒，超时会保留已查到的数据。

[双用户并发测试](./example-spring-ai/README.md#在同一条连接上验证两个用户)演示了两个用户共用一条 Netty 连接时，服务端如何逐次验证凭证、检查订单归属。该示例仅限本机回环连接。

要通过 OpenAI 兼容的 Chat Completions 接口接入真实模型（如百炼的 `qwen-plus`），按[示例说明](./example-spring-ai/README.md)配置 `RPC_AI_BASE_URL`、`RPC_AI_MODEL`、`RPC_AI_API_KEY`，在启动类名后加 `--real`。该模式会把问题、工具定义和模拟查询结果发送给模型服务商，可能产生费用。请勿输入敏感数据。

默认构建 `mvn verify` 不包含 Spring AI。运行 `mvn verify -Pai-examples` 可同时验证核心框架和 AI 示例，两种构建都无需真实模型密钥。

### 📁 项目结构

```
guide-rpc-framework/
├── rpc-framework-simple/     # RPC 框架核心实现
├── rpc-framework-common/     # 公共工具类和常量
├── hello-service-api/        # 示例服务接口定义
├── example-server/           # 服务提供者示例
├── example-client/           # 服务消费者示例
├── example-spring-ai/        # 可选的 Spring AI 订单助手（Mock / 真实模型）
├── docs/                     # 相关文档
└── images/                   # 项目图片资源
```

### 一个基本的 RPC 框架设计思路

![服务注册、发现和远程调用](./images/rpc-architure.png)

1. **服务注册**。服务端启动时，按接口名、分组和版本生成服务标识，将服务地址注册到 ZooKeeper 或 Nacos。
2. **服务发现与负载均衡**。调用 `helloService.hello(...)` 时，[`RpcClientProxy`](./rpc-framework-simple/src/main/java/github/javaguide/proxy/RpcClientProxy.java) 把方法名和参数封装成请求。客户端查找可用实例，通过负载均衡选出一个地址，直接向服务端发送请求。
3. **网络传输与调度**。客户端序列化请求并按自定义协议编码。服务端解码后，[`NettyRpcServerHandler`](./rpc-framework-simple/src/main/java/github/javaguide/remoting/transport/netty/server/NettyRpcServerHandler.java) 把请求交给业务线程池，工作线程找到对应的服务实现并调用它。
4. **响应关联**。客户端根据 `requestId` 找到对应的 `CompletableFuture` 并填入结果。即使请求 B 比请求 A 先返回，两个调用方也能各自拿到正确的结果。

![RPC 客户端、注册中心和服务端的内部组件](./images/rpc-architure-detail.png)

还可以对照 [Apache Dubbo](https://github.com/apache/dubbo) 的架构图，看看服务提供者和消费者怎样与注册中心交互。

![Apache Dubbo 架构](./images/dubbo-architure.jpg)

### 项目基本情况和可优化点

项目最初使用阻塞式 Socket 和 JDK 序列化。仓库保留了 Socket 示例，方便和 Netty 实现对照。下面记录了已经完成的改进，以及可以继续动手的方向。

- [x] 用 Netty 实现自定义协议、长连接复用、心跳检测和 gzip 压缩
- [x] 通过 SPI 扩展序列化方式、注册中心和负载均衡策略，支持客户端按进程选择路由算法
- [x] 支持 ZooKeeper 和 Nacos，按服务分组和版本区分多个实现
- [x] 集成 Spring，通过注解注册和[消费服务](https://github.com/Snailclimb/guide-rpc-framework/pull/10)
- [x] 通过 [`CompletableFuture` 实现异步 RPC 调用](./docs/使用CompletableFuture优化接受服务提供端返回结果.md)，保留同步代理
- [x] 支持客户端配置序列化、压缩和超时参数，用标准状态码和类型化异常报告失败
- [x] 为配置、协议编解码、代理、异常响应和注册发现补充自动化测试
- [x] 验证同连接并发、线程池过载恢复和请求上下文隔离
- [x] 用 Spring AI 只读工具调用 RPC 服务，支持离线 Mock 和真实模型
- [ ] 支持按服务或方法配置负载均衡策略
- [ ] 补充断连重试、非法帧和端到端故障测试
- [ ] 实现服务监控中心

## 运行项目

### 环境要求

- **JDK**: 25+
- **Maven**: 3.9+
- **注册中心** 运行下方 HelloService 示例时，任选 ZooKeeper 3.9.5 或 Nacos 3.2.4。单独运行测试或订单助手时无需启动。

### 快速开始

#### 1. 选择一个注册中心

默认使用 ZooKeeper，直接运行下面的命令即可。

```bash
# 拉取 zookeeper 镜像
docker pull zookeeper:3.9.5
# 使用 Docker 启动 ZooKeeper
docker run -d --name zookeeper -p 2181:2181 zookeeper:3.9.5
```

如果选择 Nacos，可以用下面的命令启动本机实验环境。该示例关闭客户端鉴权，只绑定回环地址。测试结束后运行 `docker stop rpc-nacos`。

```bash
docker run --rm -d --name rpc-nacos -e MODE=standalone \
  -e NACOS_AUTH_ENABLE=false \
  -e NACOS_AUTH_TOKEN="$(openssl rand -base64 48)" \
  -e NACOS_AUTH_IDENTITY_KEY=rpc \
  -e NACOS_AUTH_IDENTITY_VALUE="$(openssl rand -hex 16)" \
  -p 127.0.0.1:8848:8848 -p 127.0.0.1:9848:9848 \
  nacos/nacos-server:v3.2.4
```

在提供端和消费端的 JVM 参数中都加上 `-Drpc.registry.type=nacos`，也可以修改两个示例模块的 `src/main/resources/rpc.properties`。每个进程只选择一种注册中心，改完重启两端。Netty 和 Socket 示例都适用。

#### 2. 克隆项目并构建

```bash
git clone https://github.com/Snailclimb/guide-rpc-framework.git
cd guide-rpc-framework
mvn clean install
```

默认测试无需启动外部服务。Nacos 就绪后，在项目根目录单独运行双实例订阅、注销与关闭测试。

```bash
mvn -pl rpc-framework-simple -am test -Dtest=NacosRegistryIT \
  -Dsurefire.failIfNoSpecifiedTests=false -Drpc.registry.type=nacos \
  -Drpc.nacos.server-addr=127.0.0.1:8848
```

#### 3. 定义服务接口

在 `hello-service-api` 模块中定义服务接口和数据传输对象：

```java
// HelloService.java - 服务接口
public interface HelloService {
    String hello(Hello hello);
}

// Hello.java - 数据传输对象
@AllArgsConstructor
@NoArgsConstructor
@Getter
@Setter
@Builder
@ToString
public class Hello implements Serializable {
    private String message;
    private String description;
}
```

### 服务提供端

#### 1. 实现服务接口

在 `example-server` 模块中实现服务接口，使用 `@RpcService` 注解标记服务：

```java
@Slf4j
@RpcService(group = "test1", version = "version1")
public class HelloServiceImpl implements HelloService {
    static {
        System.out.println("HelloServiceImpl被创建");
    }

    @Override
    public String hello(Hello hello) {
        log.info("HelloServiceImpl收到: {}.", hello.getMessage());
        String result = "Hello description is " + hello.getDescription();
        log.info("HelloServiceImpl返回: {}.", result);
        return result;
    }
}
```

#### 2. 启动服务提供者

使用 `@RpcScan` 注解扫描服务，启动 Netty 服务器：

```java
@RpcScan(basePackage = "github.javaguide.serviceimpl")
public class NettyServerMain {
    public static void main(String[] args) {
        autoRegistry();
    }

    public static void autoRegistry() {
        try (AnnotationConfigApplicationContext applicationContext =
                     new AnnotationConfigApplicationContext(NettyServerMain.class)) {
            NettyRpcServer nettyRpcServer = applicationContext.getBean(NettyRpcServer.class);
            HelloService helloService = applicationContext.getBean(HelloServiceImpl.class);
            helloService.hello(new Hello("你好fzk", "你好服务端"));
            nettyRpcServer.start();
        }
    }
}
```

### 服务消费端

#### 1. 创建服务消费者

使用 `@RpcReference` 注解注入远程服务：

```java
@Component
public class HelloController {

    @RpcReference(version = "version1", group = "test1")
    private HelloService helloService;

    public void test() throws InterruptedException {
        String hello = this.helloService.hello(new Hello("111", "222"));
        //如需使用 assert 断言，需要在 VM options 添加参数：-ea
        assert "Hello description is 222".equals(hello);
        Thread.sleep(12000);
        for (int i = 0; i < 10; i++) {
            System.out.println(helloService.hello(new Hello("111", "222")));
        }
    }
}
```

#### 2. 启动服务消费者

```java
@ComponentScan
@RpcScan
public class NettyClientMain {
    public static void main(String[] args) throws InterruptedException {
        try (AnnotationConfigApplicationContext applicationContext =
                     new AnnotationConfigApplicationContext(NettyClientMain.class)) {
            HelloController helloController = applicationContext.getBean(HelloController.class);
            helloController.test();
        }
    }
}
```

### 运行步骤

1. **启动注册中心**，确认两端选择了同一种实现并连接同一个环境
2. **启动服务提供者**：运行 `NettyServerMain.main()` 方法
3. **启动服务消费者**：运行 `NettyClientMain.main()` 方法

### 核心注解说明

- **`@RpcService`**：用 `group` 和 `version` 区分服务。实现多个接口时，用 `interfaceClass = HelloService.class` 明确指定要发布的接口
- **`@RpcReference`**：标记服务消费者，通过 `group` 和 `version` 属性指定要调用的服务
- **`@RpcScan`**：导入 RPC 组件，只扫描指定包内的 `@RpcService`。默认扫描启动类所在包，普通组件由应用的 `@ComponentScan` 扫描

### 配置说明

框架支持多种配置方式：

- **注册中心** 用 `rpc.registry.type` 选择 `zk`（默认）或 `nacos`。ZooKeeper 的 `rpc.zookeeper.address` 默认是 `127.0.0.1:2181`。
- **Nacos** 的 `rpc.nacos.server-addr` 默认是 `127.0.0.1:8848`，客户端还需能访问 gRPC 端口（默认 9848）。按需设置 `rpc.nacos.namespace`（命名空间 ID）、`rpc.nacos.username` 和 `rpc.nacos.password`，请勿提交真实凭据。使用默认服务分组，服务名为 `rpc-` 加上完整 RPC 服务键的无填充 URL-safe Base64 编码。
- **ZooKeeper 超时**：通过 `rpc.zookeeper.connection-timeout-millis` 和 `rpc.zookeeper.session-timeout-millis` 配置，默认分别为 `15000` ms 和 `60000` ms
- **服务地址**：`rpc.server.bind-host` 控制本机监听地址（默认 `0.0.0.0`）；`rpc.server.host` 控制注册到注册中心、供客户端连接的地址，不能配置为通配地址
- **服务标识**：注册键由接口名以及 URL-safe Base64 编码后的 `group`、`version` 组成，避免字段边界冲突和 ZooKeeper 路径注入；升级已有部署时，提供端和消费端必须同时使用新版本
- **序列化方式**：通过 `rpc.serialization` 配置，支持 `kryo`、`protostuff`、`hessian`，默认 `hessian`
- **压缩方式**：通过 `rpc.compress` 配置，当前支持 `gzip`
- **连接超时**：通过 `rpc.connect.timeout-millis` 配置，默认 `5000` ms
- **请求超时**：通过 `rpc.request.timeout-millis` 配置，默认 `10000` ms
- **传输协议**：支持 Netty（推荐）和 Socket
- **负载均衡**。在消费端的 `rpc.properties` 设置 `rpc.loadbalance=consistent-hash`（默认）或 `random`。JVM 参数 `-Drpc.loadbalance=random` 优先。首次查找服务时加载策略，改动后重启消费端。无效值会在访问注册中心前返回 `INVALID_ARGUMENT`。

服务端业务线程池的线程数、队列容量和关闭超时可通过 [`rpc.server.executor.*`](./rpc-framework-simple/CONCURRENCY_AND_CONTEXT.md) 配置。`RpcContext` 中的身份和预算只在当前 JVM 内有效，跨线程传递需要显式包装任务。

客户端、注册中心和业务线程池的同名 JVM 系统属性优先级高于 `rpc.properties`。下面的例子配置了请求超时和序列化方式。

```bash
java -Drpc.request.timeout-millis=3000 -Drpc.serialization=kryo ...
```

配置值会在客户端初始化时校验；未知序列化/压缩类型以及非正数超时会直接报出对应的配置键，避免运行到第一次远程调用时才失败。

### 同步、异步调用与错误处理

原有同步接口继续通过 `getProxy(HelloService.class)` 创建。异步调用定义一个方法名和参数相同、返回 `CompletableFuture<T>` 的客户端镜像接口。`group` 和 `version` 必须与服务提供方一致：

```java
public interface HelloServiceAsync {
    CompletableFuture<String> hello(Hello hello);
}

RpcServiceConfig serviceConfig = RpcServiceConfig.builder()
        .group("test1")
        .version("version1")
        .build();

try (NettyRpcClient transport = new NettyRpcClient()) {
    RpcClientProxy clientProxy = new RpcClientProxy(transport, serviceConfig);
    HelloServiceAsync asyncService = clientProxy.getAsyncProxy(
            HelloServiceAsync.class, HelloService.class);
    CompletableFuture<String> resultFuture = asyncService.hello(request);
    resultFuture.thenAccept(System.out::println).join();
}
```

异步代理不会在调用线程中等待服务发现、建连或响应。同步和异步 API 共享同一套发送、超时、请求关联和错误映射逻辑；取消公开 Future 也会取消传输 Future 并清理待处理请求。

响应使用与 gRPC canonical status code 对齐的 `RpcStatusCode`。服务实现通过 `RpcServiceException` 表达可以安全返回的预期失败；客户端收到远端失败后抛出带状态码和 requestId 的 `RpcRemoteException`。未知服务端异常只记录完整服务端日志，客户端统一收到 `INTERNAL`，不会泄露底层异常消息。当前 `@RpcReference` 仍注入同步代理，异步镜像通过 `RpcClientProxy#getAsyncProxy` 显式创建。

协议版本已升级为 2，版本 1 与版本 2 的客户端、服务端不能混合部署。实现过程、取消语义、完整状态码表和测试要点见：[使用 CompletableFuture 实现真正的异步 RPC 调用](./docs/使用CompletableFuture优化接受服务提供端返回结果.md)。

## 相关问题

### 为什么要造这个轮子？Dubbo 不香么？

写这个 RPC 框架主要是为了通过造轮子的方式来学习，检验自己对于自己所掌握的知识的运用。

实现一个简单的 RPC 框架实际是比较容易的，不过，相比于手写 AOP 和 IoC 还是要难一点点，前提是你搞懂了 RPC 的基本原理。

我之前从理论层面在我的知识星球分享过如何实现一个 RPC。不过理论层面的东西只是支撑，你看懂了理论可能只能糊弄住面试官。咱程序员这一行还是最需要动手能力，即使你是架构师级别的人物。当你动手去实践某个东西，将理论付诸实践的时候，你就会发现有很多坑等着你。

大家在实际项目上还是要尽量少造轮子，有优秀的框架之后尽量就去用，Dubbo 在各个方面做的都比较好和完善。

### 如果我要自己写的话，需要提前了解哪些知识

**Java** ：

1. 动态代理机制；
2. 序列化机制以及各种序列化框架的对比，比如 Hessian、kryo、protostuff。
3. 线程池的使用；
4. `CompletableFuture` 的使用
5. ......

**Netty** ：

1. 使用 Netty 进行网络传输；
2. `ByteBuf` 介绍
3. Netty 粘包拆包
4. Netty 长连接和心跳机制

**ZooKeeper** :

1. 基本概念；
2. 数据结构；
3. 如何使用 Netflix 公司开源的 zookeeper 客户端框架 Curator 进行增删改查；

## 教程

Guide 的星球正在更新《从零开始手把手教你实现一个简单的 RPC 框架》。扫描下方二维码关注“**JavaGuide**”后回复 “**星球**”即可。

![JavaGuide 官方公众号](https://oss.javaguide.cn/github/javaguide/gongzhonghaoxuanchuan.png)
