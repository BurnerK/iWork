# iWork 的 Statsig 资产与 CPU 审计

2026-11-23 核对了 `develop` 提交 `1d408de` 的 311 个跟踪文件，以及 ECS 验收记录指向的发布提交 `5447663`。在可追溯的应用代码中，找到的 Statsig 开关、动态配置、实验及层参数引用均为 **0 项**。本次移除 **0 项**，仓库改动仅此报告。

| 审计问题 | 结果 |
| --- | --- |
| 陈旧、常量化、已废弃或全量上线的对象 | 仓库中无可识别的 Statsig 对象。检索覆盖所有状态，也检查了仍被生产路径引用的常量。 |
| 生产环境实际返回什么值 | 可核对的 Statsig 对象名为 0 个。当前生产项目的资产总数、规则、定向覆盖及实际评估值待核实。 |
| 哪些无用判断最耗 CPU | 可归因的 Statsig 热点为 0 个。现有记录缺少逐调用 CPU 样本，节省量无法量化。 |

## 按模块和文件复核

仓库里没有 `CODEOWNERS`。下表以模块标识归属，每行可独立复核。生产观测均注明时间，代码默认值单独标识。

| 模块与工作流 | 间接引用和取值证据 | 处置 |
| --- | --- | --- |
| Web · 页面 → API 封装 → 响应校验 | `request` 经 `fetchApi` 请求业务 API；任务事件的动态路径用任务 ID 构造。`flag = z.boolean()` 校验账户、模型等字段；角色、工具名和任务状态由枚举校验。[请求封装](../../frontend/src/api.ts) · [任务事件](../../frontend/src/agUi.ts) · [类型别名和枚举](../../frontend/src/apiSchemas.ts) | 保留业务 API 和校验。 |
| 身份与模型 · 管理操作 → 数据库 → 调用授权 | `m.enabled=TRUE` 联查用户的模型授权。11 月 20 日 ECS 记录显示，授予后模型可用，撤权后新任务被拦截，验收用模型随后停用。`KEY_PREFIX` 与后缀拼成模型凭据和 URL 的环境变量名，由 `GovernedModel` 调用。[授权 SQL](../../backend/src/main/java/io/iwork/model/ModelAuthorization.java) · [动态名称](../../backend/src/main/java/io/iwork/model/ModelCredentials.java) · [ECS 授权复验](issue25-ecs.md#单人使用的权限与预算复验) | 保留授权判断和凭据查找。 |
| Agent · 任务 → 模型执行与可选追踪 | `GovernedModel.EXECUTION` 被任务构造器和模型调用引用。当前源码及 ECS 验收版本中的常量均为最多 1 次尝试、超时 120 秒。`iwork.studio.enabled` 的 Spring 条件按 `true` 注册 tracer，属性缺省时跳过。任务通过 `studioTracer` 别名取得可选中间件；生产属性实值未知。[执行常量](../../backend/src/main/java/io/iwork/model/GovernedModel.java) · [消费点](../../backend/src/main/java/io/iwork/agent/HarnessTaskRunner.java) · [追踪注册](../../backend/src/main/java/io/iwork/agent/StudioTracing.java) | 保留模型调用约束和追踪配置。 |
| 沙箱 · 解析入口 → 管理器 → 看门狗 | `required(name, pattern)` 读取环境变量，`LABEL` 拼入实例名以筛选容器。`LIMIT` 为 2 MiB，`TTL` 为 60 秒。ECS 副本实测 2 MiB 成功，多 1 字节被拒绝，看门狗在 60.637 秒确认回收。原站演练结束时停用解析。[解析入口](../../backend/src/main/java/io/iwork/sandbox/MaterialParsing.java) · [常量与筛选](../../backend/src/main/java/io/iwork/sandbox/SandboxControl.java) · [ECS 沙箱演练](issue25-ecs.md#沙箱与看门狗) | 保留输入上限、租期和实例隔离。 |
| 构建与发布 · 依赖 → 浏览器产物 → 应用镜像 | 核对 npm 锁文件、Maven POM、构建产物、容器入口、各 Compose 文件和 CI。发布配置以外部镜像名选择应用、管理器和解析器。[锁文件](../../frontend/package-lock.json) · [POM](../../backend/pom.xml) · [镜像构建](../../Dockerfile) · [发布配置](../../compose.release.yaml) | 无可移除的 SDK 依赖或初始化。 |
| 测试、原型与文档 · 测试夹具 → 验收证据 | `CancellationClosureTest` 的 `gate().await()` 和 `gate().countDown()` 操作同一个 `CountDownLatch`。两套原型、脚本、OpenAPI、迁移、隐藏项目文件及文档亦纳入盘点，设计文档的 `variant` 表示视觉样式。[并发测试](../../backend/src/test/java/io/iwork/conversation/CancellationClosureTest.java) · [原型](../../prototypes) · [设计规范](../../DESIGN.md) | 保留测试同步点。 |

## 运行证据与 CPU

11 月 20 日的 ECS 演练记录给出发布提交 `5447663` 和应用镜像 ID `sha256:4642042e9008329279d9e59dca3d2d15ab57d18067b20bc1907da6e23a2c8bd1`。真实模型文本任务耗时 3.89 秒，包含等待供应商响应的时间。留存的启动快照中，应用处于 `Created` 状态；后续容器状态记录包含应用级汇总。两份记录均缺少调用栈、对象名和评估次数，无法据此给某个开关分配 CPU 时间。[ECS 演练](issue25-ecs.md) · [本机留存的启动快照](/tmp/codex/iwork-ecs25-zwAjLDZj/boot-stats.txt) · [容器状态记录](/tmp/codex/iwork-ecs25-zwAjLDZj/app-status.log)

递归解包检查了以下两个 JAR，包括内嵌依赖、类文件和静态资源。按条目名与解压内容检索 Statsig、OpenFeature、配置下载和评估接口特征，两个样本均为 0 命中。ECS 验收目录中的样本用于补充历史证据，当前线上镜像摘要仍待核实。

| 本机样本 | SHA-256 | 内嵌 JAR | 检查的非 JAR 条目 |
| --- | --- | ---: | ---: |
| `backend/target/iwork-0.1.0-SNAPSHOT.jar` | `ae84c43108fc526a699d0c3543d7a232eb4ca8762a315a4d25db3d814b3a4c65` | 133 | 33,153 |
| ECS 验收目录的 `ecs-app.jar` | `567bafa455834cbaa601b3713022ce0429b993452c6685e9b15d21575a181899` | 132 | 33,037 |

## 复现与待核实项

从仓库根目录执行以下只读命令可复查两个固定版本。第一项列出审计基线。第二项查找供应商、评估接口和资产定义。第三项列出需要向定义和调用方追踪的间接引用，包括业务代码中的同名命中。

```sh
git ls-tree -r --name-only 1d408de
git grep -inEI 'statsig|openfeature|download_config_specs|/v1/(check_gate|get_config|get_experiment)|check[_-]?gate|get[_-]?(experiment|layer)|feature[_-]?(gate|flag)|dynamic[_-]?config' 1d408de 5447663 --
git grep -nE 'getProperty\(|getenv\(|ConditionalOnProperty|ifAvailable\(|\.gate\(|z\.enum\(|const flag =|KEY_PREFIX|static final' 1d408de -- backend/src frontend/src
```

另以 `rg` 检查了工作树内被忽略的文件、已安装前端依赖及构建输出的 Statsig 标识，环境文件只核验命中情况。也检查了本地已有的 `origin/main`、`origin/develop` 引用和可达提交中的历史标识。

11 月 23 日只读查询 GitHub，`BurnerK/iWork` 的 Deployments API 返回 0 条部署记录。在全部状态的 Issue 标题、正文和评论中检索 `Statsig`，返回 0 条工单。该仓库文档采用单机 Compose 发布流程，GitHub 记录无法确定主机上当前运行的镜像。[部署记录](https://api.github.com/repos/BurnerK/iWork/deployments) · [仓库部署说明](../DEPLOYMENT.md)

生产侧仍需确认 iWork 是否绑定 Statsig 项目。如有，需用同一生产版本和时间窗的只读资产导出（含全部状态、定向规则及覆盖）、按对象聚合的评估次数与返回值，以及已有的 CPU profile 对照。仅凭源码无法枚举只存在于控制台的对象，现有采样也无法估算每秒可节省的 CPU 时间。
