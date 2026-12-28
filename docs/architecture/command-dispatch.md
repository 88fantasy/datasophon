# 单角色命令与回执契约（AO-06、AO-07、AO-08、AO-14）

## 关联键

| 来源 | 持久化关联 | 重发规则 |
| --- | --- | --- |
| `RepoDAG` 服务节点 | 节点中的 `ServiceNode.commandId` 关联主机子任务 `ClusterServiceCommandHostCommandEntity.commandId`。子任务的 `hostCommandId` 经 `ServiceRoleInfo` 传入 | 每个子任务和 `CONFIGURE_SERVICE_ROLE` 组合唯一。普通重复进入不会派发 |
| 无主机子任务的单角色直调 | `host_command_id` 为空，每次新操作生成独立 UUID | 同一主机、角色、配置摘要也可发起新操作 |
| 显式重发 | `WorkerCallAdapter.resendServiceRoleConfiguration` 接收原逻辑 ID 和最新尝试 ID | 锁定原命令，核对集群、服务实例、服务、角色、主机、主机子任务、升级归属及摘要。保留逻辑 ID，新增尝试 UUID，旧尝试不变 |
| 升级或受保护的初装 | `DsCommandDispatchContext` 中的 `upgradeId`、`commandId` 分别关联 `upgrade_id`、`owner_command_id` | 保留原有执行锁、命令围栏和 Worker 归属校验。升级配置重发要求当前 DAG 所有者。只有 `ServiceUpgradeAttemptStore` 负责升级终态 |

`t_ddh_logical_command` 保存目标和最新尝试。`t_ddh_command_attempt` 按 `command_id` 关联历史。
查某次尝试时同时指定两个 ID，历史尝试的状态读取 `a.status`。

```sql
SELECT c.command_id, a.attempt_id, c.host_command_id, c.service_instance_id,
       c.service_role_name, c.hostname, c.payload_digest, a.status, a.update_time
FROM t_ddh_logical_command c JOIN t_ddh_command_attempt a ON c.command_id = a.command_id
WHERE c.command_id = ? AND a.attempt_id = ?
```

## 派发状态

每步数据库写入都使用独立事务。领取以两表的状态和当前尝试 ID 为条件，收到提交确认且事务正常返回后才能发 RPC。

| 迁移 | 条件及含义 |
| --- | --- |
| 新建 → `PENDING` | 同时写入逻辑命令和第一次尝试。准备未提交时禁止发送 |
| `PENDING` → `DISPATCHING` | 仅条件更新成功的领取者可继续。领取回滚或竞争失败时发送 0 次 |
| `DISPATCHING` → `NOT_SENT` | 未注册或本地客户端初始化失败 |
| `DISPATCHING` → `REJECTED` | Worker 显式拒绝接单 |
| `DISPATCHING` → `SUCCEEDED` / `FAILED` | Worker 明确返回成功或失败。旧端失败不能证明没有副作用 |
| `DISPATCHING` → `UNKNOWN` | 进入 RPC 后发生传输异常，执行结果未知 |
| 上述五种结果 → 新尝试 `PENDING` | 仅允许显式重发。原尝试始终保留原结果 |

领取提交后进程退出或结果写入未提交时，两表保留 `DISPATCHING`。此时无法区分未发送和已执行未回包。
`PENDING`、`DISPATCHING` 均不允许通过重发入口另建尝试。人工决定重发 `UNKNOWN` 前需核对实际效果，旧 Worker 可能重复执行。

## 消息样例与摘要

[可解码样例](../../datasophon-api/src/test/resources/command-receipt-samples.json) 中每个值都是单条 protobuf 消息的标准 Base64。
`legacy` 和 `identified` 按 `ServiceRoleRequest` 解码。两者字段 1–4 相同，新消息增加
`logical_command_id = 5`、`attempt_id = 6`、`payload_digest = 7`。未携带这些字段的旧请求仍走原配置流程。

