/**
 * djb ai — sync endpoint, running inside Supabase as an edge function.
 *
 * This is the same protocol as `worker/api/index.js`, deployed where the data already
 * lives. Two reasons the edge function exists at all:
 *
 *  1. It removes a hop. The phone talks to the database's own edge instead of to a
 *     third-party relay that then talks to the database.
 *  2. It removes a second account to maintain. The worker on Vercel still works and the
 *     app does not care which is behind the URL — both speak the same JSON.
 *
 * Routes (the function sees them as suffixes, because Supabase prefixes /functions/v1/djb):
 *   GET  /sync?space=...            -> {rev, files, empty?}
 *   POST /sync                      -> compare-and-swap push
 *   GET  /sync/history?space=...    -> revision list, newest first
 *   GET  /sync/at?space=...&rev=N   -> one old revision, for rollback
 *   GET  /health                    -> readiness and which store is live
 *   POST /task                      -> one text task, same contract as the worker
 *
 * Auth: a shared bearer token, checked here. `verify_jwt` is off because the token is not
 * a Supabase user JWT — it is the user's own worker secret, and it must never be a key
 * with database rights. The service key stays in this function's environment and is never
 * sent to the phone.
 *
 * Conflict rule: every push names the revision it edited. The decision runs inside the
 * `djb_push` SQL function, under a row lock, so two phones pushing in the same instant
 * serialise instead of both believing they won.
 */

const SUPABASE_URL = (Deno.env.get("SUPABASE_URL") ?? "").replace(/\/$/, "");
const SERVICE_KEY = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY") ?? "";
const TOKEN = Deno.env.get("WORKER_TOKEN") ?? "";

const MAX_FILES = 64;
const MAX_BYTES = 1_500_000;

const CORS = {
  "access-control-allow-origin": "*",
  "access-control-allow-headers": "authorization,content-type",
  "access-control-allow-methods": "GET,POST,OPTIONS",
};

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "content-type": "application/json; charset=utf-8", ...CORS },
  });
}

/** Spaces are user-chosen namespaces; anything else never reaches SQL. */
function cleanSpace(raw: string | null): string | null {
  const s = (raw ?? "").trim();
  return /^[A-Za-z0-9_-]{1,64}$/.test(s) ? s : null;
}

async function rest(path: string, init: RequestInit = {}): Promise<Response> {
  return await fetch(`${SUPABASE_URL}/rest/v1/${path}`, {
    ...init,
    headers: {
      apikey: SERVICE_KEY,
      authorization: `Bearer ${SERVICE_KEY}`,
      "content-type": "application/json",
      ...(init.headers ?? {}),
    },
  });
}

async function rpcPush(
  space: string,
  baseRev: number | null,
  device: string,
  files: Record<string, unknown>,
): Promise<{ error?: string; rev?: number; files?: Record<string, unknown> }> {
  const res = await fetch(`${SUPABASE_URL}/rest/v1/rpc/djb_push`, {
    method: "POST",
    headers: {
      apikey: SERVICE_KEY,
      authorization: `Bearer ${SERVICE_KEY}`,
      "content-type": "application/json",
    },
    body: JSON.stringify({
      p_space: space,
      p_base_rev: baseRev,
      p_device: device,
      p_files: files,
    }),
  });
  if (!res.ok) throw new Error(`rpc ${res.status}: ${(await res.text()).slice(0, 200)}`);
  return await res.json();
}

/**
 * One text task, answered by whatever OpenAI-compatible endpoint is configured.
 * Deliberately one turn and no tools: a server nobody is watching must not act.
 */
