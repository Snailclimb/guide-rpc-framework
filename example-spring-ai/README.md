# example-spring-ai

`example-spring-ai` 是 `guide-rpc-framework` 的可选 Spring AI 兼容性示例模块，仅在显式启用 Maven profile `-Pai-examples` 时参与构建。

默认构建（`mvn verify`）不包含本模块；核心模块（`rpc-framework-common`、`rpc-framework-simple`）以及已有示例（`hello-service-api`、`example-client`、`example-server`）均不引入任何 Spring AI 依赖。

## 依赖版本与冲突处理

- JDK: `25.0.2`（Temurin，`maven.compiler.release=25`）
- Maven: `3.9.14`
- Spring Framework（父 POM 基线）: `7.0.8`
- Spring AI: `org.springframework.ai:spring-ai-model:2.1.0`

由于根 POM 开启了 `maven-enforcer-plugin` 的 `<dependencyConvergence/>` 与 `maven-dependency-plugin` 的 `analyze-only`，本模块在自身的 `<dependencyManagement>` 中收敛了以下冲突（不影响核心模块与已有示例）：

| 依赖 | 冲突来源 | 本模块收敛版本 |
| --- | --- | --- |
| `org.springframework:spring-messaging` | `spring-ai-model:2.1.0` 引入 `7.1.0`，父 POM 管理其余 Spring 模块为 `7.0.8` | `7.0.8`（与父 POM 统一） |
| `tools.jackson.core:jackson-core` | `victools:jsonschema-generator:5.0.0` 引入 `3.0.3`，`jackson-databind:3.1.8` 引入 `3.1.8` | `3.1.8` |
| `tools.jackson.core:jackson-databind` | `victools:jsonschema-generator:5.0.0` 引入 `3.0.3`，`spring-ai-model:2.1.0` 引入 `3.1.8` | `3.1.8` |
| `io.micrometer:micrometer-observation` | `spring-context:7.0.8` 引入 `1.16.6`，`spring-ai-model:2.1.0` / `micrometer-core:1.18.0` 引入 `1.18.0` | `1.18.0` |
| `org.jspecify:jspecify` | `spring-core:7.0.8` / `context-propagation:1.2.1` 引入 `1.0.0`，`micrometer-core:1.18.0` / `reactor-core:3.9.0` 引入 `1.0.1` | `1.0.1` |

## 构建与测试命令

先设置 JDK 25：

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

3. **仅运行 Spring AI 工具兼容性测试**：

```bash
mvn test -Pai-examples -pl example-spring-ai -Dtest=SpringAiToolCompatibilityTest
```
