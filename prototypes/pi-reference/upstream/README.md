# Pi 压缩与溢出对照测试

从 iWork 根目录执行以下命令。测试使用 Pi v1.7.0 的 AgentSession、模拟供应商和工具。第一次模型调用生成草稿，后续调用报告上下文溢出。两条用例分别检查恢复成功和恢复时再次溢出，核对工具执行次数、恢复请求中的摘要和回执，以及结束状态。
近期保留边界另用三条用例核对预算落在工具回执内时，后一条消息是用户、助手或已经没有后续消息的切点。

```sh
mkdir -p /tmp/codex
pi_checkout=$(mktemp -d /tmp/codex/iwork-pi-reference.XXXXXX)
git clone --depth 1 --branch v1.7.0 https://github.com/earendil-works/pi.git "$pi_checkout"
test "$(git -C "$pi_checkout" rev-parse HEAD)" = fb0fe823539f6d04850f6e34748c01f01f212e1f
cp prototypes/pi-reference/upstream/overflow.fixture.ts "$pi_checkout/packages/coding-agent/test/suite/iwork-overflow.test.ts"
cp prototypes/pi-reference/upstream/recent-cut.fixture.ts "$pi_checkout/packages/coding-agent/test/suite/iwork-recent-cut.test.ts"
cd "$pi_checkout"
npm ci
cd packages/coding-agent
node ../../node_modules/vitest/vitest.mjs --run test/suite/iwork-overflow.test.ts test/suite/iwork-recent-cut.test.ts
```
