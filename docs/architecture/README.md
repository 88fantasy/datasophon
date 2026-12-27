# 公共依赖与消费者基线（AO-20 / AO-21）

## AO-21 复验

以 `9b6321a8` 为基线。common、API 和 Worker 直接使用 Hutool core、crypto、http，
K8s Agent 直接使用 core，并经 common 获得另外两个组件。三端保留 FreeMarker 和
`bcprov-jdk18on`。拆分后不再分发 Hutool 的模板 SPI，探针输出 `hutool-template=not-packaged`。
Worker 仍需直接渲染 FreeMarker 模板。探针还检查 Bouncy Castle 提供者和 SM4 往返，只记录结果。

在两个版本的干净副本中使用 JDK 21 和同一份已校验的 UI ZIP。按根目录构建说明生成 ZIP，
将 `ui` 设为其绝对路径。以下命令只对相对基线有变化的 Java 文件运行格式检查。

```bash
set -eu
files=$(git diff --name-only 9b6321a8 HEAD -- '*.java' | sed 's/\./[.]/g' | paste -sd '|' -)
scope=".*(${files:-(?!)})$"
./mvnw -B -s "$HOME/.m2/setting.xml" -Dmaven.gitcommitid.nativegit=true \
  -Dspotless.ratchetFrom=NONE "-DspotlessFiles=$scope" \
  -pl datasophon-common,datasophon-grpc-api,datasophon-api,datasophon-worker,datasophon-k8s-agent \
  -DskipTests -Dui.archive="$ui" -Dui.sha256="$(cat "$ui.sha256")" clean package \
  org.apache.maven.plugins:maven-dependency-plugin:3.6.1:tree \
  -Dverbose -Dscope=runtime -DoutputFile=target/runtime-tree.txt
python3 -B docs/architecture/runtime_dependencies.py target/runtime-report --probes baseline
```

逐端核对 `*.lib`、`*.spi` 和 `probes.tsv`。统计体积时按普通发布包一级 `lib/*.jar`
成员的字节数求和。树中被标为重复省略的依赖仍可能随包分发。

## AO-20 历史试验

以下记录和命令对应拆分前的 reactor。在 `0350419ca3200975526e46786145e6c41d9a5c9d`，唯一试验边为
`datasophon-common → org.freemarker:freemarker:2.3.30`。Worker 已经直接声明该库。
API 和 K8s Agent 均由 common 引入。两者移除 JAR 后，Hutool SPI 能发现的模板引擎发生变化。
仓内未找到直接调用 Hutool 模板工厂的生产代码，仍需核对插件和实际业务调用。

### 历史复验

从同一提交的两个全新、可信的本地副本分别执行以下命令。工作目录为仓库根，使用 JDK 21
并设置 `JAVA_HOME`，Python 3.10+ 只需标准库。采集前确认无旧 `target/`，采集期间不切换提交。
本次使用 GraalVM 21.0.7、Wrapper 3.8.4、Python 3.14.3、默认 Maven profile 和已预热的本地仓库。
按本机配置在 Wrapper 命令中补充 `-s`，首次下载依赖时去掉 `-o` 并记下仓库来源。

```bash
set -eu
./mvnw -version
./mvnw -o -B \
  -pl datasophon-common,datasophon-grpc-api,datasophon-ui-v2,datasophon-api,datasophon-worker,datasophon-k8s-agent \
  -Dskip.installnodenpm -Dskip.npm -DskipTests package \
  org.apache.maven.plugins:maven-dependency-plugin:3.6.1:tree \
  -Dverbose -Dscope=runtime -DoutputFile=target/runtime-tree.txt
python3 -B docs/architecture/runtime_dependencies.py target/runtime-report --probes freemarker
```

按目的选择采集模式。每次传入一个新的输出目录。

| 参数 | 输出与前提 |
| --- | --- |
| 不传 `--probes` | 只生成 9 个依赖和制品清单文件，采集阶段无需 JDK 或 FreeMarker。没有 JVM 运行证据 |
| `--probes baseline` | 增加 `probes.tsv`，按实际分发包运行三个 JVM。用于比较调整前后的发布包，Worker 仍需 FreeMarker 执行渲染 |
| `--probes freemarker` | 复现下文的六组对照，各包必须恰有一个 FreeMarker JAR。已经移除该库的包请用 `baseline` |

脚本依据依赖树的模块版本选择 Manager 和 K8s Agent 普通发布包，Worker 使用 `datasophon-worker.tar.gz`。
同目录的 Docker 包不会参与采集，缺少普通包时直接报错。请通过脚本运行探针，Agent 只在隔离工作目录创建临时配置，若已有 `conf/api.properties` 会拒绝覆盖。

