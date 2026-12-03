import { accessTokenFromEnv, qodercliAuth, query } from "@qodercn-ai/qodercn-agent-sdk";

// A personal access token identifies one Qoder user. Without one the probe falls back to the
// login state of the deployment account, which is how the operator's own models are read.
const auth = process.env.QODERCN_PERSONAL_ACCESS_TOKEN ? accessTokenFromEnv() : qodercliAuth();

let releaseInput;
async function* noPrompt() {
  await new Promise((resolve) => { releaseInput = resolve; });
}

const session = query({
  prompt: noPrompt(),
  options: { auth, settingSources: [], tools: [], skills: [],
    strictMcpConfig: true, mcpServers: {}, persistSession: false,
    pathToQoderCLIExecutable: "/usr/local/bin/qoderclicn", proxy: process.env.HTTPS_PROXY },
});
let phase = "initialize";
const timeout = setTimeout(() => {
  console.error(`Qoder metadata timed out during ${phase}`);
  releaseInput?.();
  session.close();
  process.exit(1);
}, 20_000);
try {
  await session.initializationResult();
  phase = "read";
  const [models, usage] = await Promise.all([session.getAvailableModels(), session.getUsageInfo()]);
  const creditBuckets = [];
  for (const [kind, bucket, total] of [
    ["plan", usage?.userQuota, usage?.userQuota?.total],
    ["addon", usage?.addOnQuota, usage?.addOnQuota?.total],
    ["organization", usage?.orgResourcePackage, usage?.orgResourcePackage?.cap],
  ]) {
    if (bucket?.available !== false && Number.isFinite(bucket?.remaining) && bucket.remaining >= 0) {
      creditBuckets.push({ kind, remaining: bucket.remaining, total: Number.isFinite(total) ? total : null });
    }
  }
  const payload = JSON.stringify({
    models: models.map((model) => ({ id: model.value, name: model.displayName, available: model.isEnabled,
      creditMultiplier: Number.isFinite(model.priceFactor) && model.priceFactor >= 0 ? model.priceFactor : null })),
    creditBuckets,
  });
  await new Promise((resolve) => process.stdout.write(`${payload}\n`, resolve));
} catch {
  console.error(`Qoder metadata failed during ${phase}`);
  process.exitCode = 1;
} finally {
  phase = "close";
  releaseInput?.();
  await session.close();
  clearTimeout(timeout);
}
process.exit(process.exitCode ?? 0);