async function runTask(task: string, allowNet: boolean) {
  const apiKey = Deno.env.get("OPENAI_API_KEY") ?? "";
  const base = (Deno.env.get("OPENAI_BASE_URL") ?? "https://api.openai.com/v1").replace(/\/$/, "");
  const model = Deno.env.get("MODEL") ?? "gpt-4o-mini";

  if (!apiKey) {
    return {
      answer: "العامل جاهز لكن لا يوجد مفتاح موديل مضبوط (OPENAI_API_KEY).",
      steps: 0,
      degraded: true,
    };
  }

  const res = await fetch(`${base}/chat/completions`, {
    method: "POST",
    headers: { authorization: `Bearer ${apiKey}`, "content-type": "application/json" },
    body: JSON.stringify({
      model,
      messages: [
        {
          role: "system",
          content:
            "أنت عامل خلفي لوكيل أندرويد. نفّذ المهمة النصية وأعد نتيجة موجزة وعملية بالعربية. " +
            (allowNet ? "يمكنك الاستفادة من معرفتك الحالية." : "لا تفترض وصولًا للإنترنت."),
        },
        { role: "user", content: task },
      ],
      temperature: 0.3,
    }),
  });

  if (!res.ok) {
    return { answer: `فشل الموديل: ${res.status} ${(await res.text()).slice(0, 300)}`, steps: 0, degraded: true };
  }
  const body = await res.json();
  return {
    answer: body.choices?.[0]?.message?.content ?? "(بلا إجابة)",
    steps: 1,
    model,
  };
}

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: CORS });

  const url = new URL(req.url);
  const path = url.pathname;

  if (path.endsWith("/health")) {
    return json({
      ok: true,
      service: "djb-sync-edge",
      storage: "supabase",
      model_configured: Boolean(Deno.env.get("OPENAI_API_KEY")),
      auth_required: Boolean(TOKEN),
      at: new Date().toISOString(),
    });
  }

  const auth = req.headers.get("authorization") ?? "";
  if (!TOKEN || auth !== `Bearer ${TOKEN}`) {
    return json({ error: "unauthorized", hint: "اضبط WORKER_TOKEN وأرسله" }, 401);
  }

  try {
    if (path.endsWith("/sync/history") && req.method === "GET") {
      const space = cleanSpace(url.searchParams.get("space"));
      if (!space) return json({ error: "space مطلوب" }, 400);
      const limit = Math.min(Number(url.searchParams.get("limit")) || 20, 100);
      const res = await rest(
        `djb_space_history?space_id=eq.${encodeURIComponent(space)}` +
          `&select=rev,device,created_at,files&order=created_at.desc&limit=${limit}`,
      );
      const rows = res.ok ? await res.json() : [];
      return json({
        space,
        revisions: (rows as Array<Record<string, unknown>>).map((r) => ({
          rev: r.rev,
          device: r.device,
          created_at: r.created_at,
          files: Object.keys((r.files as Record<string, unknown>) ?? {}),
        })),
      });
    }

    if (path.endsWith("/sync/at") && req.method === "GET") {
      const space = cleanSpace(url.searchParams.get("space"));
      const rev = Number(url.searchParams.get("rev"));
      if (!space || !Number.isFinite(rev)) return json({ error: "space و rev مطلوبان" }, 400);
      const res = await rest(
        `djb_space_history?space_id=eq.${encodeURIComponent(space)}&rev=eq.${rev}&select=files,device`,
      );
      const rows = res.ok ? await res.json() : [];
      if (!Array.isArray(rows) || rows.length === 0) return json({ error: "لا توجد هذه النسخة" }, 404);
      const row = rows[0] as Record<string, unknown>;
      return json({ rev, files: row.files, device: row.device });
    }

    if (path.endsWith("/sync") && req.method === "GET") {
      const space = cleanSpace(url.searchParams.get("space"));
      if (!space) return json({ error: "space مطلوب" }, 400);
      const res = await rest(
        `djb_space?space_id=eq.${encodeURIComponent(space)}&select=rev,files,updated_at`,
      );
      const rows = res.ok ? await res.json() : [];
      if (!Array.isArray(rows) || rows.length === 0) return json({ empty: true, rev: 0, files: {} });
      const row = rows[0] as Record<string, unknown>;
      return json({ rev: row.rev, files: row.files, updated_at: row.updated_at });
    }

    if (path.endsWith("/sync") && req.method === "POST") {
      const body = await req.json().catch(() => null) as Record<string, unknown> | null;
      if (!body) return json({ error: "invalid json" }, 400);

      const space = cleanSpace(body.space as string | null);
      if (!space) return json({ error: "space مطلوب" }, 400);

      const files = body.files;
      if (!files || typeof files !== "object" || Array.isArray(files)) {
        return json({ error: "files مطلوب" }, 400);
      }
      const names = Object.keys(files as Record<string, unknown>);
      if (names.length > MAX_FILES) return json({ error: `أكثر من ${MAX_FILES} ملف` }, 413);
      if (JSON.stringify(files).length > MAX_BYTES) return json({ error: "الحمولة أكبر من الحد" }, 413);

      const rawBase = body.base_rev;
      const baseRev = rawBase === null || rawBase === undefined ? null : Number(rawBase);
      if (baseRev !== null && !Number.isFinite(baseRev)) return json({ error: "base_rev غير صالح" }, 400);
      const device = String(body.device ?? "unknown").slice(0, 64);

      const out = await rpcPush(space, baseRev, device, files as Record<string, unknown>);
      if (out.error === "stale") {
        return json({ error: "stale", rev: out.rev, hint: "سحب ثم دمج ثم إعادة المحاولة" }, 409);
      }
      if (out.error) return json({ error: out.error }, 400);

      return json({
        ok: true,
        rev: out.rev,
        storage: "supabase",
        files: Object.keys(out.files ?? {}).length,
        written: names.length,
        at: new Date().toISOString(),
      });
    }

    if (path.endsWith("/task") && req.method === "POST") {
      const body = await req.json().catch(() => null) as Record<string, unknown> | null;
      const task = String(body?.task ?? "").trim();
      if (!task) return json({ error: "task مطلوبة" }, 400);
      const result = await runTask(task, body?.allow_net !== false);
      return json({ id: `t_${Date.now().toString(36)}`, ...result });
    }

    return json({ error: "not found", path }, 404);
  } catch (e) {
    return json({ error: String((e as Error).message ?? e) }, 500);
  }
});
