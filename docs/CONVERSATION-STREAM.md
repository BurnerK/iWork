# iWork 有序对话流开发方案

2026-11-27 · 讨论稿。基线为 iWork b4a17ba、AgentScope Java 2.0.4 和本地 LibreChat 4700c44eb。

## 用户看到什么

一条助手回复可以依次出现「思考」「我先读一下合同」「正在读取合同.pdf」「根据第八条……」。工具完成后，原卡片更新为“读取完成”。用户在第二个标签页打开同一会话，也能看到这些块的相同顺序。模型只返回答案时，页面显示答案；期间实际调用过工具的，在对应位置显示工具卡片。排队、等待模型、工具执行和任务结束分别使用真实状态。

## 能力核对

| 环节 | 已查明的行为 | 对开发的影响 |
| --- | --- | --- |
| 模型接口 | GovernedModel 使用流式 OpenAIChatModel。observe 已统计 choices[].delta.reasoning_content 的字节数，只把计量值交给账本。当前请求设置输出上限等选项，未显式请求思考摘要。 | 模型和网关需要实际传回可展示的文本。推理 token 数、加密值、首字等待时间都不能生成思考块。 |
| AgentScope | 锁定版本 OpenAIResponseParser 识别 reasoning_content 和 reasoning 别名，也能读取部分 reasoning_details 文本。SDK 将其转为 ThinkingBlock，执行时产生 ThinkingBlockStart/Delta/EndEvent。 | 从主任务的类型化事件读取。保留现有内部生成原因过滤，验证摘要、内部调用、重试事件不会混入对话。 |
| AG-UI | 2.0.4 源码中的 ThinkingBlockEventConverter 和 AguiAdapterConfig 支持 REASONING_MESSAGE_START / CONTENT / END，适配器 enableReasoning 默认关闭。iWork 使用自己的 TaskController.AgUiReply 观察后台任务。 | 复用 SDK 的事件类型，在现有观察接口产生事件。只改适配器配置，工作台收不到新增内容。 |
| iWork | HarnessTaskRunner 只转发正文。TaskService.LiveReply 在 replyId 变化时清空当前正文；正文和工具进度分别聚合，按 50ms 采样。终态重新取消息正文和工具列表。Vue 分别维护 liveReply 和 liveTools。 | 顺序必须在类型化事件抵达服务端时确定。浏览器无法从两个聚合后的列表还原同一采样窗口里发生的先后顺序。 |

