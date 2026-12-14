# 校验 Manager 前端制品

## 三个构建任务

在仓库根运行。使用 JDK 21，UI 和发布任务还需 Python 3.9+ 标准库。完整发布需要 Go。以下以 `3.0-SNAPSHOT` 为例，覆盖 `-Drevision` 时，生产与消费使用相同值。每个任务都应在失败时停止，只归档本轮成功输出。

### 1. 后端测试

```bash
./mvnw -pl datasophon-api -am -Dtest=WorkerCommandClientTest -Dsurefire.failIfNoSpecifiedTests=false test
```

检查 `datasophon-api/target/surefire-reports/` 中目标类确实执行。默认 reactor 不包含 UI。API 的 `test` 阶段不读前端制品，也不需要 Node 或 npm。

### 2. UI 制品

```bash
set -eu
./mvnw -Pbuild-ui -pl datasophon-ui-v2 clean package
(cd datasophon-ui-v2 && npm run lint && npm run test)
ui="$PWD/datasophon-ui-v2/target/datasophon-ui-v2-3.0-SNAPSHOT.zip"
sha=$(cat "$ui.sha256")
```

`build-ui` 只用于独立生产任务。Maven 在模块内安装 Node 和 npm，运行 `npm install`、`npm run build`，检查入口引用后将 `VERSION` 和 `dist/` 写入 ZIP。前端检查命令使用 PATH 中的 Node 22.22.2 和 npm。仓库未跟踪锁文件，不能假设干净副本可用 `npm ci`。

CI 仅在构建、lint 和测试全部通过后归档 ZIP、同名追加 `.sha256` 的摘要文件和原始 `dist/`。请直接使用本任务生成的 ZIP，重新打包时额外写入的 `dist/` 等独立目录条目会被拒绝。

### 3. 发布组装

`-Dui.sha256` 接受 64 位十六进制摘要，忽略大小写和首尾空白。不要传入带文件名的校验行。

在单机可沿用上一步的 `ui` 和 `sha`。拆分流水线时，UI 任务归档 ZIP、摘要和原始 `dist/`，以同一源码提交和构建编号关联。发布任务只下载指定构建的 ZIP，将 `ui` 设为其绝对路径，`sha` 取自受信任的上游任务输出。不要在消费端重新计算期望值。以下校验用的 `dist/` 也取自同一构建，组装本身不读该目录。旧流水线的单条 `mvnw package` 需替换为上述生产任务和以下任一发布任务，后端测试可独立运行。

#### 独立 Manager

```bash
set -eu
./mvnw -pl datasophon-api -am clean package -DskipTests -Dui.archive="$ui" -Dui.sha256="$sha"
python3 package/verify_manager_ui.py --dist datasophon-ui-v2/dist \
  --manager datasophon-api/target/datasophon-manager-*.tar.gz > manager.sha256
```

#### 完整发布

```bash
set -eu
./mvnw clean package -DskipTests -Dui.archive="$ui" -Dui.sha256="$sha"
python3 package/verify_manager_ui.py --dist datasophon-ui-v2/dist \
  --manager datasophon-api/target/datasophon-manager-*.tar.gz \
  --full datasophon-assembly/target/datasophon-*.tar.gz > full.sha256
```

API 在 `prepare-package` 检查 ZIP 摘要、内部版本和资源引用，再替换 `datasophon-api/target/ui/`。完整发布在解开 Manager 与 Worker 前清理旧解包目录和标记。两条路径都忽略根目录 `static/`。缺包、版本错误、摘要不符时构建必须失败。失败后不可分发旧目录中残留的制品。

回退时在独立干净副本恢复拆分前的代码与构建命令，运行 `./mvnw clean package -DskipTests` 并用该次 `dist/` 和两类包重新执行校验。切换前保留上一份已通过验收的完整发布包。

## 校验方法

只有完整包时也可单独传 `--full`。完整构建的两种包必须通过同一份 UI 输出核对。只在采集制品时跳过 Maven 测试。执行 `python3 -B -m unittest discover -s package/tests -p 'test_*ui*.py' -v` 可在临时目录生成两种布局的正反样例，无需执行 Maven。

