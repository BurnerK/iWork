# ADR-0004: 使用 HarnessAgent 恢复和压缩会话上下文

**日期**: 2026-11-16

**状态**: 已接受

**决策者**: Eren <burnerk@foxmail.com>

## 背景

用户需要在长会话中连续工作，并在重启后基于已保存内容发起新任务。作出决定时，已有原型验证了 ReActAgent 的部分运行行为，正式运行模块尚未定型。

## 决策

主应用采用 AgentScope Java 2.0.4 HarnessAgent，显式启用上下文持久化和自动压缩。完整消息、上下文快照及摘要存入 MySQL，按用户和会话隔离并关联来源任务。iWork 在每次新任务中重新校验权限，只开放已授权的固定业务工具。

每次请求主模型前，iWork 采用 Pi v1.7.0 的触发规则。上下文 token 数严格大于模型窗口减去 `reserveTokens` 时才触发，默认预留 16,384。估算从最近一次有效的供应商总用量开始，加上此后各条消息的估算值。压缩之前或其他任务的用量已失效，此时重新估算当前请求。文本和工具参数按 UTF-16 长度折算，每条消息除以四后向上取整。AgentScope 的输入用量已含缓存，输出用量已含推理，两者相加即总量。[Pi 用量估算与触发](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/coding-agent/src/core/compaction/compaction.ts#L136-L270)

从末尾向前累加消息，默认保留目标为 20,000 tokens。达到或跨过 `keepRecentTokens` 的位置若为用户或助手消息，就从该条开始保留；若为工具回执，就从其后的第一条用户或助手消息开始保留。回执之后没有候选消息时，从发起该批调用的助手消息开始保留。同一批调用与回执始终位于切点的同一侧。全部历史都在保留范围内时没有可摘要的前缀。独立的逐调用字节硬上限仍约束实际请求。原请求超过硬上限时可以把更早的整批消息纳入摘要，摘要合并后仍超限就停止发送。[Pi 默认值](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/coding-agent/src/core/settings-defaults.ts) · [Pi 保留边界](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/coding-agent/src/core/compaction/compaction.ts#L791-L821)

两个设置分别按模型覆盖、全局设置、内置默认值取值。小窗口模型需显式选取适合的预留量和保留量。下面是 Spring 外部配置示例，模型键替换为 iWork 模型管理返回的 ID。[Pi 设置解析顺序](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/coding-agent/src/core/settings-manager.ts#L865-L908)

```properties
iwork.compaction.reserve-tokens=16384
iwork.compaction.keep-recent-tokens=20000
iwork.compaction.models[example-small-model-id].reserve-tokens=2048
iwork.compaction.models[example-small-model-id].keep-recent-tokens=1500
```

Pi 摘要沿用模型输出上限。iWork 主请求和摘要每次均按已批准的 2,048 输出 token 预占，序列化输入另计 512 协议余量。每次请求单独计费、检查授权并在 120 秒时超时。分段摘要没有整段共用的 125 秒期限。任务摘要正文另限 8,192 UTF-8 字节，历史重建和快照另限 2 MiB，沿用 #27 资源约束。[Pi 摘要请求](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/coding-agent/src/core/compaction/compaction.ts#L695-L743) · [#14 逐调用合同](https://github.com/BurnerK/iWork/blob/117d0e8e4c19e7a4e51f7b9e74099ecbc201aa3b/docs/issue-14-design.md) · [#27 摘要与存储合同](https://github.com/BurnerK/iWork/blob/dffbec0fef543f30cfea953c71bffbe595798496/docs/issue27-context-contract.md)

## 考虑的备选方案

### 备选方案 1: 先实现 ReActAgent，再迁移到 Harness

ReActAgent 能调用工具并持久化 AgentState，已有探针可供参考。但这条路径需要先建设专用上下文管理，再迁移到已选定的 Harness。

## 影响

### 积极影响

新任务可复用历史上下文。压缩保留完整业务消息和成果，便于核对快照或按业务记录重建。

### 消极影响

摘要和溢出恢复会增加模型调用、费用及失败路径，均须按次授权和计量。[ADR-0003](0003-estimated-usage-for-internal-quotas.md)

### 风险

恢复快照可能带回旧权限或未完成的工具操作。禁用待执行工具恢复、通用文件与 shell/Web 工具、长期记忆、动态 Skill/MCP、子智能体、Plan Mode 和独立会话日志及卸载。快照不一致时核对业务历史；压缩失败且原上下文超出预算时明确失败。SDK 开关需在锁定版本上验证，真实模型压缩后的交流质量另行验收。[上下文任务](https://github.com/BurnerK/iWork/issues/27)
