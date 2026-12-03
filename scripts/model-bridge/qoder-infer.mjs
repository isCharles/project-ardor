import { accessTokenFromEnv, query } from "@qodercn-ai/qodercn-agent-sdk";

// One-shot inference for a single Qoder user. The personal access token arrives in the
// environment of this container and is never written to disk. The prompt arrives on standard
// input, because the container command ends at the script path and carries no argument.
async function readPrompt() {
  const chunks = [];
  for await (const chunk of process.stdin) chunks.push(chunk);
  return Buffer.concat(chunks).toString("utf8");
}

const prompt = (await readPrompt()).trim();
if (!prompt) {
  console.error("Qoder inference needs a prompt");
  process.exit(2);
}
const model = process.env.ARDOR_QODER_MODEL || "";
const auth = accessTokenFromEnv();

const session = query({
  prompt,
  options: {
    auth,
    ...(model ? { model } : {}),
    settingSources: [], tools: [], skills: [],
    strictMcpConfig: true, mcpServers: {}, persistSession: false,
    pathToQoderCLIExecutable: "/usr/local/bin/qoderclicn", proxy: process.env.HTTPS_PROXY,
  },
});

let outcome = null;
try {
  for await (const message of session) {
    if (message.type === "result") outcome = message;
  }
} catch {
  process.exitCode = 1;
} finally {
  try { await session.close(); } catch { /* the CLI is already gone */ }
}

if (!outcome) {
  console.error("Qoder inference did not finish");
  process.exit(process.exitCode ?? 1);
}
if (outcome.subtype !== "success" || outcome.is_error) {
  console.error(`Qoder inference failed: ${outcome.subtype}`);
  process.exit(3);
}
const usage = outcome.usage || null;
const payload = JSON.stringify({
  result: outcome.result || "",
  usage: usage && Number.isFinite(usage.input_tokens) && Number.isFinite(usage.output_tokens)
    ? { input_tokens: usage.input_tokens, output_tokens: usage.output_tokens } : null,
});
await new Promise((resolve) => process.stdout.write(`${payload}\n`, resolve));
process.exit(0);
