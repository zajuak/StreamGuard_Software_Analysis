# StreamGuard

StreamGuard 静态分析 Java 17 源码，追踪哪个流已经被消费、谁还负责关闭文件，并检查哪些调用链可以改写成 try-with-resources。工具用 JDK 编译器解析符号，自行实现协议检查、路径分析和跨文件调用展开。分析过程不会执行被测代码。

[项目报告](REPORT.md) · [开源项目实验与工具对比](docs/oss/README.md) · [离线交互示例](docs/demo.html) · [复现实验](docs/REPRODUCE.md) · [测试样例](tests/advanced/ClientCases.java)

## 真实发行版上的验证

在 8 个开源组件中，按文件流 API 筛选出 11 个 Java 源文件、15 处调用。StreamGuard 和 Error Prone 均命中 Maven Javadoc Plugin 3.12.0 与 Samza Core 1.8.0 的两处泄漏。PMD CloseResource 的两种配置均未命中这两处。重复调用真实方法 32 次，两个原版进程各多持有 32 个文件描述符，应用自动修复后增量都为 0。[查看 24 组读数](docs/oss/fd.tsv)。

对 Commons IO 原版 PathUtils.walk 的 8 个自建调用方，StreamGuard 无需库注解便找到了 4 个实测资源累积的方法。关闭跨文件展开后命中数降为 0。Error Prone 补充契约后也命中 4 个，额外提醒了两个实际关闭资源的方法。[查看逐方法结果](docs/oss/client-matrix.tsv)。这些自建调用方单独计分。

## 一分钟演示

需要完整 JDK 17 和 Make。核心工具没有第三方依赖。请在仓库根目录执行命令。

```sh
make demo
make report
java -jar build/streamguard.jar --repair-dir build/review examples
```

1. `make demo` 对两个示例文件报告 5 条诊断。打开 [LogReader.java](examples/LogReader.java) 第 27 行，别名作为参数传给另一个方法，返回后旧流被重复消费。
2. 用浏览器打开 `build/report.html`。报告额外加入一对跨文件样例，共 6 条诊断。搜索 `borrows`，点击路径中的 `count()`，查看证据如何从 Client.java 跳到 Library.java。GitHub 预览可能只显示 HTML 源文件，下载后可离线使用。
3. 对比 [Counts.java](examples/Counts.java) 和 `build/review/Counts.java`。工具尝试修复其中一条 SG001，类型检查并复扫后剩余 4 条诊断。输出目录必须是新路径，重跑时请换名。复杂情形保留给人工审阅。

## 诊断规则

| 规则 | 触发条件 | 常见修复 |
| --- | --- | --- |
| SG001 | 某条退出路径仍负有文件流关闭责任 | 用 try-with-resources 覆盖所有出口 |
| SG002 | 已经消费或已连接下游的阶段再次使用 | 合并遍历，或从源重新创建流 |
| SG003 | 通过本身或别名使用已关闭的管道 | 在关闭之前完成求值 |
| SG004 | 返回已关闭、已消费或已经连接下游的阶段 | 在方法内收集结果，或移交仍可用的流 |

## 扫描自己的项目

```sh
make
java -jar build/streamguard.jar --help
java -jar build/streamguard.jar --html build/audit.html --tsv examples > build/findings.tsv
```

可传入多个文件或目录，递归查找 Java 源码。相关源文件需要在同一次运行中提供，跨文件调用只会展开有源码的目标。HTML 内含证据附近的源码片段和文件名，分享前请检查内容。统计写入标准错误。

| 选项 | 用途 |
| --- | --- |
| `--classpath PATH` | 指定项目依赖。路径分隔符与 javac 一致 |
| `--patch-module NAME=DIR` | 为本机 JDK 的指定模块加载相应源码，每次一个模块 |
| `--tsv`、`--html FILE.html` | 输出结构化行记录或单文件交互报告，可同时启用 |
| `--repair-dir NEW_DIR` | 将通过检查的候选改写和其他输入源码写到新目录，无适用候选时不创建目录 |
| `--exceptions` | 有未关闭责任时，额外探索未展开调用声明的异常出口 |
| `--borrow-unknown` | 假定未知调用仅借用流，保留调用者的关闭责任 |
| `--fail-on-warning` | 有告警时返回 1。类型解析失败、截断或遇到明确不支持的结构时优先返回 2 |
| `--no-guards`、`--no-alias`、`--no-calls` | 消融布尔事实、简单别名共享、调用展开 |
| `--no-cross`、`--no-cha`、`--no-numeric`、`--two-iterations` | 禁用跨文件调用、虚分派、数值约束，或将循环限制为两轮 |

默认成功扫描返回 0，参数无效、语法错误和拒绝输出的修复返回 2。类型不完整时，默认模式打印提示并继续。检查 `entries`、`truncated`、`unsupported` 和 `javacErrors`，了解实际覆盖。部分未建模的表达式不会增加 unsupported，零告警不能证明程序正确。

## 验证

测试另需 Python 3.9+ 标准库。`make test` 运行定位、消融、异常、修复及行为测试，`make oracle` 生成 432 个方法并穷举 10,800 次执行，`make jdk` 分析本机 JDK 的 src.zip。Tai-e 的依赖与完整命令见[复现实验](docs/REPRODUCE.md)。

在本机固定样本上，默认配置命中 Tai-e 的 45 个注入位置。OpenJDK 样本中有 9 处未显式关闭文件流，候选修复均通过类型检查和复扫。这 9 处只核对关闭协议，未执行修改后的 JDK。

复现开源对照实验时，先执行 `make` 和 `python3 experiments/compare.py --download`。依赖缓存完整后可离线执行 `make oss`。完整模式会在临时目录运行选定的第三方方法，详情见[复现指南](docs/REPRODUCE.md)。
