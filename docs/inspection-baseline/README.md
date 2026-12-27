# 通用巡检与命令排队基线（AO-01）

本地隔离复测使用 JDK 21.0.7、Maven Wrapper 3.8.4 和 Python 3，采样机为 macOS arm64、8 个逻辑 CPU、16 GiB 内存。生产代码、配置及数据库不受影响。样本反映单机合成负载，其他构建进程可引入噪声，不能直接外推集群容量。

## 复测

在仓库根目录执行，使用包含这三份测试源文件的干净副本。API 测试会创建一个只监听 127.0.0.1 随机端口的假 Worker 和一个通过标准流应答的 Echo 角色。两者均为独立 JVM，最大堆各 128 MiB。测试结束后关闭进程。无需部署服务、远程执行命令或向现有 Worker 注入故障。

~~~bash
./mvnw -pl datasophon-api -am \
  -DskipTests=false -DfailIfNoTests=false \
  -Dsurefire.failIfNoSpecifiedTests=false -Dtest=InspectionBaselineTest,WorkerCommandClientTest test
./mvnw -pl datasophon-worker -am -Dtest=WorkerCommandGrpcServiceTest \
  -DskipTests=false -DfailIfNoTests=false -Dsurefire.failIfNoSpecifiedTests=false test
python3 docs/inspection-baseline/compare.py datasophon-api/target/inspection-baseline/samples.csv \
  --baseline docs/inspection-baseline/samples.csv
~~~

若使用 linked worktree，两个旧 Maven 插件可能无法读取 Git 元数据。可切换到普通本地 clone，或在 API 命令追加 `-Dmaven.gitcommitid.nativegit=true -Dspotless.ratchetFrom= '-DspotlessFiles=.*Inspection(BaselineTest|Load|Worker)\.java'`。检查本轮各目标类的 Surefire XML，确认用例执行且无失败或跳过后再使用 CSV。重跑会覆盖模块 target 下的结果，先归档需要的样本。

## 巡检与重放

[InspectionBaselineTest](../../datasophon-api/src/test/java/com/datasophon/api/grpc/InspectionBaselineTest.java) 调用实际通用巡检入口和 WorkerCommandClient。在服务层用 mock 捕获角色更新及告警保存参数，不连数据库。每例使用同一进程和独立的初始角色记录，正常样例由 STOP 开始以验证恢复，其他样例由 RUNNING 开始。探测程序 `probe/status` 仅为标记。假 Worker 用独立 PID 判断存活，父进程另外检查 Echo 就绪应答。操作号仅供测试关联。

|   操作号    |             注入与实际证据             |      观察到的写入       |
|----------|---------------------------------|-------------------|
| 01、06、07 | 正常、移除注入后、负载结束后，进程均可应答           | RUNNING，无新告警      |
| 02       | 未注册，未到达 Worker                  | STOP，Echo Survive |
| 03       | 收到请求后、执行前返回 DEADLINE_EXCEEDED   | STOP，Echo Survive |
| 04       | 进程存活，命令明确返回业务失败                 | STOP，Echo Survive |
| 05       | 执行并记录副作用后返回 UNAVAILABLE，未交付业务回复 | STOP，Echo Survive |
| 08       | 关闭 Echo 输入并等待进程退出，确认真实停止        | STOP，Echo Survive |

[observations.csv](observations.csv) 显示 02–05 的进程仍存活且可应答。通信异常或业务失败本身不足以证明已停止。测试只把正常和明确停机的角色状态写入作为断言，保留错误写入供后续对照。超时和丢回复通过服务端 gRPC 状态注入，未等满真实 30 秒，也没有模拟 TCP 丢包。

[events.csv](events.csv) 按操作号保留到达、执行、副作用与业务回包事件。05 首次只有一次副作用，在测试主动按同一编号再次提交后共两次，未观察到自动重试。追加记录模拟不可撤回的副作用，不能据此声称真实部署命令已重复执行。

