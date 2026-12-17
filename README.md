# StreamGuard

StreamGuard 是面向 Java 17 的静态分析工具。它跨文件追踪流的使用与关闭责任，检测资源泄漏、重复消费、关闭后使用和返回失效流，并为部分泄漏生成修复副本。

**[项目报告](REPORT.md)** · [实验复现指南](docs/REPRODUCE.md) · [开源项目与工具对比](docs/oss/README.md)

## 文件结构

```text
StreamGuard_Software_Analysis/
├── README.md                项目入口与使用说明
├── REPORT.md                分析方法、实验结果与局限
├── Makefile                 编译、演示和测试命令
├── src/streamguard/         Java 静态分析器
├── resources/report.html    交互式报告模板
├── examples/                最小示例与自动修复样例
├── tests/                   回归测试、程序生成与缺陷注入
│   ├── advanced/            循环、异常和多态分派样例
│   └── external/            跨文件调用样例
├── experiments/             开源工具对比、运行时探针与计时脚本
├── docs/                    复现指南、离线报告和原始数据
│   └── oss/                 开源项目实验记录
└── build/                   本地生成的 JAR、报告与依赖缓存，Git 忽略
```

阅读源码可从 [Main.java](src/streamguard/Main.java) 开始。[Program](src/streamguard/Program.java) 解析调用目标，[Flow](src/streamguard/Flow.java) 展开控制流和方法调用，[State](src/streamguard/State.java) 与 [Protocol](src/streamguard/Protocol.java) 跟踪流阶段和管道的状态。[Bounds](src/streamguard/Bounds.java) 和 [LoopHead](src/streamguard/LoopHead.java) 处理数值条件与循环，[Repair](src/streamguard/Repair.java) 生成候选改写。

## 使用指令

### 环境要求

- JDK 17
- Make

### 构建

```sh
git clone https://github.com/zajuak/StreamGuard_Software_Analysis.git
cd StreamGuard_Software_Analysis
make
```

构建产物为 `build/streamguard.jar`。

### 运行示例

```sh
make demo      # 扫描 examples/，在终端输出 5 条诊断
make report    # 同时扫描 tests/external/，生成 build/report.html（6 条诊断）
```

### 扫描源码

```sh
java -jar build/streamguard.jar [OPTIONS] <文件或目录> ...
```

```sh
# 单个文件
java -jar build/streamguard.jar examples/Counts.java

# 多个源码目录，生成 HTML 报告
java -jar build/streamguard.jar --html build/audit.html examples tests/external

# 导出 TSV
java -jar build/streamguard.jar --tsv examples > build/findings.tsv
```

目录会递归扫描。跨文件分析需同时传入调用方与被调用方源码，外部依赖通过 `--classpath` 指定。

### 自动修复

```sh
java -jar build/streamguard.jar --repair-dir build/review examples
diff -u examples/Counts.java build/review/Counts.java
```

`--repair-dir` 指定的目录必须尚不存在。通过类型检查和复扫的源码副本写入该目录，原文件保持不变。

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

## 复现方法

运行环境为 JDK 17、Make 和 Python 3.9+。所有命令均在仓库根目录执行。

### 本地测试

```sh
make test      # 规则检测、跨文件调用、异常路径和自动修复
make oracle    # 对比静态分析结果与 Java 实际执行结果
make jdk       # 扫描本机 OpenJDK 源码，需要 JDK 自带的 lib/src.zip
```

三项测试可独立运行，无需联网。结果输出到终端。

| 命令 | 测试方法 | 参考结果 |
| --- | --- | --- |
| `make test` | 将告警位置和规则与源码中的标注逐项匹配 | 默认配置命中 基础集的 27 个标注位置和高级集的 10 个标注位置，均无误报或漏报。[测试记录](docs/regression.txt) |
| `make oracle` | 生成 432 个方法，执行 10,800 次，以实际抛出的异常判断是否重复消费 | 292 个方法存在重复消费。默认配置全部命中，关闭数值分析后多报 140 个。[生成脚本](tests/oracle.py) |
| `make jdk` | 对照人工标注，检查文件流的关闭与移交 | Temurin 17.0.20.1 样本中，37 处调用有 9 处未显式关闭。其他版本的结果可能不同。[扫描记录](docs/jdk.txt) |

`--no-*` 和 `--two-iterations` 用于关闭或限制部分分析功能。对应行出现误报和漏报是预期的对照结果。测试是否通过以 Make 的退出码为准，成功为 `0`。

### 开源项目与工具对比

在 8 个开源组件中筛选出 11 个 Java 文件，对比 StreamGuard、Error Prone 2.36.0 和 PMD 7.10.0 的告警。完整实验还会执行 Maven、Samza 的目标方法和 8 个自建的 Commons IO 调用方，测量打开的文件描述符数量。

**首次运行完整实验**

```sh
make
python3 experiments/compare.py --download
```

`--download` 使用 curl 下载缺失的源码包、工具和依赖，按 [maven.lock](experiments/maven.lock) 校验 SHA-256，缓存到 `build/oss/artifacts/`。无需手动安装 Error Prone 或 PMD。

**其他运行方式**

