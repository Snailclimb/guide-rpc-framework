# guide-rpc-framework

[中文](./README.md) | English · [Tutorial in Chinese](https://javaguide.cn/zhuanlan/handwritten-rpc-framework.html) · [GitHub](https://github.com/Snailclimb/guide-rpc-framework) · [Gitee](https://gitee.com/SnailClimb/guide-rpc-framework)

**guide-rpc-framework** is a Java RPC framework built with Netty for learning how remote calls work. Follow a call to `helloService.hello(...)` from the client proxy to the server, then see how the client matches out-of-order responses to requests on a shared connection.

## Introduction

- **Make a remote call.** Run the [HelloService example](#quick-start) to see how Spring annotations, dynamic proxies, and service discovery work together with ZooKeeper or Nacos.
- **Trace concurrent requests.** The [concurrency test](./rpc-framework-simple/src/test/java/github/javaguide/remoting/transport/netty/server/NettySameConnectionConcurrencyTest.java) holds request A open while request B completes on the same connection. The [scheduling and context guide](./rpc-framework-simple/CONCURRENCY_AND_CONTEXT.md) explains how the server handles both requests.
- **Ask about an order.** Run the [Spring AI order assistant](#spring-ai-order-assistant) to see one question trigger three RPC calls. The default mock model runs locally without an API key or an external registry.

### 🚀 Project Features

- **Transport and protocol.** Netty reuses connections and handles heartbeats. The wire protocol supports gzip compression and Hessian, Kryo, and Protostuff serialization.
- **Discovery and routing.** Choose ZooKeeper (default) or Nacos via SPI. Service groups and versions distinguish implementations. Discovery uses consistent hashing by default, and a random load balancer is also available.
- **Spring and client proxies.** Publish a service with `@RpcService` and inject a synchronous proxy with `@RpcReference`. Use [`getAsyncProxy`](#synchronous-and-asynchronous-calls) for methods that return `CompletableFuture<T>`.
- **Concurrency and overload.** A bounded worker pool handles requests independently. When both the pool and queue are full, the server returns `RESOURCE_EXHAUSTED`. Netty I/O threads continue to handle heartbeats.
- **Context and errors.** `RpcContext` stores call context within the JVM. Request IDs correlate responses with calls. Typed exceptions and `RpcStatusCode` distinguish timeouts, cancellations, transport failures, and application errors.

### Spring AI order assistant

> Has order 10001 shipped? Is the item still in stock?

The assistant calls `query_order` first. The default mock script also checks tracking when a tracking number is available to demonstrate parallel logistics and stock queries over one Netty connection.

With `--real`, the prompt asks the model to choose tools based on the question. The example above needs only the order and stock. Ask “Where is order 10001 and can I buy another copy?” to request both tracking and stock in one turn. The application blocks tracking for unshipped orders and stops downstream queries if order access is denied.

The [orchestrator](./example-spring-ai/src/main/java/github/javaguide/ai/order/orchestrator/OrderQueryOrchestrator.java) checks the sequence and arguments of calls to three read-only tools. The server independently checks ownership of orders and shipments. The demo uses sample data and sends real RPC requests over the loopback interface.

Run these commands from the repository root on macOS or Linux with JDK 25+ and Maven 3.9+.

```bash
mvn -Pai-examples -pl example-spring-ai -am compile dependency:build-classpath \
  -Dmdep.outputFile=target/runtime-classpath.txt -DincludeScope=runtime
java -cp "example-spring-ai/target/classes:$(cat example-spring-ai/target/runtime-classpath.txt)" \
  github.javaguide.ai.OrderAssistantDemoMain
```

The mock model runs four scenarios in Chinese covering a shipped order, an unshipped order, denied access, and a logistics timeout. For order `10001`, look for tracking number `TRK-9001` and 42 units in stock. If logistics times out, the assistant still reports inventory and marks the shipment status as unknown.

The assistant builds the displayed answer from RPC results, so a model cannot overwrite the stock count in the summary. Each question has a default 45-second deadline. The assistant keeps results received before the deadline.

The [two-user test](./example-spring-ai/README.md#在同一条连接上验证两个用户) shares a Netty connection between two users. The server verifies each request and checks order ownership. This example only runs over loopback.

To use an OpenAI-compatible Chat Completions endpoint, set `RPC_AI_BASE_URL`, `RPC_AI_MODEL`, and `RPC_AI_API_KEY` as shown in the [example guide](./example-spring-ai/README.md), then append `--real` to the Java command. This sends the question, tool definitions, and sample results to the provider and may incur charges. Keep sensitive data out of prompts.

The default build (`mvn verify`) excludes Spring AI. Run `mvn verify -Pai-examples` to include the example and its tests. Both builds run without model credentials.

### 📁 Project Structure

```
guide-rpc-framework/
├── rpc-framework-simple/     # RPC framework core implementation
├── rpc-framework-common/     # Common utilities and constants
├── hello-service-api/        # Example service interface definition
├── example-server/           # Service provider example
├── example-client/           # Service consumer example
├── example-spring-ai/        # Optional Spring AI order assistant (mock or live model)
├── docs/                     # Related documentation
└── images/                   # Project image resources
```

## RPC framework design ideas

![Service registration, discovery, and a direct RPC call](./images/rpc-architure.png)

1. The provider registers its address under a service key that includes the interface, group, and version.
2. The client proxy looks up available instances and selects one using the load balancer. The client sends requests directly to the selected provider.
3. Netty frames each request using the custom wire protocol. The server decodes the request and submits it to the business executor.
4. The server invokes the service implementation and sends the result back. The client uses the request ID to complete the corresponding future.

![RPC client, registry, and server components](./images/rpc-architure-detail.png)

For comparison, see the [Apache Dubbo](https://github.com/apache/dubbo) architecture below.

![Apache Dubbo architecture](./images/dubbo-architure.jpg)

## Usage

### Environment Requirements

- **JDK**: 25+
- **Maven**: 3.9+
- **Registry** The HelloService example uses ZooKeeper 3.9.5 or Nacos 3.2.4. The standard tests and order assistant run without an external registry.
- **IDE**: IntelliJ IDEA (recommended)

### Quick Start

1. **Start ZooKeeper (default) or [use Nacos](README.md#1-选择一个注册中心)**

   Using Docker to download and run:
   ```bash
   docker pull zookeeper:3.9.5
   docker run -d --name zookeeper -p 2181:2181 zookeeper:3.9.5
   ```

2. **Clone and Build Project**

   ```bash
   git clone https://github.com/Snailclimb/guide-rpc-framework.git
   cd guide-rpc-framework
   mvn clean install
   ```

3. **Import Project**

   Open IntelliJ IDEA: **File** -> **Open** -> **guide-rpc-framework**

### Define Service Interface

First, define the service interface in the `hello-service-api` module:

```java
public interface HelloService {
    String hello(Hello hello);
}
```

### Service Provider

1. **Implement Service Interface**

   ```java
   @RpcService(group = "test1", version = "version1")
   public class HelloServiceImpl implements HelloService {
       private static final Logger logger = LoggerFactory.getLogger(HelloServiceImpl.class);
   
       static {
           System.out.println("HelloServiceImpl被创建");
       }
   
       @Override
       public String hello(Hello hello) {
           logger.info("HelloServiceImpl收到: {}.", hello.getMessage());
           String result = "Hello description is " + hello.getDescription();
           logger.info("HelloServiceImpl返回: {}.", result);
           return result;
       }
   }
   ```

2. **Start Service Provider**

   ```java
   @RpcScan(basePackage = {"github.javaguide.serviceimpl"})
   public class NettyServerMain {
       public static void main(String[] args) {
           try (AnnotationConfigApplicationContext context =
                        new AnnotationConfigApplicationContext(NettyServerMain.class)) {
               context.getBean(NettyRpcServer.class).start();
           }
       }
   }
   ```

### Service Consumer

1. **Inject Service Reference**

   ```java
   @Component
   public class HelloController {
   
       @RpcReference(version = "version1", group = "test1")
       private HelloService helloService;
   
       public void test() throws InterruptedException {
           String hello = this.helloService.hello(new Hello("111", "222"));
           assert "Hello description is 222".equals(hello);
       }
   }
   ```

2. **Start Service Consumer**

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

### Running Steps

1. **Check the registry**

   Ensure both processes use the same registry. See [Quick Start](#quick-start) for ZooKeeper and Nacos instructions.

2. **Start Service Provider**
   Run the `NettyServerMain` class in the `example-server` module

3. **Start Service Consumer**
   Run the `NettyClientMain` class in the `example-client` module

### Core Annotations

- **@RpcService**: Used to mark service implementation classes for automatic registration
  - `group`: Service group, used for service grouping
  - `version`: Service version, used for version control

- **@RpcReference**: Used to inject remote service references
  - `group`: Service group, must match the provider
  - `version`: Service version, must match the provider

- **@RpcScan**: Used to specify the package path for scanning RPC services
  - `basePackage`: Base package path for scanning

### Configuration

- Set `rpc.registry.type` to `zk` (default) or `nacos` on both sides and restart. ZooKeeper uses `rpc.zookeeper.address` (default `127.0.0.1:2181`).
- Nacos uses `rpc.nacos.server-addr` (default `127.0.0.1:8848`). Allow gRPC access on port 9848 too. Optional settings are `rpc.nacos.namespace` (namespace ID), `rpc.nacos.username` and `rpc.nacos.password`.
- **ZooKeeper Timeouts**: Configure with `rpc.zookeeper.connection-timeout-millis` and `rpc.zookeeper.session-timeout-millis`; defaults to `15000` ms and `60000` ms
- **Server Address**: `rpc.server.bind-host` controls the local listening address (default `0.0.0.0`); `rpc.server.host` is the reachable address advertised through the registry and must not be a wildcard
- **Service Identity**: Registry keys contain the interface name plus URL-safe Base64 encoded `group` and `version`, preventing field-boundary collisions and ZooKeeper path injection; providers and consumers in an existing deployment must be upgraded together
- **Serialization**: Configure with `rpc.serialization`; supports `kryo`, `protostuff`, and `hessian`, default `hessian`
- **Compression**: Configure with `rpc.compress`; currently supports `gzip`
- **Connection Timeout**: Configure with `rpc.connect.timeout-millis`, default `5000` ms
- **Request Timeout**: Configure with `rpc.request.timeout-millis`, default `10000` ms
- **Transport Protocol**: Default uses Netty for network communication
- **Load balancing.** Set `rpc.loadbalance` in the client’s `rpc.properties` to `consistent-hash` (default) or `random`. JVM options such as `-Drpc.loadbalance=random` take precedence. The client loads the strategy on first lookup and rejects invalid values with `INVALID_ARGUMENT` before querying the registry. Restart the client to change strategies.

Tune the server worker pool, queue capacity, and shutdown timeout with [`rpc.server.executor.*`](./rpc-framework-simple/CONCURRENCY_AND_CONTEXT.md). Identity and budget in `RpcContext` stay within the current JVM. Wrap tasks explicitly to carry context across threads.

JVM system properties override values from `rpc.properties`. Invalid serializer, compressor, or non-positive timeout values fail fast during client initialization.

### Synchronous and Asynchronous Calls

The conventional proxy preserves the service interface. For a non-blocking public API, define a client-only mirror with the same method name and parameters and a `CompletableFuture<T>` result:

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

The asynchronous proxy returns before service discovery, connection establishment, and the remote response complete. Cancelling the public future propagates cancellation to the transport and removes pending request state. `@RpcReference` currently injects the conventional synchronous proxy; asynchronous mirrors are created explicitly with `RpcClientProxy#getAsyncProxy`.

Responses use stable `RpcStatusCode` values aligned with gRPC canonical status codes. Expected service failures use `RpcServiceException`; clients receive a typed `RpcRemoteException` with the status and request ID. Unexpected server exceptions are logged on the provider and exposed as `INTERNAL` without implementation details.

The wire protocol version is now 2. Version 1 and version 2 peers must not be mixed in the same deployment. See [the CompletableFuture and error model guide](./docs/使用CompletableFuture优化接受服务提供端返回结果.md) for the implementation, cancellation semantics, status table, and test cases.

### Troubleshooting

**Common Issues:**

1. **Failed to connect to Zookeeper**
   - Check if Zookeeper service is running
   - Verify Zookeeper address and port configuration
   - Check network connectivity

2. **Service registration failed**
   - Ensure `@RpcService` annotation is correctly configured
   - Check if the service implementation class is in the scan path
   - Verify Zookeeper connection is normal

3. **Service call timeout**
   - Check if the service provider is running normally
   - Verify network connectivity between client and server
   - Check if service group and version match

4. **Serialization exception**
   - Ensure entity classes implement `Serializable` interface
   - Check if custom serialization configuration is correct
   - Verify data type compatibility

**Debugging Tips:**
- Enable DEBUG level logging to view detailed call information
- Use network tools to check port connectivity
- Check Zookeeper node registration status

### Performance Optimization

1. **Connection Pool**: Use connection pooling to reduce connection creation overhead
2. **Batch Calls**: Use batch calls for multiple requests to reduce network overhead
3. **Serialization Selection**: Choose appropriate serialization method based on data characteristics
4. **Load Balancing**: Select optimal load balancing strategy based on business scenarios
5. **Monitoring and Alerting**: Implement comprehensive monitoring and alerting mechanisms

## Contributing

We welcome contributions to improve this RPC framework! Here's how you can contribute:

1. **Fork the Repository**: Fork this project to your own GitHub account
2. **Clone Locally**: Clone the forked repository to your local machine
3. **Create a Branch**: Create a new branch for your feature or bug fix
4. **Make Changes**: Implement your changes with clear commit messages
5. **Test**: Ensure all tests pass and add new tests if necessary
6. **Submit PR**: Submit a Pull Request with a detailed description of your changes

### Development Guidelines

- Follow the existing code style and conventions
- Add appropriate comments and documentation
- Write unit tests for new features
- Ensure backward compatibility when possible

## License

See the [Mulan Permissive Software License, Version 1](./LICENSE).

## Acknowledgments

- Thanks to all contributors who have helped improve this project
- Special thanks to the open source community for inspiration and support

---

**Note**: This is a learning-oriented RPC framework. For production use, consider mature solutions like Apache Dubbo, gRPC, or Spring Cloud.
