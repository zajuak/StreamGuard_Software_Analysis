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

### 1. 第一次运行，先看示例报告

准备好 Git、Make 和完整的 JDK 17（含 `java`、`javac` 和 `jar`）。在 macOS 或 Linux 终端中运行以下命令。已有源码的读者可以直接进入包含 `Makefile` 的仓库根目录，执行 `make report`。

```sh
git clone https://github.com/zajuak/StreamGuard_Software_Analysis.git
cd StreamGuard_Software_Analysis
make report
```

**用浏览器打开仓库中的 `build/report.html`**，无需启动服务器。报告应显示 **4 个文件、6 条诊断**。在左侧搜索 `borrows`，点击中间证据路径的 `count()`，右侧会从调用方 `Client.java` 切换到被调用的 `Library.java`。

以下三个命令可以独立运行。首次执行 `make demo` 或 `make report` 时，Make 会自动构建所需的 JAR。

| 目的 | 命令 | 结果 |
| --- | --- | --- |
| 只编译工具 | `make` | 生成 `build/streamguard.jar` |
| 在终端查看示例告警 | `make demo` | 扫描 `examples/`，输出 5 条诊断 |
| 生成可点击的示例报告 | `make report` | 扫描 `examples/` 和 `tests/external/`，后者增加 1 条跨文件诊断 |

### 2. 扫描指定文件或项目

以下命令都从 **StreamGuard 仓库根目录** 执行。先用自带的单个文件试跑，确认能看到告警。

```sh
java -jar build/streamguard.jar examples/Counts.java
```

终端会显示如下诊断。

```text
examples/Counts.java:7:22 records() [SG001] 文件流可能未关闭
```

这里的 `7:22` 表示第 7 行、第 22 列。后面的证据路径说明 `records()` 打开文件流，经过 `filter()` 和 `count()` 后直接返回，没有关闭文件。

**换成自己的项目时，只需替换输入路径。** 例如，假设待分析项目与本仓库位于同一父目录，项目名为 `my-app`，Java 源码放在 `src/main/java/` 下。

```sh
java -jar build/streamguard.jar --html build/audit.html ../my-app/src/main/java
```

工具会递归扫描目录中的 Java 文件，在终端打印诊断，并把本次结果写入 `build/audit.html`。也可以一次传入多个文件或目录。需要解析第三方依赖时，用 `--classpath` 指定 JAR 或编译产物目录。要追踪跨文件调用，请将调用方和被调用方的源码一起传入。

<details>
<summary>可选：同时导出 HTML 和表格数据</summary>

```sh
java -jar build/streamguard.jar --html build/audit.html --tsv examples > build/findings.tsv
```

这条命令以 `examples/` 为输入。`--html` 指定报告路径，`--tsv` 将标准输出改为制表符分隔的诊断记录，`>` 把这些记录保存到 `build/findings.tsv`。终端仍会显示扫描统计。再次运行会覆盖这两个输出文件。

静态分析不执行目标代码。HTML 会包含文件名和源码片段，分享前请检查内容。

</details>

### 3. 生成并检查修复副本

在仓库自带的示例上运行下面的命令。**原始源码不会被修改。** `examples` 是输入目录，`build/review` 是工具即将创建的输出目录。若该目录已存在，请在以下命令中统一换用新路径。

```sh
java -jar build/streamguard.jar --repair-dir build/review examples
```

工具先打印原始告警，再尝试改写、检查类型并重新扫描。本例的修复摘要如下。

```text
repairs=1 verified=true remaining=4
```

本次扫描与 `make demo` 相同，共有 5 条告警。只有 [Counts.java](examples/Counts.java) 中的直接文件流调用链符合自动改写条件。工具用 try-with-resources 包住这条调用链，静态复查通过后写出副本。其余 4 条来自 [LogReader.java](examples/LogReader.java)，涉及提前返回、重复消费、关闭后使用和返回失效流，需人工处理。

下面两条命令分别查看改动和复扫副本。

```sh
diff -u examples/Counts.java build/review/Counts.java
java -jar build/streamguard.jar build/review
```

`diff` 中以 `-` 开头的代码行来自原文件，以 `+` 开头的代码行来自修复副本。发现差异时 `diff` 返回 1，属于预期结果。复扫应只剩 `LogReader.java` 的 4 条告警。合并改写前仍需运行目标项目的测试。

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

所有命令均在仓库根目录执行。测试脚本需要 **Python 3.9+**，仅使用标准库。

### 本地测试

| 命令 | 复现内容 | 预期结果与记录 |
| --- | --- | --- |
| `make test` | 规则定位、消融、异常处理和修复验证 | 默认配置命中 27 个基础、10 个高级标注位置。[回归记录](docs/regression.txt) |
| `make oracle` | 穷举 432 个生成方法的 10,800 次调用 | 启用数值推理后误报从 140 降到 0。[生成器](tests/oracle.py) |
| `make jdk` | 分析本机 JDK 的 `lib/src.zip` | 参考版本审阅 37 处调用，9 处候选修复通过静态复查。版本不同结果可能变化。[审阅表](docs/jdk-labels.tsv) |

### 开源项目与工具对比

首次运行需要 curl 和网络。脚本校验[依赖版本与 SHA-256](experiments/maven.lock)，运行 StreamGuard、Error Prone 与 PMD。完整模式还会在独立 JVM 中调用选定的第三方方法，测量文件描述符增量。

```sh
make
python3 experiments/compare.py --download
```

结果位于 `build/oss/results/`。用 `sites.tsv` 核对告警位置、`fd.tsv` 核对修复效果、`scores.tsv` 查看调用方对比。仓库中的[参考数据](docs/oss/)可逐项对照。

- 依赖缓存完整后，运行 `make oss` 可离线重跑。
- 只做静态分析时，运行 `python3 experiments/compare.py --download --static-only`，结果写入 `build/oss/results-static/`。
- Tai-e 需要额外准备源码和依赖。按[复现指南第 3、6 节](docs/REPRODUCE.md)可复现 758 个文件的扫描、45 个缺陷实例的注入及[计时实验](docs/timing.tsv)。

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
