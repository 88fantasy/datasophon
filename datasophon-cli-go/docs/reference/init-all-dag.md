# DAG 步骤参考表

本页列出三套执行序列的完整步骤。数据来源：`internal/plan/registry.go`（initALL）、`internal/plan/registry_node.go`（initNode 配置模式）、`internal/cli/create/initializer.go`（手动模式硬编码）。

> `initSingleNode` 17 步 DAG 已随 `addNodes` 批量模式一并移除，新增节点统一通过 `create node` 完成。

## initALL — 37 步（全量集群初始化）

由 `create cluster`（默认执行）或 `create cluster apply` 触发，通过 plan 引擎持久化，支持断点续跑。

旧版 36 步计划不含 `init-jdk17`，直接执行 `apply` 不会补入该步骤。新建集群请用新版 `create cluster plan` 生成计划。已部分执行的集群可按需在缺少 JDK 17 的节点上运行 [`init jdk17`](../commands/init/packages/jdk17.md)，保留原有进度。

步骤的执行有两个维度的过滤：

- **Scope（集群类型）**：由 `--type` / `cluster-sample.yml global.cluster-type` 字段控制，优先过滤。`hadoop`：仅执行 `both`/`hadoop-only` 步骤；`kubernetes`：仅执行 `both`/`k8s-only` 步骤。
- **Condition（模块开关）**：通过配置文件对应的顶层组件字段控制，Scope 通过后再判断。