[组装脚本](../ui_bundle.py) 将入口映射为 `static/index.html`，其余文件进入 `static/static/`。[Manager](../../datasophon-api/src/main/resources/assembly.xml) 根为 `datasophon-manager-<版本>/`，[完整包](../../datasophon-assembly/assembly/assembly.xml) 还多一层 `datasophon-<版本>/`。脚本核对版本、入口中脚本和样式等引用的 `/ddh/static/` 挂载路径，逐文件比较静态目录和 dist，按 Manager 内相对路径输出 SHA-256。未被入口直接引用的异步分块也要匹配。Manager 根以外任何含 `static/` 层级的文件（如 `datasophon-<版本>/static/`、`lib/static/` 或其他版本的 Manager 目录）一律报 `unexpected`，避免错层级的残留随包发布。脚本无法证明 dist 自身包含每条运行期路由所需的全部分块，仍需浏览器验证。

以下是两种布局分别注入单项错误时的诊断示例，均返回 1。

```text
missing: static/static/pages/lazy.js
SHA-256 mismatch: static/index.html
SHA-256 mismatch: static/static/main.js
unexpected: static/static/obsolete.js
unexpected: datasophon-3.0-SNAPSHOT/static/static/obsolete.js
```

## 构建与网络基线

在 main `0350419c` 的两个干净本地副本并行采集。Wrapper 3.8.4、GraalVM 21.0.7，Maven 安装 Node 22.14.0、npm 10.9.2，先执行 npm install 再执行 npm run build。依赖安装报告 EBADENGINE 警告，仓库忽略 package-lock.json。linked worktree 的 Spotless 无法识别 Git 目录，本次使用普通 clone 运行原检查。若在 linked worktree 中采集制品，需加 `-Dspotless.check.skip=true -Dmaven.gitcommitid.nativegit=true`（git-commit-id 插件同样经 JGit 读不到 HEAD），二者不影响前端制品。耗时含依赖安装，仅供定位步骤。

| 构建 | Maven 总耗时 | UI 耗时 | 文件数 | 清单文件 SHA-256 |
|---|---:|---:|---:|---|
| 独立 Manager | 6 分 41 秒 | 4 分 41 秒 | 225 | `bb795f781e94d837a9710c2552a72901fc898491edb9aad3c51d0452649eaf80` |
| 完整构建的两种包 | 7 分 12 秒 | 3 分 49 秒 | 225 | `0dce293aa800921c74fd178ac49a2804101ac324100463cf5337745abda8209c` |

两个副本只有 `static/static/stats.json` 的摘要不同。检查脚本保留该文件的校验。入口摘要均为 `8c69ec80c82d1eafa1e58b3d127033654c8586de8864cbe2573fcf2a2089253a`。

从两种包各取出一份 Manager，在各自根目录用包内 lib、Spring Boot 3.4.5 Web MVC、Jetty 和 BasicValidRequestInterceptor 做隔离复测。使用默认静态资源配置，本机回环随机端口，当前用户等业务接口用测试响应。分别用全新无缓存浏览器打开 `/ddh/user/login` 和 `/ddh/chatbot`，检查登录表单、AI 助手界面和网络请求。复验实际发布环境时需使用有效测试会话，并检查开发者工具的 Network 面板。

- 每种包均有 30 个不同静态 URL，均为 HTTP 200。其中 21 个 JavaScript，含 19 个异步分块。懒加载的 `/ddh/static/p__chatbot__index.5380526f.async.js` 返回 `text/javascript`。收到 HTML 兜底页或非预期重定向应判为失败。
- 对静态 URL 逐个重新请求并与 dist 比对。29 个响应字节相同。主样式表从 15,497 字节变为 15,722 字节，逐项重算后仅有 5 处字体 URL 改写。Spring 资源链补全 `/ddh/static/` 并在扩展名前添加字体内容的 MD5 指纹。按原始字体重建这 5 个 URL 后 CSS 字节完全匹配，两个实际请求的字体内容一致。保留压缩包内原始 CSS 的严格摘要检查。
- 两种包分别将静态请求按 `URL 状态码 Content-Type` 去重、排序并以 LF 结尾，记录摘要均为 `c73275a893d8611750240b3507c733de7e849db7f6648d5026d3bf434e921197`。

未启动连接真实数据库的完整 Master，未验证登录鉴权、AI 业务或外部 CI。回退时移除对校验脚本的调用，保留清单和构建记录。本次不改变 POM 和发布过程。