从两份副本的父目录用 `diff -ru A/target/runtime-report B/target/runtime-report` 比较所有文件。
本次两个隔离副本各产出 10 个报告文件，逐字节一致。上述基线提交的报告目录内执行
`shasum -a 256 *.txt *.tsv *.spi *.lib | LC_ALL=C sort -k 2 | shasum -a 256`
得到 `af60b9d2e6bc7ff79ab7f3df0b7ed43ec60d9e69617e38eb1813c913835128a7`。
摘要包含提交号，换提交时应比较同一提交的两次采集。

当前基线的 FreeMarker、Hutool 和 Hadoop JAR 在本地缓存登记的来源 ID 为 `central` 和
`maven_central`，MySQL 驱动为 `central`。离线采集无法区分同一文件最后下载自哪个镜像。
脚本只接受新输出目录，退出码为零且最后生成 `commit.txt` 才能用于比对。
如 AO-12 调整 reactor，按新发布流程重新采集，保留三个消费者及各自的真实分发包。

本次 5 个夹具测试和 Surefire 中 5 个 `RemoteTemplateLoaderTest` 用例全部通过，零跳过。
以下回归独立于打包。第一条覆盖增加显式依赖、缺失父节点和仅由 SPI 发现的测试 JAR，另检查无 FreeMarker 采集、普通包与 Docker 包选择、三端排除项及 SPI 编码错误定位。
第二条使用回环 HTTP 服务检查 Worker 模板加载及回退。打包阶段跳过前端和单测，不作为发布验收。

```bash
python3 -B docs/architecture/test_runtime_dependencies.py -v
./mvnw -o -B -pl datasophon-worker -am -Dtest=RemoteTemplateLoaderTest \
  -DskipTests=false -Dsurefire.failIfNoSpecifiedTests=false -DfailIfNoTests=false test
```

### 如何读报告

- `paths.txt` 每行是一条完整引入链。保留 Maven 的版本管理、冲突及重复省略信息。
  本次共 1,155 条，其中 23 条冲突省略、557 条重复省略。common 有 21 条直接边。
- `exclusions.tsv` 列出根及四模块 POM 明示的排除项，并扫描 API、Worker 和 K8s Agent 普通包的 assembly 依赖排除项。基线共 46 行，其中 Agent assembly 无依赖排除项。
  这是声明清单，是否生效需对照依赖树及实际 JAR。原始树在各模块 `target/runtime-tree.txt`。
- `*.lib` 来自分发包一级 `lib/`，排除外置 Java agent。`*.spi` 每行记录 JAR、接口和提供者。
  仅覆盖 `META-INF/services`，不能推断反射、配置或 Java 模块服务均无使用。
- `--probes freemarker` 的 `probes.tsv` 来自六个独立 JVM。每次只放入一个消费者的 JAR 以及探针类，按文件名排序，
  保留完整组，再从 JVM 类路径剔除 FreeMarker 做对照。此实验没有修改分发包或解析后的 Maven 依赖图。
  每组都解析入口签名，并用 `ServiceLoader` 发现 `NexusPackageStorage` 与 MySQL 驱动，不连接远端。
  三个完整包均通过 Hutool 发现 `FreemarkerEngine`，从各自类路径剔除 JAR 后均返回 `unavailable`。

| 消费者 | 路径数 / 冲突省略 | lib JAR / SPI 声明 | 包内抽查 | 基线与剔除 FreeMarker 后的运行证据 |
| --- | --- | --- | --- | --- |
| API | 417 / 10 | 200 / 185 | `datasophon-manager-3.0-SNAPSHOT/lib/datasophon-common-3.0-SNAPSHOT.jar` | 两组入口及存储、JDBC 提供者均可解析。未启动依赖数据库的 Master |
| Worker | 351 / 5 | 154 / 170 | `datasophon-worker/lib/freemarker-2.3.30.jar` | 完整组调用 `FreemakerUtils.renderDefaultConfigFormat` 返回 `count=0`。剔除后探针自身在构造 `Template` 时缺类，尚未进入 Worker 渲染方法。未启动 Worker main |
| K8s Agent | 225 / 4 | 130 / 148 | `datasophon-k8s-agent/lib/hadoop-common-3.3.6.jar` | 两组均用临时公钥在回环随机端口启动 Spring 上下文，检查健康控制器后关闭 |

### 唯一试验边与迁移目标