| 序号 |          Step ID           |          步骤名           |      Scope      |     节点范围      |             触发条件（Condition）             |                           对应命令页                            |
|----|----------------------------|------------------------|-----------------|---------------|-----------------------------------------|------------------------------------------------------------|
| 1  | `init-bin-package`         | 分发资源包                  | both            | 全节点           | 无（必执行）                                  | [bin_packages](../commands/init/packages/bin_packages.md)  |
| 2  | `init-bash`                | shell bash 设置          | both            | 全节点           | 无                                       | [bash](../commands/init/system/bash.md)                    |
| 3  | `init-tar`                 | 安装 tar                 | both            | 全节点           | 无                                       | [tar](../commands/init/packages/tar.md)                    |
| 4  | `init-rustfs`              | 安装 RustFS              | both            | RustFS 节点     | `rustfs.enable`                         | [create rustfs](../commands/create/rustfs.md)              |
| 5  | `init-base-otel-collector` | 安装基础采集 Collector       | both            | Collector 节点  | `baseOtelCollector.enable`              | —                                                          |
| 6  | `init-registry`            | 安装 Nexus Registry      | both            | Registry 节点   | `registry.enable`                       | [create registry](../commands/create/registry.md)          |
| 7  | `init-docker-for-registry` | 安装 Docker（Registry 阶段） | **k8s-only**    | K8s 节点        | `registry.enable && kubernetes.enable`  | [docker](../commands/init/k8s/docker.md)                   |
| 8  | `init-registry-upload`     | 上传安装包到 Nexus           | both            | 本机（执行节点）      | `registry.enable`                       | [upload registry](../commands/upload/registry.md)          |
| 9  | `init-jdk8`                | 安装 JDK 8               | both            | 全节点           | 无                                       | [jdk8](../commands/init/packages/jdk8.md)                  |
| 10 | `init-jdk17`               | 安装 JDK 17              | both            | 全节点           | 无                                       | [jdk17](../commands/init/packages/jdk17.md)                |
| 11 | `init-jdk21`               | 安装 JDK 21              | both            | 全节点           | 无                                       | [jdk21](../commands/init/packages/jdk21.md)                |
| 12 | `init-hadoopuser`          | 创建 hadoop 用户和组         | **hadoop-only** | 全节点           | 无                                       | [hadoop_user](../commands/init/system/osuser.md)           |
| 13 | `init-firewall`            | 关闭防火墙                  | both            | 全节点           | 无                                       | [firewall](../commands/init/system/firewall.md)            |
| 14 | `init-selinux`             | 关闭 SELinux             | both            | 全节点           | 无                                       | [selinux](../commands/init/system/selinux.md)              |
| 15 | `init-swap`                | 关闭 Swap                | both            | 全节点           | 无                                       | [swap](../commands/init/system/swap.md)                    |
| 16 | `init-offline-server`      | yum/apt 离线源服务          | both            | 离线源节点         | `yumServer.enable`                      | [create yum-server](../commands/create/yum-server.md)      |
| 17 | `init-offline-nodes`       | yum/apt 离线源节点配置        | both            | 全节点           | `yumServer.enable \|\| registry.enable` | [offlineSlave](../commands/init/repo/offlineslave.md)      |
| 18 | `init-library`             | 初始化依赖库                 | both            | 全节点           | 无                                       | [library](../commands/init/system/library.md)              |
| 19 | `init-os-safe-conf`        | 安全配置                   | both            | 全节点           | 无                                       | [osSafeConf](../commands/init/system/ossafeconf.md)        |
| 20 | `init-system-conf`         | 优化系统配置                 | both            | 全节点           | 无                                       | [system-conf](../commands/init/system/system-conf.md)      |
| 21 | `init-hostname`            | 配置 hostname            | both            | 全节点           | 无                                       | [hostname](../commands/init/network/hostname.md)           |
| 22 | `init-all-host`            | 配置 /etc/hosts          | both            | 全节点           | 无                                       | [allHost](../commands/init/network/allhost.md)             |
| 23 | `init-nmap`                | 安装 nmap                | both            | nmap 节点       | `nmapServer.enable`                     | [create nmap-server](../commands/create/nmap-server.md)    |
| 24 | `init-ntp-server`          | 配置 NTP Server          | both            | NTP Server 节点 | `ntpServer.enable`                      | [create ntp-server](../commands/create/ntp-server.md)      |
| 25 | `init-ntp-slave`           | 配置 NTP Slave           | both            | 全节点           | `ntpServer.enable`                      | [ntpslave](../commands/init/network/ntpslave.md)           |
| 26 | `init-mysql`               | 安装 MySQL               | both            | MySQL 节点      | `mysql.enable`                          | [create mysql](../commands/create/mysql.md)                |
| 27 | `init-mysql-app-db`        | 初始化 MySQL 数据库和账号       | both            | MySQL 节点      | `mysql.enable`                          | [mysql_app_db](../commands/init/db/mysql_app_db.md)        |
| 28 | `init-mysqld-exporter`     | 安装 mysqld_exporter     | both            | MySQL 节点      | Collector、MySQL、exporter 均启用         | —                                                          |
| 29 | `k8s-base-services`        | 安装 K8s 集群（sealos）      | **k8s-only**    | K8s 节点        | `kubernetes.enable`                     | [k8sBaseServices](../commands/init/k8s/k8sbaseservices.md) |
| 30 | `k8s-kuboard`              | 安装 Kuboard             | **k8s-only**    | K8s Master    | `kubernetes.enable && kuboard.enable`   | [kuboard](../commands/init/k8s/kuboard.md)                 |
| 31 | `k8s-registry-conf`        | 配置 K8s 私有仓库            | **k8s-only**    | K8s 节点        | `kubernetes.enable`                     | [k8sRegistryConf](../commands/init/k8s/k8sregistryconf.md) |
| 32 | `k8s-docker`               | 安装 Docker（K8s 阶段）      | **k8s-only**    | K8s 节点        | `kubernetes.enable && !k8sTools.containerd` | [docker](../commands/init/k8s/docker.md)               |
| 33 | `k8s-containerd`           | 安装 containerd          | **k8s-only**    | K8s 节点        | `kubernetes.enable && k8sTools.containerd` | —                                                       |
| 34 | `k8s-kubectl`              | 安装 kubectl             | **k8s-only**    | K8s 节点        | `kubernetes.enable`                     | [kubectl](../commands/init/k8s/kubectl.md)                 |
| 35 | `k8s-helm`                 | 安装 Helm                | **k8s-only**    | K8s 节点        | `kubernetes.enable`                     | [helm](../commands/init/k8s/helm.md)                       |
| 36 | `k8s-helmify`              | 安装 Helmify             | **k8s-only**    | K8s 节点        | `kubernetes.enable`                     | [helmify](../commands/init/k8s/helmify.md)                 |
| 37 | `init-hugepage`            | 关闭透明大页                 | both            | 全节点           | 无                                       | [hugePage](../commands/init/system/hugepage.md)            |

## initNode — 12 步（新增节点初始化，配置模式）

由 `create node -c <cluster.yml> ...` 触发，**走 plan 引擎**，生成 `state/initNode.plan.json`，支持断点续跑。
数据来源：`internal/plan/registry_node.go`（`InitNodeRegistry`）。

步骤的执行有两个维度的过滤（同 initALL）：
- **Scope**：由 `cluster-sample.yml global.cluster-type` 字段控制
- **Condition**：由配置文件各模块开关控制

