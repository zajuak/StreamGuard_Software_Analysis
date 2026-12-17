# StreamGuard

**Java 17 的 Stream 生命周期静态分析器。** StreamGuard 沿分支、别名和跨文件调用追踪两个问题：这个流还能继续使用吗？谁负责关闭底层文件？它给出可点击的源码路径，并为部分文件流泄漏生成经过类型检查和复扫的修复副本。

**[项目报告](REPORT.md)** · [开源项目与工具对比](docs/oss/README.md) · [实验复现指南](docs/REPRODUCE.md) · [核心源码](src/streamguard/)

在 Maven Javadoc Plugin 和 Samza 的发行版中，StreamGuard 定位到两处未关闭的文件流。对两个方法分别连续调用 32 次，原版进程各多持有 **32 个文件描述符**，应用自动修复后增量均为 **0**。[查看 24 组实测记录](docs/oss/fd.tsv)

## 一次跨文件诊断

[Client.java](tests/external/Client.java) 中的两段代码都把文件流传给了 [Library.java](tests/external/Library.java)。为什么只有第二行触发告警？

```java
Library.dispose(Files.lines(p));  // dispose 调用 close()，关闭责任已履行
Library.count(Files.lines(p));    // count 只消费流，调用方返回时仍未关闭
```

StreamGuard 把告警定位到 `Client.java` 第 7 行。点击证据路径中的 `count()`，可以跳到 `Library.java` 第 4 行，核对辅助方法到底做了什么。

![StreamGuard 的跨文件诊断。左侧筛选 SG001，中间显示从打开文件到方法退出的路径，右侧高亮 Library.count 的实现。](docs/preview.png)