摘要输入为一次冻结的请求快照。将 `json_payload` 和 `config_map_json` 分别解析后组成二元素数组。
文件按 `generators.filename` 排序，文件内配置项按 `name`、`key` 稳定排序，对象键递归排序。
同键项保留相对次序，值内部的数组保持原顺序。对紧凑 UTF-8 JSON 计算 SHA-256，输出小写十六进制。
样例摘要为 `554c8940ab743bee3a75740b56915f1eba900ffc3cc45c704b703f64ecacb78a`。
值变更会影响摘要。原始配置仅随 RPC 传输，命令表不存原文，摘要不承担身份认证。

`query` 按 `CommandReceiptRequest` 解码，字段 1–3 依次为逻辑 ID、尝试 ID、摘要。
`replies` 下的值按 `CommandReceiptReply` 解码，字段 1 为状态，字段 2 为可选的 `succeeded`。

| 状态 | 含义 |
| --- | --- |
| `UNCONFIRMED = 0` | 未确认。默认消息编码为零字节，对应空字符串 |
| `NOT_FOUND = 1` | 查询端没有记录 |
| `RUNNING = 2` | 已接单，仍在执行 |
| `COMPLETED = 3` | 已结束。需单独检查 `hasSucceeded()` 和 `getSucceeded()` |
| `UNSUPPORTED = 4` | 暂无回执能力。旧 Worker 的 `UNIMPLEMENTED` 也映射到此值 |

## Worker 单机回执（AO-07）

`ConfigureServiceRole` 与下文 AO-14 试点安装使用上述三个可选字段。全部缺省时沿用原流程。部分缺失、ID 不是小写标准 UUID、
外层服务或角色与命令不一致、摘要格式或重算值不符时拒绝接单。Master 与 Worker 使用相同的摘要算法。
节点归属、升级命令登记、撤销和恢复授权检查仍在回执处理之前生效。回执不授予执行权，也不证明外部进程已退出。

| 同一逻辑 ID 的本地证据 | 配置请求 | 只读查询 |
| --- | --- | --- |
| 无登记、无详情 | 原子创建锁文件，持锁写入并同步 `RUNNING` 后才执行配置 | `NOT_FOUND` |
| 正在登记，或正在发布结果 | 返回等待状态，不启动第二次配置 | 证据不全时为 `UNCONFIRMED` |
| 匹配的执行中记录仍持锁 | 返回执行中 | `RUNNING` |
| 已完成 | 返回原成功或失败结果。显式重发先保存新尝试 ID，保留旧 ID 和原完成时间 | `COMPLETED` 及显式的 `succeeded` |
| 目标或摘要冲突 | `REJECTED`，原记录不变 | 摘要不符或尝试 ID 未登记时为 `UNCONFIRMED` |
| 残留执行记录已失锁、详情损坏或仅剩锁文件 | 不再执行，待核查 | `UNCONFIRMED` |

配置 RPC 通过 `ExecResultPb` 返回。终态只使用布尔结果和固定文本，等待、执行中和待核查都设置
`EXECUTION_UNKNOWN`，Master 记为 `UNKNOWN`。查询 RPC 只携带两个 ID 和摘要，目标通过原请求摘要绑定。
未登记的新尝试不能直接读取历史结果。AO-06 Worker 仍返回 `UNSUPPORTED`。

### 存储和回退

Worker 的 `datasophon.worker.configuration.receipts.directory` 默认为 `<install.path>/.configuration-receipts`。
使用父目录已存在的持久本地路径，目录权限为 `0700`，文件为 `0600`，文件系统须支持 POSIX 锁、原子重命名和目录同步。
同一主机的 Worker 重启和进程交接须使用同一目录。该目录独立于升级日志，不跨主机复制。

- `<逻辑 ID>.lock` 用独占创建登记，执行期间持有文件锁。进程退出释放锁，文件保留作为防重放标记。
- `<逻辑 ID>.json` 保存目标、尝试 ID、摘要、时间、状态、布尔结果和校验和。每次发布先同步同目录临时文件，
  再原子重命名并同步目录。终态发布失败时不回复成功。
- `datasophon.worker.configuration.receipts.retention-days` 默认 14 天。带身份的配置请求触发清理，每个 Worker
  实例每小时至多扫描一次，只在持锁复核后删除已过期的完整终态详情。未终结或损坏的记录保留待核查。