| 序号 |       Step ID        |       步骤名       |      Scope      | 节点范围 |     触发条件（Condition）     |
|----|----------------------|-----------------|-----------------|------|-------------------------|
| 1  | `node-bash`          | shell bash 设置   | both            | 目标节点 | 无                       |
| 2  | `node-hadoopuser`    | 创建 hadoop 用户和组  | **hadoop-only** | 目标节点 | 无（Scope 控制）             |
| 3  | `node-firewall`      | 关闭防火墙           | both            | 目标节点 | 无                       |
| 4  | `node-selinux`       | 关闭 selinux      | both            | 目标节点 | 无                       |
| 5  | `node-swap`          | 关闭 swap         | both            | 目标节点 | 无                       |
| 6  | `node-offline-slave` | yum/apt 离线源节点配置 | both            | 目标节点 | `global.offline=true`   |
| 7  | `node-ntp-slave`     | 配置 NTP Slave    | both            | 目标节点 | `ntpServer.enable=true` |
| 8  | `node-library`       | 初始化依赖库          | both            | 目标节点 | 无                       |
| 9  | `node-os-safe-conf`  | 安全配置            | both            | 目标节点 | 无                       |
| 10 | `node-system-conf`   | 优化系统配置          | both            | 目标节点 | 无                       |
| 11 | `node-hostname`      | 配置 hostname     | both            | 目标节点 | 无                       |
| 12 | `node-hugepage`      | 关闭透明大页          | both            | 目标节点 | 无                       |

> **步骤顺序设计**：offline_slave（6）在 library（8）之前，先配源再装包；ntp_slave（7）在 offline_slave 后，chrony 安装依赖源。
>
> **offline_slave 依赖**：`global.offline=true` 时，配置文件须包含有效的 `registry.node`（registry 启用时）或 `yumServer.node`，否则 ServerIP 为空会报错。
>
> **ntp_slave 与 server 排除**：若目标新节点恰好是 NTP server 本身（IP 相同），`slavesOf` 会将其从 slave 列表中过滤，ntp_slave 步骤对该节点无目标。

## standalone — 9~10 步（新增节点初始化，手动模式）

由 `create node --ip <IP> ...`（不传 `-c`）触发，**不使用 plan 引擎**，由 `initializer.go` 硬编码顺序执行，不支持断点续跑（所有步骤幂等，可直接重跑）。

| 序号 |      步骤名       |     触发条件      |
|----|----------------|---------------|
| 1  | shell bash 设置  | 始终            |
| 2  | 创建 hadoop 用户和组 | 仅 `-t hadoop` |
| 3  | 关闭防火墙          | 始终            |
| 4  | 关闭 SELinux     | 始终            |
| 5  | 关闭 Swap        | 始终            |
| 6  | 初始化依赖库         | 始终            |
| 7  | 安全配置           | 始终            |
| 8  | 优化系统配置         | 始终            |
| 9  | 配置 hostname    | 始终            |
| 10 | 关闭透明大页         | 始终            |

> 手动模式不支持 ntp_slave/offline_slave，需要服务端 IP 上下文时请使用配置模式（`-c`）。

## 各步骤的过滤字段

### Scope（集群类型，优先过滤）

由 `--type` CLI flag 或 `cluster-sample.yml` 顶层 `type` 字段决定（CLI 优先）：

|     集群类型     |     执行的 Scope      |  跳过的 Scope  |
|--------------|--------------------|-------------|
| `hadoop`     | both + hadoop-only | k8s-only    |
| `kubernetes` | both + k8s-only    | hadoop-only |

### Condition（模块开关，Scope 通过后生效）

条件触发的步骤均从 `cluster-sample.yml` 读取，与 CLI flag 无关：

|                条件字段                |                                                                控制的步骤                                                                 |
|------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------|
| `registry.enable`                  | init-registry、init-docker-for-registry、init-registry-upload、init-offline-nodes（部分）                                                        |
| `rustfs.enable`                    | init-rustfs                                                                                                                          |
| `yumServer.enable`                 | init-offline-server、init-offline-nodes（部分）                                                                                           |
| `ntpServer.enable`                 | init-ntp-server、init-ntp-slave                                                                                                       |
| `nmapServer.enable`                | init-nmap                                                                                                                            |
| `mysql.enable`                     | init-mysql、init-mysql-app-db、init-mysqld-exporter（部分）                                                                                 |
| `baseOtelCollector.enable`         | init-base-otel-collector、init-mysqld-exporter（部分）                                                                                       |
| `baseOtelCollector.mysqldExporter.enable` | init-mysqld-exporter                                                                                                             |
| `kubernetes.enable`                | k8s-base-services、k8s-kuboard（部分）、k8s-registry-conf、k8s-docker（k8s 阶段）、k8s-kubectl、k8s-helm、k8s-helmify、init-docker-for-registry（部分） |
| `kubernetes.kuboardI.enable`       | k8s-kuboard                                                                                                                          |

**initNode（配置模式）专属条件字段**：

|                条件字段                 |   控制的 initNode 步骤    |
|-------------------------------------|----------------------|
| `global.cluster-type=hadoop`（Scope） | `node-hadoopuser`    |
| `global.offline=true`               | `node-offline-slave` |
| `ntpServer.enable=true`             | `node-ntp-slave`     |
