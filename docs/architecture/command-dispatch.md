# 单角色配置命令与回执契约（AO-06、AO-07）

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

只有 `ConfigureServiceRole` 使用上述三个可选字段。全部缺省时沿用原流程。部分缺失、ID 不是小写标准 UUID、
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

`datasophon.command.recovery.enabled` 默认 `false`，设为 `true` 也只告警，不会开启自动对账或重放。
回退前暂停重发并核查未确认命令，保留两张表和整个回执目录。旧 Worker 无法按逻辑 ID 去重。
目录丢失、更换路径或主机迁移后，`NOT_FOUND` 无法证明历史上未执行，重发前需核查实际配置。

迁移器按最高成功版本向后推进，发布包含多个版本时须按版本顺序提供迁移脚本。