## 两条调用链与影响范围

- `0350419c` 的 MasterScheduledService 通过默认策略或无策略分支调用 CheckUtils.handlerServiceRoleStatusRunnerCheck。它从 ServiceRoleMap 取定义并调用 executeCmd，限时 30 秒。ServiceAlertUtils 负责写角色、服务与告警，失败时服务写 EXISTS_EXCEPTION。
- `6608efbe` 的 MasterScheduledService 过滤活动升级及其共享映射，通用检查交给 ServiceRoleStatusCheckService.checkStatusRunner。它按实例解析版本，在调用前和写入前检查升级所有权，并同步角色状态码。测试只在无升级的通用路径比较两分支，升级并发由原有 MasterScheduledServiceUpgradeGuardTest 覆盖。当前测试直接调用 ServiceRoleStatusCheckService.checkStatusRunner，保留真实的 WorkerCommandClient，并通过模拟的实例查询和定义解析器提供 Echo 的探测命令。
- 两分支的自定义分支需分别验证。NameNode 和 RM 用 executeCmdLine 更新主备 WebUI，FE、BE、FEObserver 依据进程信息处理告警，Flink 的自定义检查为空。角色状态码读端包括 UI v2 的 ServiceInstance/Instance、Topology/topologyData、HostManage/components/RoleListModal。

|                                                 main 上的直接调用方                                                 |              操作与客户端时限              |       需要区分的影响        |
|--------------------------------------------------------------------------------------------------------------|------------------------------------|----------------------|
| HostCheckService、PhysicalClusterInitializationServiceImpl                                                    | ping 默认 30 秒，初始化状态探测另有 3 秒         | 主机健康与初始化判定           |
| ClusterServiceCommandHostCommandServiceImpl、ClusterServiceRoleInstanceServiceImpl、PhysicalProductServiceImpl | getLog 30 秒                        | 只读日志失败               |
| CheckUtils、NameNodeHandlerStrategy、RMHandlerStrategy                                                         | 通用巡检 30 秒，HA 命令行 90 秒              | 角色停止告警与主备显示          |
| ClusterNodeLabelServiceImpl、ClusterYarnQueueServiceImpl、HadoopUtils、WorkerFanOutUtils                        | executeCmd 默认 90 秒                 | 标签及队列变更、刷新节点名单       |
| GrpcWorkerCallAdapter                                                                                        | 命令 90 秒，安装、配置、启停、状态、用户组和文件操作 180 秒 | 包含有副作用操作，需按动作区分是否可重放 |

这些入口没有统一的业务重试或通用执行回执。RepoDAG 记录 dagId、节点、状态、起止时间与执行结果。#54 的 ServiceUpgradeAttemptStore 可按 upgradeId 或 commandId 查升级尝试，但两种记录都不能单独证明通用 Worker 已执行某次操作。

## AO-01 归档负载与复测边界

[InspectionLoad](../../datasophon-api/src/test/java/com/datasophon/api/grpc/InspectionLoad.java) 在 AO-01 归档版本中复用 MasterAsyncConfig.masterExecutor（核心 10、上限 50、队列 200）。一轮先提交 40 个逻辑主机各一个巡检任务（Java Random 种子 57），随即提交主机 10–29 各一个运维任务。逻辑主机共用一个回环 gRPC 通道。正常耗时注入 5 ms，慢组主机 0–9 注入 100 ms，RPC 时限 30 秒。预热一轮，随后交错执行正常和慢组各三轮，每轮等待上限 35 秒。

[samples.csv](samples.csv) 每行一个请求。queue_us 从提交前计至任务方法开始。round_us 包含整轮 60 个请求。queue_peak 是提交后采样的队列最大值，worker_heap_bytes 取假 Worker 应答时的已用堆，均可能低于瞬时峰值。拒绝、未完成、失败或缺少样本的轮次不得纳入结论。比较脚本核对任务集合、顺序、慢主机、计数和时长，健康运维 P95 为 20 条运维请求从小到大的第 19 条。