[下载离线交互示例](https://raw.githubusercontent.com/zajuak/StreamGuard_Software_Analysis/main/docs/demo.html) 后用浏览器打开，搜索 `borrows` 即可重现上图。也可以在本地生成同一份报告。

## 快速开始

核心工具只需 **完整 JDK 17** 和 **Make**，无需下载第三方 Java 依赖。以下命令适用于 macOS 或 Linux。

```sh
git clone https://github.com/zajuak/StreamGuard_Software_Analysis.git
cd StreamGuard_Software_Analysis
make report
```

用浏览器打开 `build/report.html`。示例包含 4 个文件、6 条诊断，覆盖下列四条规则。只想看上面的跨文件案例，可以运行 `java -jar build/streamguard.jar tests/external`，预期仅有 1 条 SG001。

| 规则 | 检查内容 | 可运行示例 |
| --- | --- | --- |
| SG001 | 文件流在某条退出路径上没有关闭或移交 | [提前返回绕过清理](examples/LogReader.java#L15-L21) |
| SG002 | 再次使用已消费或已连接下游的阶段 | [通过别名消费后再次计数](examples/LogReader.java#L23-L29) |
| SG003 | 使用所属管道已关闭的流 | [关闭上游后读取派生流](examples/LogReader.java#L31-L36) |
| SG004 | 返回已关闭、已消费或已连接下游的阶段 | [离开 try 时返回值失效](examples/LogReader.java#L38-L42) |

### 试用自动修复

```sh
java -jar build/streamguard.jar --repair-dir build/review examples
diff -u examples/Counts.java build/review/Counts.java
```

在 [Counts.java](examples/Counts.java) 中，工具把 `Files.lines` 移入 try-with-resources，保留过滤与计数操作。原文件不变。此次只扫描 `examples/`，5 条告警中有 1 条符合改写条件，预期输出 `repairs=1 verified=true remaining=4`。

输出目录必须尚不存在。工具会先在临时副本中检查类型和剩余诊断，再写入新目录。涉及延迟求值、关闭回调或复杂控制流的代码可能需要人工处理。合并改写前仍应运行目标项目的测试。

### 扫描自己的项目

```sh
java -jar build/streamguard.jar --html build/audit.html --tsv src/main/java > build/findings.tsv
```

把 `src/main/java` 换成目标源码目录，可同时传入多个文件或目录。用 `--classpath` 补充依赖，尽量在同一次扫描中提供调用方和库的源码。静态分析不执行目标代码。HTML 会嵌入文件名与源码片段，分享前请检查内容。

<details>
<summary>命令行选项、退出码与分析覆盖</summary>

| 选项 | 用途 |
| --- | --- |
| `--classpath PATH` | 指定依赖，路径分隔符与 javac 一致 |
| `--patch-module NAME=DIR` | 解析本机 JDK 指定模块的源码，每次一个模块 |
| `--tsv`、`--html FILE.html` | 同时或分别输出结构化记录、单文件交互报告 |
| `--repair-dir NEW_DIR` | 写入经验证的源码副本，无适用候选时不创建目录 |
| `--exceptions` | 有待关闭资源时，探索未展开调用声明的异常出口 |
| `--borrow-unknown` | 假设未知调用仅借用流，保留调用者的关闭责任 |
| `--fail-on-warning` | 有告警时返回 1，类型错误、截断或明确不支持的结构优先返回 2 |
| `--no-guards`、`--no-alias`、`--no-calls` | 分别禁用布尔事实、简单别名共享或调用展开 |
| `--no-cross`、`--no-cha`、`--no-numeric`、`--two-iterations` | 分别禁用跨文件展开、虚分派、数值推理，或将循环限制为两轮 |

默认扫描完成返回 0，参数错误、语法错误或修复验证失败返回 2。默认模式可能在类型信息不完整时继续分析。统计信息写入标准错误，重点检查 `entries`、`truncated`、`unsupported` 和 `javacErrors`。执行 `java -jar build/streamguard.jar --help` 查看完整用法。

</details>

## 分析方法

- **分开记录阶段和管道。** `filter` 创建新阶段，前后两个阶段共享同一管道。再次使用旧阶段会触发 SG002，关闭任一阶段后再使用另一阶段会触发 SG003。[状态表示](src/streamguard/State.java) · [协议转移](src/streamguard/Protocol.java)
- **沿调用传播关闭责任。** javac 负责语法与符号解析。分析器自行解析源码中的可能调用目标，绑定实参与形参，保留消费、关闭和返回流的影响。库源码可用时无需手写资源注解。[调用目标](src/streamguard/Program.java) · [路径分析](src/streamguard/Flow.java)
- **判断两次操作能否发生在同一路径上。** 差分约束矩阵排除互斥的整数条件，循环入口通过状态覆盖和放宽控制重复探索。[数值约束](src/streamguard/Bounds.java) · [循环处理](src/streamguard/LoopHead.java)

## 实验结果

**真实发行版。** 从 8 个开源组件的 3,939 个 Java 条目中筛选出 11 个完整源文件、15 处目标调用。StreamGuard 和 Error Prone 2.36.0 均命中下列两处泄漏。PMD 7.10.0 的 CloseResource 在默认参数和移除流类型豁免后均未命中这两处。[逐行对照](docs/oss/sites.tsv)

| 触发操作 | 原版 JAR | 原始源码重编 | 自动修复后重编 |
| --- | ---: | ---: | ---: |
| Maven Javadoc Plugin 3.12.0 读取增量缓存 | +32 | +32 | 0 |
| Samza Core 1.8.0 枚举检查点目录 | +32 | +32 | 0 |

表中是预热后调用 32 次的文件描述符增量。每种条件在独立 JVM 中重复 3 次，返回值检查通过。实验只调用指定方法，未运行完整应用。Samza 样本参考了[已有修复提案](https://github.com/apache/samza/pull/1547)。

**受控调用方。** 围绕 Commons IO 原版 `PathUtils.walk` 构造了 8 个客户端方法，其中 4 个实测出现资源累积。StreamGuard 找到这 4 个方法，禁用跨文件展开后命中 0 个。Error Prone 在工厂补充 `@MustBeClosed` 后也找到 4 个，另提醒了 2 个实测会关闭资源的方法。这组样例独立计分，不计入上游缺陷。[逐方法读数](docs/oss/client-matrix.tsv) · [完整工具对比](docs/oss/scores.tsv)

| 其他验证 | 观察结果 | 记录 |
| --- | --- | --- |
| 有限域程序 | 432 个方法、10,800 次执行，启用数值推理后误报从 140 降到 0 | [回归与消融](docs/regression.txt) |
| Tai-e | 扫描 758 个文件，在 15 个位置分三轮注入的 45 个缺陷实例全部命中 | [注入结果](docs/taie.txt) · [耗时](docs/timing.tsv) |
| OpenJDK 17 | 审阅 37 处调用，9 处未显式关闭的候选改写通过类型检查和复扫，未执行修改后的 JDK | [逐行标注](docs/jdk-labels.tsv) |

**已知局限。** 非线性条件可能产生误报，Lambda 捕获的流可能漏报。缺失依赖源码和分析预算耗尽也会影响结果。即使没有告警，也不能据此断定所有路径安全。[可执行反例](experiments/Boundaries.java) · [静态结果与实际行为](docs/boundaries.txt)

## 测试与复现

测试脚本使用 Python 3.9+ 标准库。基础测试与开源对照实验可分开运行。

| 命令 | 用途 |
| --- | --- |
| `make` / `make demo` | 构建可执行 JAR / 运行命令行示例 |
| `make test` | 检查规则、告警位置、分析开关、运行行为和修复验证 |
| `make oracle` | 生成有限域程序并穷举执行，与静态结果对照 |
| `make jdk` | 分析本机 JDK 源码，需要可用的 `lib/src.zip` |
| `make oss` | 使用已缓存的依赖离线重跑开源对照实验 |

首次运行开源实验需要先执行 `make`，再执行 `python3 experiments/compare.py --download`。脚本通过 curl 获取并校验[固定版本的制品](experiments/maven.lock)，在独立 JVM 中运行选定的第三方方法。仅做静态比较可追加 `--static-only`。平台要求、Tai-e 准备与计时命令见[复现指南](docs/REPRODUCE.md)。

## 目录导航

| 路径 | 内容 |
| --- | --- |
| [src/streamguard/](src/streamguard/) | 分析器、[自动修复](src/streamguard/Repair.java)和诊断输出 |
| [examples/](examples/) · [tests/](tests/) | 最小示例、规则回归、生成程序与缺陷注入 |
| [experiments/](experiments/) | 工具对比、运行时探针、反例和计时脚本 |
| [resources/](resources/) | 离线 HTML 报告模板 |
| [docs/](docs/) | 复现步骤、交互示例和实验原始记录 |
| `build/` | 本地生成的 JAR、报告和依赖缓存，由 Git 忽略 |