## Master 重启核查（AO-08，迁移 2.3.6）

新建的普通物理服务 DAG 经 `RepoDAG.init` 校验拓扑后，由 `CommandDagRunner` 统一执行和恢复。
K8s、升级、由服务级生命周期策略接管的节点及含这些节点的混合图沿用原流程。升级终态只由
`ServiceUpgradeAttemptStore` 管理。旧图和无步骤计划的直调命令没有足够证据，不从历史回执推断整图完成。
已登记的图禁止通过重新运行重置执行记录。确认失败或取消后，需要重新操作时应创建新任务。

| 持久化对象 | 写入时机与边界 |
| --- | --- |
| `t_ddh_command_node` | 按节点 ID 唯一。登记全部节点和步骤后，由 `WAITING` 进入 `READY`。以当前版本和运行中的 DAG 条件领取一次，转为 `RUNNING`，记录本次 Master 进程 ID |
| `t_ddh_command_step` | 预留所有角色的 `ROLE_RESULT` 和安装后的 `POST_INSTALL`。选定配置组和配置记录后保存 ID。按实际处理链在发 RPC 前记录安装、停止、配置、启动和检查步骤。配置步骤与 AO-06 命令在同一事务绑定逻辑 ID、尝试 ID、摘要 |
| `REVIEW` | 待核查。保留原因码和最近证据时间，DAG 和已领取的节点仍为 `RUNNING`，未领取的后继为 `PENDING`。原有五态枚举保持不变 |
| `SUCCESS` | 步骤总数匹配且全部成功，配置命令仍与当前尝试和目标一致。在锁定 DAG 的同一事务写入节点成功，并将所有前驱均成功的后继转为 `READY`。领取前再次崩溃可继续领取，领取后崩溃只核查，不重复执行 |
| `FAILED` / `CANCEL` | 明确失败使 DAG 失败并取消剩余节点。取消或终态阻止晚到回执修改状态和推进后继 |

只在独立事务提交后派发，查询 Worker 时不持有数据库锁。先检查集群、主机、服务、角色、子任务、当前尝试和摘要，
收到回复后加锁复查版本与身份。仅对 `DISPATCHING` / `UNKNOWN` 询问 Worker。
`COMPLETED(true)` 只确认配置步骤。`COMPLETED(false)` 确认配置失败。
查无回执、执行中、旧 Worker、不确定、超时、身份不符或回执字段冲突均保持待核查。
即便配置成功，安装、启停、状态检查、角色收尾或后置动作有任何未确认项，也不能释放后继。
缺少配置组或必要的本机参数时挂起。核查不重新发送配置，不自动重放已领取的节点。

### 开关、权限与回退

`datasophon.command.recovery.enabled` 默认 `false`。步骤登记、只读查询与配置人工核查始终可用。开启后每 5 秒
扫描最多 128 个待核查或待领取节点。单 Master 按主机限制为一次只查一个，结束后至少间隔 1 秒，RPC 截止时间为 5 秒。
使用独立的 4 线程、64 队列执行器。预热记录只表示数据库中存在主机，心跳触发实际重新注册后才允许查询。
重注册不重复触发首次上线的配置和启动逻辑。

管理接口 `/v2/cluster/{clusterId}/dag/{dagId}/reconciliation` 使用 `ClusterManagerGuard` 和数据库中的 DAG 归属。
GET 只返回待核查节点 ID、固定原因码和证据时间。POST 在可写集群提交异步核查，沿用相同的限速与条件更新。
人工提交成功只代表已受理。命令列表和拓扑图展示脱敏摘要，查看任务不会确认成功。

回退时先关闭自动核查，清点 `READY`、`RUNNING` 和 `REVIEW` 节点及对应尝试，等待在途调用结束。
保留 2.3.5、2.3.6 的表和 Worker 回执目录，使用当前版本只读查询或人工核查。
旧 Worker 无法按逻辑 ID 去重。
目录丢失、更换路径或主机迁移后，`NOT_FOUND` 无法证明历史上未执行，重发前需核查实际配置。

