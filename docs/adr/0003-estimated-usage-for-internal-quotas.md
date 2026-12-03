# ADR-0003: 按模型调用估算缺失用量并释放预占

**日期**: 2026-11-12

**状态**: 已接受

**决策者**: Eren <burnerk@foxmail.com>

## 背景

同一任务可以多次调用模型，每次调用的供应商用量回报可能不同。调用结束后仍缺少完整回报时，系统既要记录已发生的消耗，也要让用户继续使用剩余额度。

## 决策

每次调用单独核算：有有效回报时按供应商数据计量，缺少完整回报时按可观察的输入和输出估算，记录估算来源及供应商用量待核实状态。执行收尾后释放预占。2026-11-16 确认主推理、压缩、溢出恢复及实际重试均受同一用户授权、预算、取消约束。正常工具轮次持续到模型完成、用户取消、权限失效或金额额度耗尽，任务不设总时限。每次模型请求独立超时。同一故障的恢复与重试另设次数上限。

## 考虑的备选方案

### 备选方案 1: 核实用量前持续保留预占

可以延后核算未知费用，但供应商可能一直不补报。长期冻结预占会让内部用户无法使用余额，因此选择在收尾时释放。

## 编排与用量参数的来源

每次请求最多生成 2048 tokens，预占按输入的 UTF-8 字节数加 512 个协议余量 tokens，再加输出上限计价。120 秒期限适用于单个请求。SDK 的 `maxRetries(1)` 表示每次订阅只尝试一次，由 iWork 在重新鉴权、预占之后发起下一次订阅。这些值用于限制一次请求的金额与资源消耗。[最初的计量契约](https://github.com/BurnerK/iWork/blob/117d0e8e4c19e7a4e51f7b9e74099ecbc201aa3b/docs/issue-14-design.md)

临时故障最多重试 3 次，依次等待 2、4、8 秒。明确的输入溢出最多压缩恢复一次。补充输入与后续输入分别排队，每次消费一条，使用各自的轮次边界。[Pi 默认值](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/coding-agent/src/core/settings-defaults.ts) · [退避计算](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/ai/src/utils/retry.ts) · [输入队列](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/agent/src/agent-loop.ts)

HTTP 错误和流内错误使用 Pi v1.7.0 的供应商错误匹配规则。账户额度耗尽立即结束；明确的输入过长触发一次压缩；临时过载和网络中断进入退避。HTTP 状态、错误码和提示词仅用于本地分类。已公开的正文重试时须逐字匹配，尚未执行的工具参数随失败请求丢弃。[故障分类](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/ai/src/utils/retry.ts) · [上下文溢出分类](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/ai/src/utils/overflow.ts)

## 影响

### 积极影响

单次缺报有明确记录，任务中其他调用的有效回报仍可独立核算。

### 消极影响

内部估算可能与供应商费用存在差额。

### 风险

缺报若被记为零会漏计费用。账本须保留来源和待核实状态；预占算法、无法可靠估算时的处理和差额调整细则留给计量设计。任务终态后不再发起后台记忆维护调用。[原型收口决议](https://github.com/BurnerK/iWork/issues/7#issuecomment-6821251509)
