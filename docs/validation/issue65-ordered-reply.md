# #65 工作台有序回复验收

2026-11-30 在本地工作台分别运行了真实供应商和受控模型。输入使用新建的合成资料。以下只保留计数、状态及顺序。

## 真实供应商

工作台显式选择 `deepseek-flash`，网关为 `api.deepseek.com`。应用使用 AgentScope Java 2.0.4、DeepSeekFormatter 和 OpenAI 兼容的流式接口，资料任务注册 `read_task_material`。请求配置依据应用代码，未抓取实际外发报文。

| 场景 | 实际结果 |
| --- | --- |
| 短对话 | 任务完成，1 次主模型调用已结算。快照含 28 字符的思考和 1 字符的正确答案，无工具。 |
| 读取 TXT | 任务完成，2 次主模型调用均已结算。读取工具执行 1 次，解析 27 个字符，清理已确认。答案含仅存在于附件中的合成校验词。 |
| 刷新资料会话 | 保存的顺序为思考（414 字符）、工具前说明（29 字符）、读取工具、第二段思考（91 字符）、答案（14 字符）。刷新后的工作台以相同顺序呈现，两段思考均可折叠。 |

## 受控模型

`MaterialParsingTest` 在供应商 HTTP 传输层提供分片，使用真实 SDK、Spring 后台任务、MySQL、Redis 和解析容器。模拟目标为 `https://api.deepseek.com/v1/chat/completions`，模型为 `deepseek-flash`，请求设置 `stream=true`，未指定 `thinking`。工具后请求带有工具结果和前轮的 `reasoning_content`。

- Chromium 从工作台选中资料并提交。读取执行期间，第一标签页手动收起思考；第二标签页打开同一会话并刷新。两个标签页都看到运行中的同一张工具卡。放行解析后，两页和刷新后的历史均呈现五段，各轮的两个思考分片各合为一块。第一标签页保持手动收起状态。任务、实际解析各 1 次，模型调用 2 次。
- 文档任务在准备好正文、输出部分聊天摘要后暂停。续写只补完摘要。工作台历史只有一条助手回复、一次资料读取、一次文档准备和一张版本 1 成果卡；打开预览可看到已保存正文。重复提交续写返回同一任务，版本列表只有一项。

安装项目的 Node 依赖、对应版本的 Playwright Chromium 和 Docker 后，从仓库根目录运行：

```sh
npm --prefix frontend run build
IWORK_TEST_WORKBENCH=true python3 scripts/verify-backend.py
```

单独运行测试时，可将 `IWORK_SANDBOX_TEST_URL` 和 `IWORK_SANDBOX_TEST_KEY_FILE` 指向隔离的测试解析管理器，并执行 `IWORK_TEST_WORKBENCH=true backend/mvnw -f backend/pom.xml -Dtest=MaterialParsingTest test`。浏览器访问该测试随机启动的 Spring 端口。双标签页和中断续写的结果来自受控用例。
