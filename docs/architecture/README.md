# 公共依赖与消费者基线（AO-20）

**建议暂缓 AO-21。** 在 `0350419ca3200975526e46786145e6c41d9a5c9d`，唯一试验边为
`datasophon-common → org.freemarker:freemarker:2.3.30`。Worker 已经直接声明该库。
API 和 K8s Agent 均由 common 引入。两者移除 JAR 后，Hutool SPI 能发现的模板引擎发生变化。
仓内未找到直接调用 Hutool 模板工厂的生产代码，仍需核对插件和实际业务调用。

## 复验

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
python3 docs/architecture/runtime_dependencies.py target/runtime-report
```

从两份副本的父目录用 `diff -ru A/target/runtime-report B/target/runtime-report` 比较所有文件。
本次两个隔离副本各产出 10 个报告文件，逐字节一致。上述基线提交的报告目录内执行
`shasum -a 256 *.txt *.tsv *.spi *.lib | LC_ALL=C sort -k 2 | shasum -a 256`
得到 `af60b9d2e6bc7ff79ab7f3df0b7ed43ec60d9e69617e38eb1813c913835128a7`。
摘要包含提交号，换提交时应比较同一提交的两次采集。

当前基线的 FreeMarker、Hutool 和 Hadoop JAR 在本地缓存登记的来源 ID 为 `central` 和
`maven_central`，MySQL 驱动为 `central`。离线采集无法区分同一文件最后下载自哪个镜像。
脚本只接受新输出目录，退出码为零且最后生成 `commit.txt` 才能用于比对。
如 AO-12 调整 reactor，按新发布流程重新采集，保留三个消费者及各自的真实分发包。

本次 3 个夹具测试和 Surefire 中 5 个 `RemoteTemplateLoaderTest` 用例全部通过，零跳过。
以下回归独立于打包。第一条覆盖增加显式依赖、缺失父节点和仅由 SPI 发现的测试 JAR。
第二条使用回环 HTTP 服务检查 Worker 模板加载及回退。打包阶段跳过前端和单测，不作为发布验收。

```bash
python3 -B docs/architecture/test_runtime_dependencies.py -v
./mvnw -o -B -pl datasophon-worker -am -Dtest=RemoteTemplateLoaderTest \
  -DskipTests=false -Dsurefire.failIfNoSpecifiedTests=false -DfailIfNoTests=false test
```

## 如何读报告

- `paths.txt` 每行是一条完整引入链。保留 Maven 的版本管理、冲突及重复省略信息。
  本次共 1,155 条，其中 23 条冲突省略、557 条重复省略。common 有 21 条直接边。
- `exclusions.tsv` 列出根及四模块 POM 明示的排除项，另含 API、Worker assembly 的排除项，共 46 行。
  这是声明清单，是否生效需对照依赖树及实际 JAR。原始树在各模块 `target/runtime-tree.txt`。
- `*.lib` 来自分发包一级 `lib/`，排除外置 Java agent。`*.spi` 每行记录 JAR、接口和提供者。
  仅覆盖 `META-INF/services`，不能推断反射、配置或 Java 模块服务均无使用。
- `probes.tsv` 来自六个独立 JVM。每次只放入一个消费者的 JAR 以及探针类，按文件名排序，
  保留完整组，再从 JVM 类路径剔除 FreeMarker 做对照。此实验没有修改分发包或解析后的 Maven 依赖图。
  每组都解析入口签名，并用 `ServiceLoader` 发现 `NexusPackageStorage` 与 MySQL 驱动，不连接远端。

| 消费者 | 路径数 / 冲突省略 | lib JAR / SPI 声明 | 包内抽查 | 基线与剔除 FreeMarker 后的运行证据 |
| --- | --- | --- | --- | --- |
| API | 417 / 10 | 200 / 185 | `datasophon-manager-3.0-SNAPSHOT/lib/datasophon-common-3.0-SNAPSHOT.jar` | 两组入口及存储、JDBC 提供者均可解析。未启动依赖数据库的 Master |
| Worker | 351 / 5 | 154 / 170 | `datasophon-worker/lib/freemarker-2.3.30.jar` | `FreemakerUtils.renderDefaultConfigFormat` 先返回 `count=0`，剔除后按预期报 FreeMarker 类缺失。未调用会创建系统用户并注册的 Worker main |
| K8s Agent | 225 / 4 | 130 / 148 | `datasophon-k8s-agent/lib/hadoop-common-3.3.6.jar` | 两组均用临时公钥在回环随机端口启动 Spring 上下文，检查健康控制器后关闭 |

## 消费者与回退

| 类别与声明 | 实际路径与加载方式 | 需保护的行为与决策 |
| --- | --- | --- |
| 公共类型，三个消费者直接依赖 common | API 的 `OtelCollectorConfigService` 构造 `ServiceRoleOperateCommand`，Worker 的 `WorkerCommandGrpcService` 消费。Agent 的 `K8sAgentAuthInterceptor` 引用鉴权常量与 `Result` | 保留共享命令与响应契约 |
| 模板，common 与 Worker 直接声明 FreeMarker | Worker 的 `RemoteTemplateLoader` 与 `FreemakerUtils` 直接使用。API 的 `OtelCollectorConfigService` 传递模板名。三个包的 `hutool-all-5.8.40.jar` 都注册了 `TemplateEngine` | 保留 Worker 的显式依赖。三个包的 `ServiceLoaderUtil.loadFirstAvailable` 均从 `FreemarkerEngine` 变成不可用。待确认 API、Agent 可放弃该能力后，再评估只从 common 移除 |
| 制品，common 的存储 SPI 和 commons-compress | API 的 `DispatcherWorkerService`、Worker 的 `InstallServiceHandler` 经 `StorageUtils` 取包。API 的 `ExtRepoMetaServiceImpl` 用 `TarUtils`，Worker 安装路径用 `ZipUtils`。Agent 随 common 获得实现 | 保留 SPI 发现与解压路径。未验证真实仓库下载 |
| Hadoop，common 声明 hadoop-common、hadoop-auth，Worker 另声明 hadoop-common | API 的 `FrameServiceServiceImpl` 依赖 `VersionUtil`，Worker 的 `JuicefsUtil` 使用 `FileSystem`，三个包都有文件系统 SPI 条目，Agent 未见直接调用 | 保留版本排序、文件系统及认证。未完成 Kerberos 和 JuiceFS 实际读写验证 |
| JDBC，common、API、Worker 直接声明 mysql-connector-j | common 的 `OlapUtils` 用 `Class.forName`，API 的 `application.yml` 指定驱动，Worker 的 `JdbcConnectorUtils` 动态加载，Agent 经 common 获得 JDBC SPI | 保留动态驱动发现。未连接实际数据库 |

后续须先复核 #54、AO-12、AO-19 的合入状态，重采基线并补充 API 启动及外部模板调用证据。
若确认可移除，仅测试 common 的这条边，继续使用 Worker 的直接声明及父 POM 管理的版本。
出现功能或加载回归时恢复该声明并按同版本重打三个包。本票仅增加离线探针和报告，停用时保留已采集证据即可。
