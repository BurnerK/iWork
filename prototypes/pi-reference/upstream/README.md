# Pi 会话溢出对照测试

从 iWork 根目录执行以下命令。测试使用 Pi v1.7.0 的 AgentSession、模拟供应商和工具。第一次模型调用生成草稿，后续调用报告上下文溢出。两条用例分别检查恢复成功和恢复时再次溢出，核对工具执行次数、恢复请求中的摘要和回执，以及结束状态。

```sh
mkdir -p /tmp/codex
pi_checkout=$(mktemp -d /tmp/codex/iwork-pi-reference.XXXXXX)
git clone --depth 1 --branch v1.7.0 https://github.com/earendil-works/pi.git "$pi_checkout"
test "$(git -C "$pi_checkout" rev-parse HEAD)" = fb0fe823539f6d04850f6e34748c01f01f212e1f
cp prototypes/pi-reference/upstream/overflow.fixture.ts "$pi_checkout/packages/coding-agent/test/suite/iwork-overflow.test.ts"
cd "$pi_checkout"
npm ci
cd packages/coding-agent
node ../../node_modules/vitest/vitest.mjs --run test/suite/iwork-overflow.test.ts
```
