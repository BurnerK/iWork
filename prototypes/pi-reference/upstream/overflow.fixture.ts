import { fauxAssistantMessage, fauxToolCall } from "@earendil-works/pi-ai";
import { Type } from "typebox";
import { expect, it } from "vitest";
import { createHarness } from "./harness.ts";

it.each([false, true])("resumes a prepared document once after overflow (persistent=%s)", async (persistent) => {
	const drafts: string[] = [];
	let resumedContext = "";
	const harness = await createHarness({
		models: [{ id: "faux", contextWindow: 32000 }],
		settings: { compaction: { enabled: true, keepRecentTokens: 300, reserveTokens: 2048 } },
		tools: [
			{
				name: "prepare_document",
				label: "Prepare document",
				description: "Prepare a document draft",
				parameters: Type.Object({}),
				async execute() {
					drafts.push("项目计划");
					return { content: [{ type: "text", text: "PREPARED" }], details: {} };
				},
			},
		],
	});
	try {
		const overflow = (): never => {
			throw new Error("context_length_exceeded");
		};
		harness.setResponses([
			fauxAssistantMessage("old".repeat(400)),
			fauxAssistantMessage(fauxToolCall("prepare_document", {}), { stopReason: "toolUse" }),
			overflow,
			fauxAssistantMessage("旧历史摘要"),
			(context) => {
				resumedContext = JSON.stringify(context);
				return persistent ? overflow() : fauxAssistantMessage("文档已准备");
			},
		]);
		await harness.session.prompt("old context");
		await harness.session.prompt("overflow fixture");
		expect(resumedContext).toContain("旧历史摘要");
		expect(resumedContext).toContain("PREPARED");
		expect(drafts).toEqual(["项目计划"]);
		expect(harness.faux.state.callCount).toBe(5);
		expect(harness.eventsOfType("compaction_start")).toHaveLength(1);
		if (persistent) {
			expect(harness.session.agent.state.messages.at(-1)).toMatchObject({
				role: "assistant",
				stopReason: "error",
				errorMessage: expect.stringContaining("context_length_exceeded"),
			});
		} else {
			expect(harness.session.getLastAssistantText()).toBe("文档已准备");
		}
	} finally {
		harness.cleanup();
	}
});
