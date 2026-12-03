import { fauxAssistantMessage, fauxToolCall } from "@earendil-works/pi-ai";
import { expect, it } from "vitest";
import { prepareCompaction } from "../../src/core/compaction/compaction.ts";
import { SessionManager } from "../../src/core/session-manager.ts";

it.each(["user", "assistant", "none"] as const)(
	"cuts at a valid message when the budget crosses a receipt before %s",
	(next) => {
		const session = SessionManager.inMemory();
		const user = (content: string) => session.appendMessage({ role: "user", content, timestamp: 1 });
		user("question");
		const call = fauxToolCall("read", {});
		const assistantId = session.appendMessage(fauxAssistantMessage(call, { stopReason: "toolUse" }));
		session.appendMessage({
			role: "toolResult",
			toolCallId: call.id,
			toolName: "read",
			isError: false,
			content: [{ type: "text", text: "receipt".repeat(300) }],
			timestamp: 2,
		});
		const nextId =
			next === "user"
				? user("next")
				: next === "assistant"
					? session.appendMessage(fauxAssistantMessage("next"))
					: undefined;
		const prepared = prepareCompaction(session.getBranch(), {
			enabled: true,
			reserveTokens: 16384,
			keepRecentTokens: 2,
		});
		expect(prepared?.firstKeptEntryId).toBe(nextId ?? assistantId);
		expect(prepared?.isSplitTurn).toBe(next !== "user");
	},
);
