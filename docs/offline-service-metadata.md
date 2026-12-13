# 离线检查物理服务元数据

在上传服务包前，从本地物理服务目录检查 `service_ddl.json` 和同目录下的 `templates/`。每次扫描指定一个框架。输入可以同时包含 `服务名/service_ddl.json` 和 `服务名/版本/service_ddl.json`。按相对路径逐个报告，保留同名服务的所有版本。扫描器只读本地文件，不启动 Spring、不访问数据库或 Nexus，也不执行脚本或渲染模板。

## 编译和复验

在仓库根目录使用 JDK 21。以下命令用本地 Maven 缓存编译、测试并准备 CLI 类路径。首次准备依赖时可去掉 `-o`。两个 Git 参数和文件过滤器允许在 linked worktree 中定向运行格式检查。

```bash
./mvnw -o -pl datasophon-common,datasophon-grpc-api,datasophon-ui-v2,datasophon-api \
  -Dskip.installnodenpm -Dskip.npm -DskipTests=false \
  -Dspotless.ratchetFrom= '-DspotlessFiles=.*(OfflineServiceMetadata(Test)?|PhysicalDdlChecks)\.java' \
  -Dmaven.gitcommitid.nativegit=true -DfailIfNoTests=false -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=OfflineServiceMetadataTest,DdlMetaServiceImplTest test dependency:copy-dependencies \
  -DincludeArtifactIds=fastjson2,jackson-annotations,jakarta.validation-api -DoutputDirectory=target/metadata-libs

metadata_cp='datasophon-api/target/classes:datasophon-common/target/classes:datasophon-api/target/metadata-libs/*'
metadata_cli=com.datasophon.api.service.ddl.OfflineServiceMetadata
physical=package/raw/meta/datacluster-physical
java -cp "$metadata_cp" "$metadata_cli" report datacluster "$physical" > datasophon-api/target/metadata-report.json
java -cp "$metadata_cp" "$metadata_cli" strict datacluster "$physical" > datasophon-api/target/metadata-strict.json
```

`report` 与 `strict` 向标准输出写相同的 JSON 数组。前者在扫描结束时返回 0，后者遇到至少一处 `ERROR` 返回 1。参数错误（包括空白目录参数）、目录无法读取或没有 DDL 时，两种模式都返回 2，并向标准错误写入原因。只扫描已有的 DDL，核对发布清单时还需对照 Git 路径，以发现整包缺失。

## 如何看报告

[OfflineServiceMetadata.scan](../datasophon-api/src/main/java/com/datasophon/api/service/ddl/OfflineServiceMetadata.java) 的每条记录以 `framework`、`file`、`service`、`version` 联合标识。无效 JSON 使用路径回填服务名和可知的版本。字段下标从 0 开始。例如某个版本缺少自定义模板时会出现以下记录。

```json
{
  "framework": "datacluster",
  "file": "A/2/service_ddl.json",
  "service": "A",
  "version": "2",
  "findings": [
    {"severity":"ERROR","field":"configWriter.generators[0].templateName","rule":"MISSING_TEMPLATE"}
  ],
  "runtimeVariables": ["A.Server.__host__", "ROOT.Port"]
}
```

- `ERROR` 指静态定义错误。检查必要字段、参数类型与值形状、角色端口参数、角色主机引用、可确定的依赖环、自定义模板路径和显式状态探测。角色引用沿用 `${服务名.角色名.__host__}` 和 `${服务名.角色名.__hostIp__}`。同服务引用只看当前版本。探测要求有效程序、参数列表和正整数超时，Worker 只将退出码 0 视为成功，`statusRunner` 中自定义的 `exitCode` 映射不受支持。
- `WARNING` 单列加载器忽略的 `includeParams` 参数和客户端空探测程序。核对配置生成结果后再决定是否清理。
- `UNVERIFIED` 包含目录外依赖、无法确定目标版本的引用、依赖 Worker 的通用模板和动态模板。多版本依赖边缺乏选版证据时不用于推断依赖环。自定义模板默认需要随当前服务版本交付，若依赖外部模板需单独复核。
- `runtimeVariables` 列出 DDL 中的占位符名称，不包含实际配置值。它们需要在部署时再核验。退出码 0 仍可能有待验证项。

报告按使用 `/` 的相对路径排序。每份定义内相同的发现只保留一次，按字段、规则、严重度排序，仍列出所有不同的变量名。同一框架内，若 `A/service_ddl.json` 和 `A/1/service_ddl.json` 都声明服务 A 的版本 1，两份定义各自报告 `DUPLICATE_SERVICE_VERSION`。其他版本可并存。

省略 `statusRunner` 时不检查探测。显式声明时必须是 JSON 对象，数组、`null` 和字符串化的 JSON 都报告 `STATUS_RUNNER`，其他服务继续扫描。`program` 应为字符串，客户端缺少或留空时保留警告。`args` 必须是字符串数组，允许空数组。退出码映射键忽略大小写、下划线和连字符，例如 `successExitCode`、`success_exit_code` 和 `exit-code` 都会报错，`exitCodeDescription` 不会。

[OfflineServiceMetadataTest](../datasophon-api/src/test/java/com/datasophon/api/service/ddl/OfflineServiceMetadataTest.java) 在临时目录生成独立正反样例，覆盖模板缺失、错误类型、悬空角色、非法探测、重复版本、真实环、选版不确定的依赖和 CLI 输出及退出码。

## 兼容性基线

对两份 Git 快照分别用 `git archive <提交> package/raw/meta/datacluster-physical` 导出到空目录。将上面的 `physical` 指向各导出目录中的物理服务根，按两种模式各运行两遍，同一快照的四份报告逐字节一致。

| 快照 | 服务定义数 | 错误 | 警告 | 待验证 | 不重复的运行期变量名 |
| --- | ---: | ---: | ---: | ---: | ---: |
| main `0350419c` | 20 | 0 | 8 | 19 | 62 |
| #54 `6608efbe` | 21 | 0 | 8 | 19 | 62 |

#54 的 DS 从 3.4.1 更新为 3.4.3，OTELCOLLECTOR 保留 0.156.0 并新增 0.157.0，两者改用版本目录。其余 18 份报告一致。两组都发现 DATART、HDFS、KYUUBI 各有 1、2、4 个未声明参数引用，FlinkClient 未设置探测程序。18 处模板依赖 Worker，JUICEFS 引用的 MINIO 不在目录内。此基线仅覆盖离线检查，未改变服务包或在线导入行为。
