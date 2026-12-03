import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import { setTimeout as delay } from "node:timers/promises";

if (process.env.ARDOR_ACCEPTANCE_DISPOSABLE_DB !== "true") {
    throw new Error("Use only an isolated, disposable candidate database");
}
const base = new URL(process.env.ARDOR_CANDIDATE_URL);
assert.ok(["localhost", "127.0.0.1"].includes(base.hostname));
const model = process.argv[2];
const chat = process.argv[3] === "--chat";
assert.ok(process.argv.length === 3 || (process.argv.length === 4 && chat));
assert.ok(["workbuddy", "codex", "qoder"].includes(model));
const apiKey = process.env.ARDOR_BRIDGE_TOKEN;
assert.ok(apiKey, "Set the dedicated bridge token securely in the environment");

const cookies = new Map();
async function request(path, method = "GET", body, expected = 200, accept = "application/json") {
    const headers = { Accept: accept };
    if (method !== "GET") {
        const csrf = await request("/api/auth/csrf");
        headers[csrf.headerName] = csrf.token;
        headers["Content-Type"] = "application/json";
    }
    headers.Cookie = [...cookies.values()].join("; ");
    const response = await fetch(new URL(path, base), {
        method, headers, body: body === undefined ? undefined : JSON.stringify(body),
        signal: AbortSignal.timeout(120_000),
    });
    for (const cookie of response.headers.getSetCookie()) {
        const pair = cookie.split(";", 1)[0];
        cookies.set(pair.split("=", 1)[0], pair);
    }
    assert.equal(response.status, expected, `${method} ${path}: HTTP ${response.status}`);
    const raw = await response.text();
    return accept === "text/event-stream" ? raw : raw ? JSON.parse(raw) : null;
}

const id = randomUUID();
await request("/api/auth/register", "POST", {
    email: `bridge-${id}@ardor.invalid`, password: `Fixture-${id}!`, displayName: "Bridge fixture",
}, 201);
const config = { provider: "OPENAI_COMPATIBLE", baseUrl: "https://ardor-local.invalid/v1", model, apiKey };
const probe = await request("/api/settings/llm/test", "POST", config);
assert.ok(probe.model.startsWith(model + "/"), "Unexpected provider identity");
if (model === "workbuddy") assert.equal(probe.model, "workbuddy/hy4flash-free");
await request("/api/settings/llm", "PUT", config);
if (chat) {
    const options = await request("/api/agent/models");
    const selected = options.find((option) => option.id === "PRIMARY");
    assert.ok(selected?.available && selected.textOnly, "Local route is unavailable for text chat");
    const requestId = randomUUID();
    const marker = "ARDOR-" + randomUUID().slice(0, 8).toUpperCase();
    const raw = await request("/api/agent/messages/stream", "POST", {
        requestId, reasoningDepth: "AUTO", modelChoice: selected.id,
        message: "Reply with only this code, without punctuation: " + marker,
    }, 200, "text/event-stream");
    const events = raw.replaceAll("\r\n", "\n").trim().split("\n\n").flatMap((frame) => {
        const data = frame.split("\n").filter((line) => line.startsWith("data:"))
            .map((line) => line.slice(5).trimStart()).join("\n");
        return data ? [JSON.parse(data)] : [];
    });
    const failure = events.find((event) => event.type === "error");
    assert.ok(!failure, "Chat failed: " + (failure?.errorCode ?? "unknown"));
    assert.ok(!events.some((event) => event.type.startsWith("tool_") || event.type === "confirm"),
        "Text-only chat invoked a business tool");
    const answer = events.findLast((event) => event.type === "done");
    assert.ok(answer?.messageId && answer.content.trim() === marker, "Expected completed fixture response");
    const run = await request("/api/agent/runs/" + requestId);
    assert.equal(run.status, "COMPLETED");
    assert.equal(run.assistantMessageId, answer.messageId);
    console.log(JSON.stringify({ model: probe.model, modelChoice: selected.id, requestId,
        conversationId: answer.conversationId, status: run.status }));
    process.exit(0);
}
const opportunity = await request("/api/opportunities", "POST", {
    company: "Fictional Orbit Workshop", targetRole: "Backend Developer",
}, 201);
const submitted = await request("/api/interview-recaps", "POST", {
    content: "We discussed how an outbox and idempotency keys handle retryable payment events. "
        + "I explained the atomic database write but initially omitted consumer deduplication. "
        + "The interviewer then asked how reconciliation catches stuck deliveries.",
    jobOpportunityId: opportunity.id,
}, 202);
const draftPath = `/api/interview-recaps/drafts/${submitted.jobId}`;
async function until(read, describe) {
    const deadline = Date.now() + 150_000;
    do {
        const result = await read();
        if (result) return result;
        await delay(1000);
    } while (Date.now() < deadline);
    throw new Error(describe + " timed out");
}
const draft = await until(async () => {
    const jobs = await request("/api/interview-recaps/jobs");
    const job = jobs.find((entry) => entry.jobId === submitted.jobId);
    if (job?.status === "FAILED") throw new Error("Minutes job failed: " + job.errorCode);
    return job?.status === "COMPLETED" ? request(draftPath) : null;
}, "Minutes job");
assert.ok(draft.minutes);
await request(draftPath + "/confirm", "POST", { revision: draft.revision, requestId: randomUUID() });
const review = await until(async () => {
    const current = await request(draftPath);
    const latest = current.reviews[0];
    if (latest?.status === "FAILED") throw new Error("Review job failed");
    return latest?.status === "COMPLETED" && latest.recapId ? latest : null;
}, "Review job");
const recap = await request(`/api/interview-recaps/${review.recapId}`);
assert.equal(recap.jobOpportunityId, opportunity.id);
assert.ok(recap.questions.length > 0);
console.log(JSON.stringify({ model: probe.model, recapId: review.recapId, questions: recap.questions.length }));
