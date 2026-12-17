# StreamGuard 能定位并修复真实的文件流泄漏吗？

**在两个已发布的 Java 组件中复现了文件描述符累积。** Maven Javadoc Plugin 读取增量缓存，Samza 枚举检查点目录。原版每调用 32 次，进程都多持有 32 个文件描述符。应用 StreamGuard 生成的补丁后，两者增量都为 0，返回值检查通过。

Error Prone 也定位了这两处。更能体现 StreamGuard 设计价值的是另一个问题。当库方法返回文件流时，哪个调用方遗漏了关闭操作？在 Commons IO 原版工厂之上，我们构造了 8 个调用方法，用实际运行区分借用、代为关闭和经别名关闭。StreamGuard 无需给库加注解就定位了 4 个出现累积的调用方。以下两组实验分别计分。

[复现命令](../REPRODUCE.md) · [运行脚本](../../experiments/compare.py) · [版本及 SHA-256](../../experiments/maven.lock) · [项目报告](../../REPORT.md)

## 一、从静态告警到可观察的资源占用

### 案例 A · Apache Maven Javadoc Plugin 3.12.0

[发行源码包](https://repo.maven.apache.org/maven2/org/apache/maven/plugins/maven-javadoc-plugin/3.12.0/maven-javadoc-plugin-3.12.0-sources.jar)中，`AbstractJavadocMojo.java` 第 5008 行的 `isUpToDate` 在缓存存在时打开文本流，收集每一行，比较配置后返回。返回给调用者的是布尔值，调用者无法通过它关闭原流。

实验用插件自己的 `StaleHelper` 写入匹配的缓存，通过反射调用原有私有方法。缓存命中时应返回 true，未创建缓存的对照应返回 false。修复器保留原有的局部变量，在 try-with-resources 内完成赋值。[上游快照 a21bcd9](https://github.com/apache/maven-javadoc-plugin/blob/a21bcd98190b4ca9af114d27ef9903084e674636/src/main/java/org/apache/maven/plugins/javadoc/AbstractJavadocMojo.java#L4963-L4964) 中的字符集写法已有变化，仍能看到相同的未关闭模式。

### 案例 B · Apache Samza Core 1.8.0

[发行源码包](https://repo.maven.apache.org/maven2/org/apache/samza/samza-core_2.12/1.8.0/samza-core_2.12-1.8.0-sources.jar)中，`StorageManagerUtil.java` 第 382 行的 `getTaskStoreCheckpointDirs` 通过目录流筛选任务检查点，返回文件列表。底层目录流在方法退出时仍然打开。

实验创建 `store/task-1` 和 `store/other-1`，直接调用公开方法，断言只返回前一个目录。存储目录不存在时应返回空列表。修复器把结果列表的声明保留在外层，在受保护的块内完成筛选和赋值，使原返回语句仍能访问列表。这一处有[公开修复提案 SAMZA-2702](https://github.com/apache/samza/pull/1547)，用于检验能否复现已知问题。[上游快照 34e3102](https://github.com/apache/samza/blob/34e3102fc3e0403768fe00a1b84d5c0304c4c056/samza-core/src/main/java/org/apache/samza/storage/StorageManagerUtil.java#L446-L450) 仍可见这条调用链。两处快照只做源码核对，运行时结果均针对上述发行版本。

### 干预与对照

[FdProbe.java](../../experiments/FdProbe.java) 先核对目标类加载位置，每个进程预热 4 次，再调用 32 次，每次检查返回值。使用 Temurin 17.0.20.1、macOS arm64、128 MiB 固定堆与 SerialGC。通过 UnixOperatingSystemMXBean 读取进程打开的文件描述符数（FD）。以下每格是相对预热后基准的增量，两项目各重复 3 次，全部重复的读数一致。

| 两个项目分别运行的条件 | 8 次 | 16 次 | 24 次 | 32 次 |
| --- | ---: | ---: | ---: | ---: |
| 原版 JAR，缓存或目录不存在 | 0 | 0 | 0 | 0 |
| 原版 JAR，触发资源打开 | +8 | +16 | +24 | +32 |
| 原始源码重新编译，同一输入 | +8 | +16 | +24 | +32 |
| 自动改写后重新编译，同一输入 | 0 | 0 | 0 | 0 |

[24 个独立 JVM 的原始读数](fd.tsv)显示测量窗口内 GC 次数增量均为 0。重编组与修复组使用相同的 javac 选项和依赖，只有目标类源码不同。输入对照排除了相同方法不走打开分支时的累积。修复前后差异支持未关闭流导致了这段时间的 FD 增长。这里只执行指定方法，未运行完整 Maven 构建或 Samza 集群。实验无法判断生产环境触发频率、GC 后的占用或是否会耗尽系统资源。

## 二、真实源码上的横向比较

样本覆盖构建、流处理、版本控制、数据库、框架和通用库。按场景和已观察到的正反例选样，其中 Samza 受已有提案启发。样本未随机抽取，不能估算开源项目缺陷率，也不主张首次发现。

| Maven 发行模块 | Java 条目 | 送入分析的文件 | 目标位置 | 源码审阅 |
| --- | ---: | ---: | ---: | --- |
| Commons Compress 1.27.1 | 404 | 1 | 1 | 资源声明保护 |
| Commons IO 2.17.0 | 257 | 2 | 2 | 1 处有保护，1 处返回流 |
| Commons Lang 3.17.0 | 249 | 1 | 1 | 资源声明保护 |
| H2 2.3.232 | 835 | 1 | 1 | 资源声明保护 |
| Maven Javadoc Plugin 3.12.0 | 39 | 1 | 1 | 实测累积 |
| Eclipse JGit 7.1.0.202411261347-r | 934 | 3 | 7 | 全部有保护 |
| Samza Core 1.8.0（Scala 2.12） | 437 | 1 | 1 | 实测累积 |
| Spring Core 6.2.1 | 784 | 1 | 1 | 资源声明保护 |
| **合计** | **3,939** | **11** | **15** | **12 处有保护，1 处返回流，2 处未关闭** |

先对源码包中的 Java 条目做文本检索，再把包含单行 `Files.list/lines/walk/find` 调用的 **11 个完整文件** 和相同项目依赖交给各工具。静态导入、跨行写法和只调用包装方法的文件可能漏选。逐个检查了入选位置，没有第三方盲审。[覆盖记录](coverage.tsv)和[逐行标注与命中](sites.tsv)保留完整路径。StreamGuard 的 34 个分析入口中有 3 个达到预算上限，类型错误为 0。[分析统计](release-stats.txt)和[告警路径](release-traces.tsv)可用于检查覆盖。

| 工具配置 | 两个实测位置命中 | 12 个有保护位置告警 | 返回流位置告警 | 其余位置告警 |
| --- | ---: | ---: | ---: | ---: |
| StreamGuard 默认 | 2 | 0 | 0 | 0 |
| Error Prone 2.36.0 | 2 | 0 | 1 | 1 |
| PMD Java 7.10.0 默认规则参数 | 0 | 0 | 0 | 9 |
| PMD Java 7.10.0 移除流豁免 | 0 | 0 | 0 | 10 |

仅比较 SG001 对应的资源关闭问题。Error Prone 启用 [StreamResourceLeak](https://errorprone.info/bugpattern/StreamResourceLeak) 和 MustBeClosedChecker，其他规则关闭。PMD 启用 [CloseResource](https://docs.pmd-code.org/pmd-doc-7.10.0/pmd_rules_java_errorprone.html#closeresource)。[PMD 运行器](../../experiments/PmdRun.java)另外从 allowedResourceTypes 中移除 4 个流类型，检查默认豁免的影响。

按源文件与行号匹配，再核对[所有告警](release-events.tsv)。Error Prone 在 PathUtils 第 1847 行提示返回流的契约，第 1272 行涉及另一类目录资源。PMD 的其他告警也保留在原表。返回流可能构成有效移交，其他位置还涉及不同资源类型，均不计作已确认泄漏或误报。两个实测阳性不足以对工具整体精度排名。

## 三、谁应该负责关闭库返回的流？

Commons IO 的 `PathUtils.walk` 包装 `Files.walk`，增加过滤后返回流。我们用[自建调用方](../../experiments/WalkClients.java)配合原版 PathUtils 源码做静态分析，再用[运行时探针](../../experiments/WalkProbe.java)连接发行版 JAR。在含一个文件的临时目录上，每个方法先预热一次，再测 8 次。共运行 3 个独立 JVM，结果一致。早退样例指定 skip 为 true。这些客户端不属于 Commons IO 上游。

| 方法 | 实际行为 | 每 8 次 FD 增量 | StreamGuard |
| --- | --- | ---: | --- |
| first | 找到首项就返回 | +8 | 报告 |
| managed | 资源声明保护短路求值 | 0 | 无 |
| early | 进入受保护块之前返回 | +8 | 报告 |
| finallyCloses | finally 关闭 | 0 | 无 |
| borrowed | 辅助方法取首项后返回 | +8 | 报告 |
| delegated | 辅助方法代为关闭 | 0 | 无 |
| forgetAlias | 通过别名短路消费 | +8 | 报告 |
| closeAlias | 通过别名关闭原管道 | 0 | 无 |

按方法去重，同一方法内多次告警算一次。只计定位到调用方的告警，工厂内的提醒另存。以给定输入下 FD 是否增长为标签，零增量仅表示本次执行未观测到累积。

| 配置 | 命中 TP | 额外提醒 FP | 漏报 FN | 正确无告警 TN |
| --- | ---: | ---: | ---: | ---: |
| StreamGuard | 4 | 0 | 0 | 4 |
| StreamGuard 禁用跨文件分析 | 0 | 0 | 4 | 4 |
| Error Prone，原版库 | 0 | 0 | 4 | 4 |
| Error Prone，工厂添加 @MustBeClosed | 4 | 2 | 0 | 2 |
| PMD 默认规则参数 | 0 | 0 | 4 | 4 |
| PMD 移除流豁免 | 2 | 1 | 2 | 3 |

[逐方法读数](client-matrix.tsv) · [计分表](scores.tsv) · [原始事件](clients-events.tsv) · [跨文件路径](clients-traces.tsv)

**跨文件展开贡献了什么？** 关闭该功能后，[跨文件调用数](clients-no-cross-stats.txt)降至 0，恢复后[展开 8 次](clients-stats.txt)。例如 borrowed 的第 36 行通过 PathUtils 第 1847 行取得文件管道，再交给第 33 行的 take。take 只消费流，关闭责任一直保留到 borrowed 返回。delegated 的辅助方法使用资源声明，因而清除了同一责任。跨文件展开需要提供库源码。

**给对照工具补充契约后呢？** Error Prone 在原库上会提示工厂返回资源。按照其规则建议，我们在临时副本的工厂签名上补充 @MustBeClosed，保持行号不变。它随后找回全部 4 个调用方，同时提醒 delegated 和 closeAlias。两例都在运行中关闭了资源。按 FD 标签它们属于额外提醒，按局部契约检查仍可理解。移除豁免的 PMD 对 forgetAlias 发出两条提醒，合并后命中两个方法，另对 closeAlias 提醒一次。

**结论与边界。** 直接调用的两处泄漏证明了修复的实际效果。跨文件样例解释了阶段消费与管道关闭分开建模的价值。两者结合，可以从遗漏关闭的调用方追溯到库内资源源头，并用实际进程指标验证可自动改写的直接调用。8 个自建样例只验证这些机制，不能据此推断在任意第三方项目上优于其他工具。