归档 `0350419c` 的独立 worktree 复跑结果。每轮 60 个样本，拒绝和未完成均为 0。

| 组别  |   健康运维 P95（μs，按轮）    | 中位数（μs） | 最大值（μs） |
|-----|----------------------|--------:|--------:|
| 正常  | 60727、71766、64885    |   64885 |   71766 |
| 慢节点 | 156904、150212、158566 |  156904 |  158566 |

另外两份独立副本的角色观察及事件记录与归档逐字节一致。两份副本并行构建期间，main 的正常与慢组 P95 中位数为 213107 和 291544 μs，#54 为 228502 和 250054 μs。机器负载变化显著，不能将差异解释为分支带来的性能变化。

AO-09 在同等负载下比较同一次运行内慢组与正常组 P95 中位数之差（归档基线 92019 μs）是否缩小，脚本输出 `slow_minus_normal_delta_us`，负值表示慢节点对健康运维的拖累减少。绝对中位数随机器负载整体漂移，同一代码复跑可偏差 20 ms 以上，不单独用于判断。脚本只输出对照，性能门槛应在稳定隔离环境中复核。AO-10 可复用相同请求顺序及计数。实际部署 DAG、生产 Worker 策略及多机网络未接入该负载，数据库查询量、真实 Worker 内存和现场慢节点表现仍待实测。

## AO-09 隔离后复测

复测命令不变。当前 `InspectionLoad` 通过 Spring 装配两个生产线程池，40 个巡检请求按原种子和顺序提交给 `InspectionDispatcher`，20 个运维请求仍提交给 `masterExecutor`。两类请求继续共用同一回环 gRPC 通道。每个回复都核对操作号和成功状态，巡检未启动、异常、缺样或拒绝都会使该轮失败。

`queue_peak` 记录每次提交后两个队列长度之和的最大采样值。`inspection_peak`、`master_peak` 分别记录巡检和业务队列峰值，两者可能出现在不同采样点。分位数按升序取第 ⌈p × n⌉ 项，健康运维 P50、P95 分别取第 10、19 项。

[隔离后单机回环样本](ao-09-samples.csv) 使用 JDK 21.0.7、默认池参数和独立 Worker 进程。六轮共完成 240 个巡检和 120 个运维请求，拒绝、未完成均为 0。正常组和慢节点组运维 P95 中位数分别为 14,482 和 12,943 μs。组间差 −1,539 μs 接近零，不能据此推断慢节点能加速运维。可直接核对归档。

~~~bash
python3 docs/inspection-baseline/compare.py docs/inspection-baseline/ao-09-samples.csv \
  --baseline docs/inspection-baseline/samples.csv
~~~

### 运行配置与回退

- 在 `datasophon.inspection` 下配置 `core-size`、`max-size`、`queue-capacity`，默认分别为 10、20、200。核心线程数、队列容量须为正数，最大线程数不得低于核心线程数。业务池仍为 10、50、200。
- 每个 Master 对每个主机名最多保留一批排队或执行中的巡检。同批角色串行检查。角色和主机从本轮开始分别有 30 秒和 60 秒的启动窗口。跳过、拒绝的任务本身不写状态和告警。已准入的自定义策略仍能根据独立查询结果更新同轮非升级兄弟角色。
- 查看 `InspectionDispatcher.counts()` 或 `MasterScheduledService` 的 DEBUG 快照。排空后，提交的检查数等于已开始、在途跳过、过期跳过、拒绝和启动前取消之和。执行异常计入已开始。计数在进程重启后清零。

回退时先停止扩量，停止新增巡检并确认排空，再恢复原配置或移除覆盖项并重启。关闭等待上限为 60 秒，超时仍需核查在途 RPC。移除覆盖项后仍使用独立池，回到共享池需要回退版本。