| 目的 | 命令 | 输出目录 |
| --- | --- | --- |
| 完整实验，使用本地缓存离线复跑 | `make oss` | `build/oss/results/` |
| 仅比较静态告警，跳过运行时测量 | `python3 experiments/compare.py --download --static-only` | `build/oss/results-static/` |

完整实验需要支持 `UnixOperatingSystemMXBean` 的 JVM，且进程至少有 96 个可用文件描述符。仅静态模式可在构建 JAR 后直接运行，无需先做完整实验。

**结果文件**

| 文件 | 内容 | 仓库参考结果 |
| --- | --- | --- |
| `sites.tsv` | 发行版源码中各工具的逐行告警 | [15 处调用的标注与命中](docs/oss/sites.tsv) |
| `release.html`、`clients.html` | 发行版与自建调用方的交互式诊断报告 | [发行版路径](docs/oss/release-traces.tsv) · [调用方路径](docs/oss/clients-traces.tsv) |
| `repairs.diff` | StreamGuard 对两处泄漏生成的补丁 | [修复案例](docs/oss/README.md) |
| `fd.tsv`（仅完整实验） | Maven、Samza 修复前后的文件描述符增量 | [24 组测量，32 次调用后增量从 32 降至 0](docs/oss/fd.tsv) |
| `scores.tsv`（仅完整实验） | 按自建调用方统计命中、误报和漏报 | [8 个调用方的工具对比](docs/oss/scores.tsv) |

Tai-e 缺陷注入与性能计时为独立实验，命令见[复现指南第 3、6 节](docs/REPRODUCE.md)。

## 参考案例

### 1. 四类流生命周期错误

以下示例均来自 [LogReader.java](examples/LogReader.java)，运行 `make demo` 即可查看对应告警。

| 规则 | 检查内容 | 可运行示例 |
| --- | --- | --- |
| SG001 | 文件流在某条退出路径上没有关闭或移交 | [提前返回绕过清理](examples/LogReader.java#L15-L21) |
| SG002 | 再次使用已消费或已连接下游的阶段 | [通过别名消费后再次计数](examples/LogReader.java#L23-L29) |
| SG003 | 使用所属管道已关闭的流 | [关闭上游后读取派生流](examples/LogReader.java#L31-L36) |
| SG004 | 返回已关闭、已消费或已连接下游的阶段 | [离开 try 时返回值失效](examples/LogReader.java#L38-L42) |

### 2. 跨文件判断关闭责任

```sh
java -jar build/streamguard.jar tests/external
```

[Client.java](tests/external/Client.java) 中的两段代码都把文件流传给了 [Library.java](tests/external/Library.java)。为什么只有第二行触发告警？

```java
Library.dispose(Files.lines(p));  // dispose 调用 close()，关闭责任已履行
Library.count(Files.lines(p));    // count 只消费流，调用方返回时仍未关闭
```

StreamGuard 把告警定位到 `Client.java` 第 7 行。点击证据路径中的 `count()`，可以跳到 `Library.java` 第 4 行，核对辅助方法到底做了什么。

![StreamGuard 的跨文件诊断。左侧筛选 SG001，中间显示从打开文件到方法退出的路径，右侧高亮 Library.count 的实现。](docs/preview.png)

[下载离线交互示例](https://raw.githubusercontent.com/zajuak/StreamGuard_Software_Analysis/main/docs/demo.html) 后用浏览器打开，搜索 `borrows` 即可重现上图。

### 3. Maven 和 Samza 的资源泄漏

从 8 个开源组件的 3,939 个 Java 条目中筛选出 11 个完整源文件、15 处目标调用。StreamGuard 和 Error Prone 2.36.0 均命中下列两处泄漏。PMD 7.10.0 的 CloseResource 在默认参数和移除流类型豁免后均未命中这两处。[逐行对照](docs/oss/sites.tsv)

| 触发操作 | 原版 JAR | 原始源码重编 | 自动修复后重编 |
| --- | ---: | ---: | ---: |
| Maven Javadoc Plugin 3.12.0 读取增量缓存 | +32 | +32 | 0 |
| Samza Core 1.8.0 枚举检查点目录 | +32 | +32 | 0 |

表中记录了[预热后调用 32 次的文件描述符增量](docs/oss/fd.tsv)。每种条件在独立 JVM 中重复 3 次，返回值检查通过。实验只调用指定方法，未运行完整应用。Samza 样本参考了[已有修复提案](https://github.com/apache/samza/pull/1547)。

### 4. Commons IO 的受控调用方

围绕 Commons IO 原版 `PathUtils.walk` 构造了 8 个客户端方法，其中 4 个实测出现资源累积。StreamGuard 找到这 4 个方法，禁用跨文件展开后命中 0 个。Error Prone 在工厂补充 `@MustBeClosed` 后也找到 4 个，另提醒了 2 个实测会关闭资源的方法。这组样例独立计分，不计入上游缺陷。[逐方法读数](docs/oss/client-matrix.tsv) · [完整工具对比](docs/oss/scores.tsv)

**已知局限。** 非线性条件可能产生误报，Lambda 捕获的流可能漏报。缺失依赖源码和分析预算耗尽也会影响结果。即使没有告警，也不能据此断定所有路径安全。[可执行反例](experiments/Boundaries.java) · [静态结果与实际行为](docs/boundaries.txt)