| 声明者与消费者 | 使用和加载方式 | 迁移目标（待确认） | 需保护的行为与回退入口 |
| --- | --- | --- | --- |
| common 直接声明 FreeMarker，API 和 Agent 传递引入 | API 的 `OtelCollectorConfigService` 传递模板名。三个包通过 Hutool 的 `TemplateEngine` SPI 发现 `FreemarkerEngine` | 确认 API 和 Agent 不需要该能力后，才考虑移除 common 声明 | 核对插件与业务模板。回归时恢复 common POM 声明并以同一版本重打三包 |
| API 测试经 common 引入 | `SeaTunnelDdlLoadTest` 直接使用 `Configuration`、`Template` 和 `TemplateException`，运行时树不覆盖测试编译 | 若移除 common 声明，API 显式声明 `test` 作用域，沿用父 POM 版本 | 保留模板渲染和缺参异常断言。回退时连同 common 一起恢复原 API POM |
| Worker 直接声明，common 路径重复省略 | `RemoteTemplateLoader`、`FreemakerUtils`、`ConfigureServiceHandler` 及 6 个模板测试类直接引用 | 保留 Worker 直接声明和父 POM 版本 | 保护模板加载、渲染和异常分类。Worker POM 保持原状，复跑模板回归 |

**单边对照**　在 `5c08332d` 的临时副本中仅移除 common 声明，API 测试编译在 `SeaTunnelDdlLoadTest` 的三处导入失败。
补充 API 测试依赖后，该类 8 项测试通过。重新打包并按 `--probes baseline` 检查，API、Worker、Agent 的 JAR 数分别从 200、154、130 变为 199、154、129。
Worker 仍发现原引擎并渲染出 `count=0`。API 和 Agent 的 Hutool 引擎均不可用，Agent 可启动。
POM 改动仅用于临时副本，采集使用本次修订的脚本。未验证 Master、Worker 完整启动或外部插件。

### 其他依赖与保留依据

以下各项维持现有声明和加载位置，本轮没有迁移或回退操作。

| 类别与声明 | 实际路径与加载方式 | 需保护的行为与证据边界 |
| --- | --- | --- |
| 公共类型，三个消费者直接依赖 common | API 的 `OtelCollectorConfigService` 构造 `ServiceRoleOperateCommand`，Worker 的 `WorkerCommandGrpcService` 消费。Agent 的 `K8sAgentAuthInterceptor` 引用鉴权常量与 `Result` | 保留共享命令与响应契约 |
| 制品，common 的存储 SPI 和 commons-compress | API 的 `DispatcherWorkerService`、Worker 的 `InstallServiceHandler` 经 `StorageUtils` 取包。API 的 `ExtRepoMetaServiceImpl` 用 `TarUtils`，Worker 安装路径用 `ZipUtils`。Agent 随 common 获得实现 | 保留 SPI 发现与解压路径。未验证真实仓库下载 |
| 归档，common 声明 Ant、zip4j | common 的 `FileUtils` 直接使用 Ant 的 `org.apache.tools.tar.TarEntry` 和 `TarInputStream`。未发现 zip4j 直接导入 | 保留 tar 编译依赖。zip4j 未做移除对照，待评估 |
| 加密，common 声明 bcprov-jdk18on | `PasswordSupport`、API 的 `MetaUtils` 调用 Hutool `SmUtil.sm4`，三包均有 Bouncy Castle 提供者声明 | 保留 SM4 能力。独立 JVM 中去掉 bcprov 后调用缺少 `org.bouncycastle.crypto.Digest` |
| Hadoop，common 声明 hadoop-common、hadoop-auth，Worker 另声明 hadoop-common | API 的 `FrameServiceServiceImpl` 依赖 `VersionUtil`，Worker 的 `JuicefsUtil` 使用 `FileSystem`，三个包都有文件系统 SPI 条目，Agent 未见直接调用 | 保留版本排序、文件系统及认证。未完成 Kerberos 和 JuiceFS 实际读写验证 |
| JDBC，common、API、Worker 直接声明 mysql-connector-j | common 的 `OlapUtils` 用 `Class.forName`，API 的 `application.yml` 指定驱动，Worker 的 `JdbcConnectorUtils` 动态加载，Agent 经 common 获得 JDBC SPI | 保留动态驱动发现。未连接实际数据库 |

后续须先复核 #54、AO-12、AO-19 的合入状态，重采基线并补充 API 启动及外部模板调用证据。
本票仅增加离线探针和报告，停用时保留已采集证据即可。
