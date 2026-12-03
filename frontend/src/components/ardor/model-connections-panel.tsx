"use client";

import { useEffect, useState } from "react";
import { KeyRound, Link2, RefreshCw, Unlink } from "lucide-react";

import { api } from "@/lib/api";
import { useLocale } from "@/lib/locale";

export type ModelConnection = {
  source: string;
  status: string;
  accountLabel: string | null;
  region: string;
  connected: boolean;
  planUsage: boolean;
  lastError: string | null;
  credentialExpiresAt: number | null;
};

type AuthorizationStart = { authorizationUrl: string; partnerClient: boolean; message: string };

async function fetchConnections(): Promise<ModelConnection[]> {
  try {
    const items = await api<ModelConnection[]>("/api/model-connections");
    return Array.isArray(items) ? items : [];
  } catch {
    return [];
  }
}

/**
 * The user's own provider connections. Codex is connected through the provider's own
 * authorization page; Qoder only supports token access, so its token is entered here.
 */
export function ModelConnectionsPanel({ onChanged }: { onChanged?: () => void }) {
  const { t } = useLocale();
  const [connections, setConnections] = useState<ModelConnection[]>([]);
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState<string | null>(null);
  const [error, setError] = useState("");
  const [token, setToken] = useState("");
  const [region, setRegion] = useState("GLOBAL");

  useEffect(() => {
    let active = true;
    void fetchConnections().then((items) => {
      if (!active) return;
      setConnections(items);
      setLoading(false);
    });
    return () => { active = false; };
  }, []);

  const find = (source: string) => connections.find((item) => item.source === source);

  async function run(source: string, action: () => Promise<void>) {
    setBusy(source);
    setError("");
    try {
      await action();
      setConnections(await fetchConnections());
      onChanged?.();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : t("Could not complete the connection", "无法完成连接"));
    } finally {
      setBusy(null);
    }
  }

  function connectCodex() {
    void run("codex", async () => {
      const start = await api<AuthorizationStart>("/api/model-connections/codex/start", { method: "POST" });
      // The provider redirects back to Ardor, which reopens this dialog and reloads the catalog.
      window.location.href = start.authorizationUrl;
    });
  }

  function connectQoder() {
    void run("qoder", async () => {
      await api("/api/model-connections/qoder", {
        method: "POST",
        body: JSON.stringify({ token: token.trim(), region }),
      });
      setToken("");
    });
  }

  function disconnect(source: string) {
    void run(source, async () => {
      await api(`/api/model-connections/${source}`, { method: "DELETE" });
    });
  }

  function sync(source: string) {
    void run(source, async () => {
      await api(`/api/model-connections/${source}/sync`, { method: "POST" });
    });
  }

  if (loading) {
    return <p className="py-3 text-xs text-stone-400">{t("Loading connections…", "正在读取连接…")}</p>;
  }

  const codex = find("codex");
  const qoder = find("qoder");

  return <section aria-label={t("Account connections", "账号连接")} className="mb-4 rounded-2xl border border-stone-200 bg-[#fafaf9] p-4">
    <h3 className="text-sm font-semibold text-stone-800">{t("Account connections", "账号连接")}</h3>
    <p className="mt-1 text-xs text-stone-500">
      {t("Connect your own Codex or Qoder account. Only you can use the models and quota of your connection.",
        "连接你自己的 Codex 或 Qoder 账号。只有你能使用该连接的模型与额度。")}
    </p>
    {error && <p role="alert" className="mt-2 text-xs text-rose-700">{error}</p>}
    <div className="mt-3 space-y-2">
      <div className="flex flex-wrap items-center gap-2 rounded-xl border border-stone-200 bg-white px-3 py-2">
        <span className="text-xs font-medium text-stone-700">Codex</span>
        {codex?.connected ? <>
          <span className="text-xs text-stone-500">{codex.accountLabel ?? t("Connected", "已连接")}</span>
          {!codex.planUsage && <span className="rounded-full bg-amber-50 px-2 py-0.5 text-[10px] text-amber-700">
            {t("Subscription access not granted", "未授予订阅额度")}
          </span>}
          <button type="button" disabled={busy === "codex"} onClick={() => sync("codex")}
            className="ml-auto inline-flex items-center gap-1 rounded-lg border border-stone-200 px-2 py-1 text-[11px] text-stone-600 transition hover:bg-stone-50 disabled:opacity-40">
            <RefreshCw className="size-3" />{t("Sync", "同步")}
          </button>
          <button type="button" disabled={busy === "codex"} onClick={() => disconnect("codex")}
            className="inline-flex items-center gap-1 rounded-lg border border-stone-200 px-2 py-1 text-[11px] text-stone-600 transition hover:bg-stone-50 disabled:opacity-40">
            <Unlink className="size-3" />{t("Disconnect", "断开")}
          </button>
        </> : <button type="button" disabled={busy === "codex"} onClick={connectCodex}
          className="ml-auto inline-flex items-center gap-1 rounded-lg bg-[#4f7a68] px-3 py-1 text-[11px] font-medium text-white transition hover:bg-[#426653] disabled:opacity-40">
          <Link2 className="size-3" />{t("Connect Codex", "连接 Codex")}
        </button>}
        {codex?.lastError && <span className="w-full text-[11px] text-rose-600">{codex.lastError}</span>}
      </div>

      <div className="rounded-xl border border-stone-200 bg-white px-3 py-2">
        <div className="flex flex-wrap items-center gap-2">
          <span className="text-xs font-medium text-stone-700">Qoder</span>
          {qoder?.connected ? <>
            <span className="text-xs text-stone-500">{qoder.accountLabel ?? t("Connected", "已连接")}</span>
            <button type="button" disabled={busy === "qoder"} onClick={() => sync("qoder")}
              className="ml-auto inline-flex items-center gap-1 rounded-lg border border-stone-200 px-2 py-1 text-[11px] text-stone-600 transition hover:bg-stone-50 disabled:opacity-40">
              <RefreshCw className="size-3" />{t("Sync", "同步")}
            </button>
            <button type="button" disabled={busy === "qoder"} onClick={() => disconnect("qoder")}
              className="inline-flex items-center gap-1 rounded-lg border border-stone-200 px-2 py-1 text-[11px] text-stone-600 transition hover:bg-stone-50 disabled:opacity-40">
              <Unlink className="size-3" />{t("Disconnect", "断开")}
            </button>
          </> : <span className="ml-auto text-[11px] text-stone-400">
            {t("Qoder connects with a personal access token", "Qoder 使用个人访问令牌接入")}
          </span>}
          {qoder?.lastError && <span className="w-full text-[11px] text-rose-600">{qoder.lastError}</span>}
        </div>
        {!qoder?.connected && <div className="mt-2 flex flex-wrap items-center gap-2">
          <label className="sr-only" htmlFor="ardor-qoder-token">{t("Qoder personal access token", "Qoder 个人访问令牌")}</label>
          <input id="ardor-qoder-token" type="password" value={token} onChange={(event) => setToken(event.target.value)}
            placeholder={t("Personal access token", "个人访问令牌")}
            className="min-w-0 flex-1 rounded-lg border border-stone-200 px-2 py-1 text-[11px] text-stone-700 outline-none focus:border-stone-300" />
          <label className="sr-only" htmlFor="ardor-qoder-region">{t("Qoder region", "Qoder 区域")}</label>
          <select id="ardor-qoder-region" value={region} onChange={(event) => setRegion(event.target.value)}
            className="rounded-lg border border-stone-200 px-2 py-1 text-[11px] text-stone-700">
            <option value="GLOBAL">{t("Global", "国际版")}</option>
            <option value="CN">{t("China", "国内版")}</option>
          </select>
          <button type="button" disabled={busy === "qoder" || token.trim().length === 0} onClick={connectQoder}
            className="inline-flex items-center gap-1 rounded-lg bg-[#4f7a68] px-3 py-1 text-[11px] font-medium text-white transition hover:bg-[#426653] disabled:opacity-40">
            <KeyRound className="size-3" />{t("Connect Qoder", "连接 Qoder")}
          </button>
        </div>}
      </div>
    </div>
  </section>;
}
