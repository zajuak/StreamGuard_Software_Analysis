# 实验复现指南

所有命令从 StreamGuard 根目录执行。记录使用 Temurin 17.0.20.1、Python 3.9 和 macOS。核心工具与第 1、2、4 节实验只需本地环境。第 3、5 节使用外部制品。

## 1. 默认测试与运行时对照

```sh
make test
make oracle
make report
```

[回归记录](regression.txt)包括基础样例、真实 JDK 运行行为、核心开关消融以及自动修复的前后对照。部分实验有意关闭模块，预期会出现漏报和误报。测试断言记录了这些差异。

- `tests/check.py` 按规则和行号匹配 Cases.java，检查命令行退出码及只有二进制依赖的调用。
- `tests/verify.py` 按文件、行和规则核对高级样例。额外检查 CRLF、变量重名、HTML 特殊字符、已有输出目录保护、修复副本编译和程序输出。仅执行测试脚本自己创建的样例。
- `tests/oracle.py` 生成并编译局部程序。Java 实际抛出 IllegalStateException 的方法集合构成 SG002 的真值集合。输入空间是两个整数分别取 -2 到 2。程序中有范围检查，域外输入直接退出。
- `make report` 输出 build/report.html。可与仓库中的 [demo.html](demo.html) 对照。测试时在 1360 像素及 390 像素两个窗口宽度下检查了筛选、源行切换、折叠改写和空结果。

## 2. 真实 OpenJDK 源码

```sh
make jdk
# 也可显式提供另一个与运行 JDK 匹配的源码包
python3 tests/jdk.py --source /path/to/jdk/lib/src.zip
```

使用 java.home 下的 lib/src.zip。脚本按模块把命中单行 Files.list、walk、lines、find 语法的文件复制到临时目录，跳过常见注释行。用 javac 的模块补丁选项解析，随后在临时目录验证修复。只分析选出的文件，每个模块单独建索引。整个过程既不修改安装的 JDK，也不运行改写后的 JDK。

[审阅清单](jdk-labels.tsv)逐项记录 37 个位置。managed 表示受 try-with-resources 保护，returned 表示从当前方法返回流，unclosed 表示消费后没有显式关闭。后两类只判断当前方法边界，不能据此断言调用链末端一定泄漏。[测量记录](jdk.txt)附模块计数和所选源码的 SHA-256。不同操作系统、JDK 版本或供应商会影响文件集合。样本不匹配时保留扫描结果并跳过打分。

## 3. Tai-e 规模实验与注入

课内公开版本为 [08bdd31](https://github.com/Flying2019/sa-lab-handout/tree/08bdd31ed1aaeea0cc0d2840eaf1a2d2cbc2fd47/handout/Tai-e)。实验只用 src/main/java/pascal，未包含个人实验解答。先准备源码和包含依赖的 JAR。首次构建 Tai-e 需要 Gradle 依赖。下方 T 换成实际路径。

```sh
make
T=../sa-lab-handout/handout/Tai-e
(cd "$T" && sh ./gradlew fatJar)
SRC="$T/src/main/java/pascal"
CP="$T/build/tai-e-all-0.5.5-SNAPSHOT.jar"
java -jar build/streamguard.jar --classpath "$CP" "$SRC"
java -jar build/streamguard.jar --two-iterations --classpath "$CP" "$SRC"
python3 tests/mutate.py "$SRC" "$CP"
```

[测量记录](taie.txt)依次给出完整扫描、固定两轮、原始子集、三种注入及跨文件消融。脚本筛选有单行资源声明或 Stream 可变参数的文件，在临时副本上每轮批量注入同类缺陷。按文件名、行号、规则匹配，目标版本的文件名唯一。变异的正则只针对该版本的声明形式。程序在默认配置下漏报、误报或类型检查出错会导致实验失败。

## 4. 审阅修复

```sh
java -jar build/streamguard.jar --repair-dir build/review examples
diff -u examples/Counts.java build/review/Counts.java
java -jar build/streamguard.jar build/review
```

diff 在文件有差异时返回 1，属于预期结果。工具只生成输入 Java 文件的副本，其他项目文件不会被复制。编译器归属和告警差异是候选检查条件。修改资源清理顺序可能引入可观察的异常，合并前仍需项目自身的测试。

## 5. 真实发行包、基线工具与文件描述符

先运行 `make`。需要 JDK 17、Python 3.9+、curl 和 Make。完整实验使用支持 UnixOperatingSystemMXBean 的 JVM，进程需留出至少 96 个文件描述符。

```sh
make
python3 experiments/compare.py --download
# 依赖缓存完整时可离线重跑
make oss
```

只运行静态部分可用 `python3 experiments/compare.py --download --static-only`，缓存就绪后省去 `--download`。完整输出位于 `build/oss/results/`，仅静态输出位于 `build/oss/results-static/`。两种模式都生成 `release.html`、`clients.html` 和 `repairs.diff` 供本地审阅。HTML 内含少量源码上下文。换版本需要同步更新依赖清单、实验夹具和位置标注。

[实验脚本](../experiments/compare.py)按 [Maven 清单](../experiments/maven.lock)下载缺失的源码、二进制包、工具与依赖，先访问 Maven Central，再尝试 Google 镜像。每次运行校验 SHA-256。所有分析输入都在新建的临时目录中，禁止注解处理，不执行上游构建脚本。静态阶段运行 StreamGuard、Error Prone 和 PMD。完整模式会在独立 JVM 中执行选中的第三方方法和本项目的测试代码。测量期间发生 GC、返回值检查失败或目标类来源不符会中止实验。

按顺序核对 [15 处位置](oss/sites.tsv)、[24 组读数](oss/fd.tsv)、[8 个调用方](oss/client-matrix.tsv)和[按方法计分](oss/scores.tsv)。报告中的 TSV 来自本次运行，脚本把新结果写在 build 下。可用以下命令核对差异。平台和运行时可能影响 FD 读数。

```sh
for f in docs/oss/*.tsv docs/oss/*.txt; do
  diff -u "$f" "build/oss/results/$(basename "$f")" || exit 1
done
```

见[开源实验报告](oss/README.md)了解版本、触发条件、对照设置和解释边界。

## 6. 端到端计时与模型反例

[计时脚本](../experiments/timing.py)复用第 5 节的本地制品缓存。先执行 `make`，完成第 5 节的依赖下载。下列两种计时方式任选其一，第二种需要第 3 节设置的 T 和已生成的 Tai-e fatJar。

```sh
python3 experiments/timing.py > build/timing-small.tsv
python3 experiments/timing.py --taie "$T" > build/timing.tsv
```

第 0 轮保留在[原始数据](timing.tsv)中，统计量取第 1 至 5 轮。每轮按相同顺序各启动一个新 JVM。时间输出到标准输出，汇总写到标准错误。每次运行耗时会变化，先比较文件数、入口数、告警和截断统计。

[模型反例](../experiments/Boundaries.java)只需要 JDK 17 和本项目编译好的 JAR。

```sh
java -jar build/streamguard.jar experiments/Boundaries.java
java experiments/Boundaries.java
```

对照[静态与运行输出](boundaries.txt)。当前实现报告 square 和 direct，真实重复消费出现在 capture 和 direct。反例用于记录能力边界，将来模型改进后结果可能发生变化。