迁移器按最高成功版本向后推进，发布包含多个版本时须按版本顺序提供迁移脚本。

## 普通物理安装核查（AO-14）

试点为单主机子任务的 [OTELCOLLECTOR 0.157.0](../../package/raw/meta/datacluster-physical/OTELCOLLECTOR/0.157.0/service_ddl.json)
普通新装，角色 `OtelCollector`，x86_64 通用安装器。角色唯一的 `POST_INSTALL` 是下载 `control.sh`，在 Worker 的
`INSTALL` 内执行。Master 的 `POST_INSTALL` 保留为独立完成条件，试点没有服务级钩子。专有安装器、多角色节点、
含服务级钩子的节点和升级均不纳入本次自动核查。DS 及受保护初装继续使用升级授权与 `InspectServiceInstall`。

`INSTALL_SERVICE_ROLE` 复用 2.3.5 的主机子任务与操作唯一键和 2.3.6 的步骤表。安装逻辑 ID 仅允许原尝试，
没有重发入口。请求摘要绑定集群、服务实例、主机、角色、包名、版本目录、目标 SHA-256、钩子及配置快照。
独立的 `InspectRoleInstall` 只接收安装身份和可选配置身份，每项包含逻辑 ID、尝试 ID 和请求摘要。
Master 通过 `WorkerCallAdapter` 核查，5 秒截止。普通安装 180 秒，升级安装沿用 900 秒和既有执行锁。

| 核查对象 | 放行条件 | 异常示例 |
| --- | --- | --- |
| 身份、回执和归属 | 当前命令和尝试匹配，Worker 原样返回身份并明确完成成功，无升级归属或活动升级 | `EVIDENCE_CONFLICT`、`INSTALL_OWNERSHIP_CONFLICT` |
| 包和安装目录 | 安装时隔离副本 SHA-256 与固定目标一致。当前版本目录是真实目录，可执行文件与包内 `otelcol-contrib` 的 SHA-256 一致 | `INSTALL_DIGEST_MISMATCH`、`INSTALL_INCOMPLETE` |
| 当前链接与角色后置 | `otelcollector` 指向 `otelcol-contrib_0.157.0`，后置成功且 `control.sh` 可执行并符合元数据 MD5 | `INSTALL_LINK_MISMATCH`、`POST_INSTALL_FAILED` |
| 配置 | 组、配置记录和快照未变。配置完成后另验关联安装 ID 的配置回执及 `config/otelcol.yaml`、`config/otelcol.env` 当前内容摘要 | `INSTALL_CONFIG_CHANGED`、`CONFIG_MISSING` |
| 能力与完整性 | 安装凭据、必要字段和各步骤齐全，安装结果与回执一致 | 旧端 `UNIMPLEMENTED` → `UNSUPPORTED`，证据不足 → `UNCONFIRMED` 或 `STEP_UNCONFIRMED` |

正常回包也要核验。安装丢响应时先只读检查，再在 DAG 锁内按节点版本复查身份与配置。
仅当 `INSTALL` 仍在执行、`ROLE_RESULT` 和服务级 `POST_INSTALL` 仍在等待且无配置命令时，
在同一事务确认安装并领取余下步骤。提交后首次执行配置、启动、检查和收尾。领取后再中断不重放。
六步均成功方可释放后继，证据冲突或不足保留 `REVIEW`。核查不会下载包、重装、修复软链或重跑角色钩子。

先更新 Worker，再更新 Master。保留 Worker 的 `<install.path>/.install-receipts` 和配置回执目录。
前者存放防重标记、回执、包与文件摘要及配置关联摘要，不保存配置原文，当前不自动清理。配置回执过期后证据可能不足。
`datasophon.command.recovery.install.enabled` 默认 `false`，控制安装的人工及定时恢复。自动扫描还需开启
`datasophon.command.recovery.enabled`。回退时关闭安装开关并重启 Master，核对在途命令。
关闭期间保留正常派发、实时校验及证据，独立的配置核查仍可用，安装恢复停在 `INSTALL_RECOVERY_DISABLED`。