模型能力需按“供应商端点 + 模型 + 实际请求配置”验证。例如 DeepSeek 文档定义了流式 reasoning_content，并对携带工具的后续请求规定了推理上下文要求。经过兼容网关后仍须验证。展示文本、SDK 维护多轮上下文、模型用量统计是三条独立路径。[DeepSeek 接口](https://api-docs.deepseek.com/guides/thinking_mode/) · [AG-UI 推理规范](https://docs.ag-ui.com/concepts/reasoning)

### 本地验证结果

用实际 2.0.4 OpenAIChatModel 和 HarnessAgent，替换底层 HTTP 传输为内存夹具。输入两段 reasoning_content（R1、R2）和正文 answer，得到独立的思考开始、两次增量、思考结束和正文事件；最终 getTextContent() 只有 answer。相同模型名、只返回正文的对照组没有思考事件。两组断言通过。真实供应商与浏览器尚待联调。

现有 ModelExecutionTest 还明确断言 private-reasoning-fixture 不出现在任务回放。实现时保留私有内容隔离用例，另加允许展示的模型配置及正例。SDK 的 ThinkingBlock 类型本身无法判定供应商内容的展示语义；按已验证的模型配置确定哪些文本可进用户历史。[现有回放断言](../backend/src/test/java/io/iwork/model/ModelExecutionTest.java)

## LibreChat 中值得借用的实现

LibreChat 在后端分别接收正文和思考增量，聚合为有序 contentParts，结束时将数组写入助手消息。客户端通过步骤位置找到对应块，每个思考块独立展开。这样，工具之前已经出现的文字，在工具结束后仍留在原位。iWork 可以借用这一数据结构，继续沿用自己的任务授权、排队和取消机制。[后端回调](/Users/hekai/Developer/work/LibreChat/api/server/controllers/agents/callbacks.js:606) · [消息写入](/Users/hekai/Developer/work/LibreChat/api/app/clients/BaseClient.js:1085) · [分段测试](/Users/hekai/Developer/work/LibreChat/packages/chat/src/core/__tests__/steps.spec.ts:372)

## 开发顺序与交付

1. **打通模型事件。** 给 TaskRunner.Input 增加有类型的块更新入口。在 HarnessTaskRunner 接收本次可见模型输出的正文和思考增量，按任务、replyId、blockId 标识块。同一 SDK 事件只进入一次；禁止从 HTTP 计量回调另发一份。先用可控的模型流验证无思考、分片思考、工具后第二轮思考。再用目标模型检查网关有没有过滤字段，以及工具后第二次模型请求能否成功。若供应商要求显式启用思考，记录所需请求参数后再决定是否增加配置。
2. **在任务内保存顺序。** 将 LiveReply 扩为有序块快照。建议快照包含 taskId、revision、parts；数组顺序由后端分配，块有稳定 id、kind、status。text 和 reasoning 携带文本；tool 携带调用标识、显示名称、资料名、状态和可选结果摘要。复用 observeTool 在读取资料、读取版本、准备文档时生成的调用 ID，以业务动作的成功或失败为准。工具参数生成完毕不等于工具执行成功。每次原地更新时增加 revision。每个块和每任务的累计内容均设上限，超限有明确标记，正文继续受现有限额约束。
3. **恢复与落库。** 建议在任务记录增加可空的有序块 JSON 快照及修订号。沿用内存中的最新完整状态用于实时订阅；按块边界、受限频率的文本检查点和终态落库，避免逐 token 写 MySQL。以修订号和任务状态防止旧写入覆盖终态；终态快照与业务状态一同提交后发送结束事件。进程退出后，按已有任务恢复规则显示最后持久化状态和中断结果，不自动重放工具。保留 messages.content 的最终正文以及文档版本的现有提交语义；续写只传已保存的正文前缀。分次执行的块归属于实际 taskId，展示时按既有回复关联组合，防止续写重复显示旧前缀。
4. **接上 AG-UI。** 保持“提交拿回执、按任务 ID 观察”的两条路径。初次订阅和重连用一个自定义事件 iwork.parts_snapshot 发送完整快照；之后由同一订阅按修订顺序对采样前后的完整快照求差。按块发 TEXT_MESSAGE_*、REASONING_MESSAGE_* 和现有 iwork.tool。消息 ID 标识块；工具事件沿用调用 ID。若一次采样跨过多个完整块，按数组顺序补发各块；若无法用顺序增量表达，重发完整快照。同一连接只消费一次快照及其后的差量，断线一律从新快照替换，避免重复追加。旧任务缺少结构数据时沿用历史正文和工具列表布局。保持调用者授权检查和 RUN_FINISHED / RUN_ERROR 语义。
5. **工作台展示。** 在 agUi.ts 统一归并消息块，在 TaskPanel.vue 按顺序渲染。正文、可折叠思考、工具卡片共享稳定 key；用户手动收起后，后续增量不应将它重新打开。任务排队只显示排队。暂停、取消、失败时保留已产生内容，给仍打开的块明确结束状态。文档成果卡片继续链接实际发布版本。实现时遵守 DESIGN.md 和组件规范，覆盖键盘操作、窄屏与长文本。
6. **交付边界。** 第一批交付一次主任务、已注册的业务工具和现有模型接口。仪表盘、Studio 追踪与模型调用账本均不作为用户可见内容来源。工具详情按字段选择，避免把 API 密钥、系统提示、完整文档正文或未授权资料经工具卡片送往浏览器。历史快照沿用会话授权及删除生命周期。

## 验收场景

| 场景 | 通过条件 |
| --- | --- |
| 只返回答案，或另有推理用量但没有思考文字 | 显示答案，无思考块。有实际工具调用时按顺序显示卡片，无调用时只有答案 |
| 同一段思考分多次返回 | 增量追加到同一个可展开的思考块，答案单独显示 |
| 思考 → 正文 → 读取资料 → 思考 → 正文 | 实时、刷新和历史三种查看方式顺序一致；同名工具多次调用各有一张卡 |
| 工具失败、模型报错、暂停再续写 | 失败动作可定位；已有内容保留；续写不重复正文前缀或工具执行 |
| 双标签页、重连、错过中间采样 | 两个页面最终一致；重连只观察已有任务；无重复块、重复调用或重复文档版本 |
| 旧消息、文档生成、越权读取 | 旧文本正常；摘要和成果卡各显示一次；其他用户不能读取快照或订阅增量 |
| 进程中断、过时快照晚到 | 已持久化的块可恢复，终态不被覆盖；未刷盘尾部的边界明确 |

验证分三层：使用本地流式模型夹具测解析及第二轮工具调用；用后端集成测试测 MySQL、任务终态和 SSE；用 Playwright 从工作台实测刷新、折叠和续写。真实供应商另记端点类型、模型、请求配置和是否成功，不记录真实回复及凭据。

## 产品选择

已确认：用户可以随会话保存并再次展开可见思考文本；工具使用简要卡片，展示动作、资料名、状态和简短结果。

首版按模型实际返回的内容展示。有可展示的思考文字就显示思考块；没有时只显示答案和实际发生的工具调用。

本方案沿用[工作台任务生命周期](adr/0005-ag-ui-workbench-task-lifecycle.md)和[运行上下文边界](adr/0004-harness-runtime-and-context.md)。
