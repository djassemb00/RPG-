/**
 * djb ai — cloud worker.
 *
 * One file, no dependencies. It exists so the phone can do three things it cannot do
 * alone: run a task while it sleeps, remember across devices, and reach the internet
 * without spending its own connection.
 *
 * POST /task   {"task": "...", "allow_net": true}    -> runs, returns {id, answer, steps}
 * GET  /sync?space=...                               -> {rev, files, empty?}
 * POST /sync   {space, base_rev, device, files}       -> compare-and-swap push
 * GET  /sync/history?space=...&limit=20               -> revisions, newest first
 * GET  /sync/at?space=...&rev=N                       -> one old revision, for rollback
 * GET  /health                                       -> readiness + which storage is live
 *
 * Sync is per-FILE compare-and-swap, not one snapshot blob. The first version replaced
 * the whole snapshot on every push, so a phone that had been offline for a week would
 * overwrite the newer learning of the phone next to it. Now every push names the revision
 * it edited (`base_rev`); the server refuses if the space has moved on, hands back the
 * current revision, and the phone merges and retries. A refusal is a feature: it is the
 * only way two phones can both be right.
 *
 * Storage: Supabase REST when SUPABASE_URL + SUPABASE_SERVICE_KEY are set, otherwise an
 * in-memory map. In-memory is honest for a demo and loses data on redeploy, so /health
 * reports which backend is live and the phone never has to guess.
 *
 * Auth: WORKER_TOKEN must arrive as `Authorization: Bearer <token>`. With no token the
 * worker refuses every task rather than running open to the internet.
 */
import http from "node:http";

const PORT = process.env.PORT || 3000;
const TOKEN = process.env.WORKER_TOKEN || "";
const SUPABASE_URL = (process.env.SUPABASE_URL || "").replace(/\/$/, "");
const SUPABASE_KEY = process.env.SUPABASE_SERVICE_KEY || "";
const TABLE = process.env.SUPABASE_TABLE || "djb_space";
const HISTORY = process.env.SUPABASE_HISTORY || "djb_space_history";
/** Cap per push so one runaway file cannot fill the free tier. */
const MAX_FILES = 64;
const MAX_BYTES = 1_500_000;

const memory = new Map();
const cloudEnabled = Boolean(SUPABASE_URL && SUPABASE_KEY);

function send(res, status, body) {
  const payload = typeof body === "string" ? body : JSON.stringify(body);
  res.writeHead(status, {
    "content-type": "application/json; charset=utf-8",
    "access-control-allow-origin": "*",
    "access-control-allow-headers": "authorization,content-type",
    "access-control-allow-methods": "GET,POST,OPTIONS",
  });
  res.end(payload);
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    let data = "";
    req.on("data", (chunk) => {
      data += chunk;
      if (data.length > 2_000_000) reject(new Error("payload too large"));
    });
    req.on("end", () => {
      try {
        resolve(data ? JSON.parse(data) : {});
      } catch {
        reject(new Error("invalid json"));
      }
    });
    req.on("error", reject);
  });
}

async function supabase(method, path, body) {
  const res = await fetch(`${SUPABASE_URL}/rest/v1/${path}`, {
    method,
    headers: {
      apikey: SUPABASE_KEY,
      authorization: `Bearer ${SUPABASE_KEY}`,
      "content-type": "application/json",
      prefer: "resolution=merge-duplicates,return=representation",
    },
    body: body ? JSON.stringify(body) : undefined,
  });
  if (!res.ok) throw new Error(`supabase ${res.status}: ${(await res.text()).slice(0, 200)}`);
  return res.status === 204 ? null : res.json();
}

/**
 * Calls the djb_push SQL function, which does the compare-and-swap inside a row lock.
 *
 * Doing this in Postgres rather than in JS is not a style choice: two phones pushing at
 * the same instant must serialise on the row, and a read-then-write here would let both
 * of them read rev 7 and both believe they won.
 */
async function rpcPush(space, baseRev, device, files) {
  const res = await fetch(`${SUPABASE_URL}/rest/v1/rpc/djb_push`, {
    method: "POST",
    headers: {
      apikey: SUPABASE_KEY,
      authorization: `Bearer ${SUPABASE_KEY}`,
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
  return res.json();
}

/**
 * The task runner. Answered by the same kind of model the phone uses so behaviour stays
 * consistent. Deliberately one turn and no tool calls: a server with shell access and no
 * human watching is a liability, and the phone already owns device control.
 */
async function runTask(task, allowNet) {
  const apiKey = process.env.OPENAI_API_KEY || "";
  const base = (process.env.OPENAI_BASE_URL || "https://api.openai.com/v1").replace(/\/$/, "");
  const model = process.env.MODEL || "gpt-4o-mini";

  if (!apiKey) {
    return {
      answer: "العامل السحابي جاهز لكن لا يوجد مفتاح موديل مضبوط (OPENAI_API_KEY).",
      steps: 0,
      degraded: true,
    };
  }

  const system =
    "أنت عامل خلفي لوكيل أندرويد. نفّذ المهمة النصية وأعد نتيجة موجزة وعملية بالعربية. " +
    (allowNet ? "يمكنك الاستفادة من معرفتك الحالية." : "لا تفترض وصولًا للإنترنت.");

  const res = await fetch(`${base}/chat/completions`, {
    method: "POST",
    headers: { authorization: `Bearer ${apiKey}`, "content-type": "application/json" },
    body: JSON.stringify({
      model,
      messages: [
        { role: "system", content: system },
        { role: "user", content: task },
      ],
      temperature: 0.3,
    }),
  });

  if (!res.ok) {
    const text = (await res.text()).slice(0, 300);
    return { answer: `فشل الموديل: ${res.status} ${text}`, steps: 0, degraded: true };
  }

  const json = await res.json();
  return {
    answer: json.choices?.[0]?.message?.content ?? "(بلا إجابة)",
    steps: 1,
    model,
  };
}

/** Spaces are user-named namespaces; keep them filesystem- and SQL-safe. */
function cleanSpace(raw) {
  const s = String(raw || "").trim();
  return /^[A-Za-z0-9_-]{1,64}$/.test(s) ? s : null;
}

const localSpaces = new Map(); // fallback when Supabase is not configured
const localHistory = new Map(); // space -> [{rev, files, device, created_at}]

async function loadSpace(space) {
  if (!cloudEnabled) return localSpaces.get(space) || null;
  const rows = await supabase(
    "GET",
    `${TABLE}?space_id=eq.${encodeURIComponent(space)}&select=rev,files,updated_at`,
  );
  return rows?.[0] || null;
}

async function saveSpace(space, rev, files, device) {
  if (!cloudEnabled) {
    localSpaces.set(space, { rev, files, device, updated_at: new Date().toISOString() });
    return;
  }
  await supabase("POST", `${TABLE}?on_conflict=space_id`, [
    { space_id: space, rev, files, device, updated_at: new Date().toISOString() },
  ]);
}

async function saveHistory(space, rev, files, device) {
  if (!cloudEnabled) {
    // Keep the fallback identical in behaviour to Supabase: a demo that cannot roll back
    // would make the rollback path untested exactly where it is easiest to test.
    const list = localHistory.get(space) || [];
    list.push({ rev, files, device, created_at: new Date().toISOString() });
    localHistory.set(space, list.slice(-100));
    return;
  }
  await supabase("POST", `${HISTORY}?on_conflict=space_id,rev`, [
    { space_id: space, rev, files, device },
  ]);
}

async function historyOf(space, limit) {
  if (!cloudEnabled) {
    return (localHistory.get(space) || []).slice().reverse().slice(0, limit);
  }
  const rows = await supabase(
    "GET",
    `${HISTORY}?space_id=eq.${encodeURIComponent(space)}&select=rev,device,created_at,files` +
      `&order=created_at.desc&limit=${limit}`,
  );
  return rows || [];
}

async function historyAt(space, rev) {
  if (!cloudEnabled) {
    return (localHistory.get(space) || []).filter((r) => Number(r.rev) === rev);
  }
  const rows = await supabase(
    "GET",
    `${HISTORY}?space_id=eq.${encodeURIComponent(space)}&rev=eq.${rev}&select=files,device`,
  );
  return rows || [];
}

const server = http.createServer(async (req, res) => {
  if (req.method === "OPTIONS") return send(res, 204, "");

  const url = new URL(req.url, `http://localhost:${PORT}`);

  if (url.pathname === "/health") {
    return send(res, 200, {
      ok: true,
      service: "djb-ai-worker",
      storage: cloudEnabled ? "supabase" : "memory",
      model_configured: Boolean(process.env.OPENAI_API_KEY),
      auth_required: Boolean(TOKEN),
      at: new Date().toISOString(),
    });
  }

  const auth = req.headers.authorization || "";
  if (!TOKEN || auth !== `Bearer ${TOKEN}`) {
    return send(res, 401, { error: "unauthorized", hint: "اضبط WORKER_TOKEN وأرسله" });
  }

  try {
    if (url.pathname === "/task" && req.method === "POST") {
      const body = await readBody(req);
      const task = String(body.task || "").trim();
      if (!task) return send(res, 400, { error: "task مطلوبة" });
      const result = await runTask(task, body.allow_net !== false);
      const id = `t_${Date.now().toString(36)}`;
      return send(res, 200, { id, ...result });
    }

    if (url.pathname === "/sync" && req.method === "GET") {
      const space = cleanSpace(url.searchParams.get("space"));
      if (!space) return send(res, 400, { error: "space مطلوب" });
      const current = await loadSpace(space);
      if (!current) return send(res, 200, { empty: true, rev: 0, files: {} });
      return send(res, 200, { rev: current.rev, files: current.files, updated_at: current.updated_at });
    }

    if (url.pathname === "/sync/history" && req.method === "GET") {
      const space = cleanSpace(url.searchParams.get("space"));
      if (!space) return send(res, 400, { error: "space مطلوب" });
      const limit = Math.min(Number(url.searchParams.get("limit")) || 20, 100);
      const rows = await historyOf(space, limit);
      return send(res, 200, {
        space,
        revisions: rows.map((r) => ({
          rev: r.rev,
          device: r.device,
          created_at: r.created_at,
          files: Object.keys(r.files || {}),
        })),
      });
    }

    if (url.pathname === "/sync/at" && req.method === "GET") {
      const space = cleanSpace(url.searchParams.get("space"));
      const rev = Number(url.searchParams.get("rev"));
      if (!space || !Number.isFinite(rev)) return send(res, 400, { error: "space و rev مطلوبان" });
      const rows = await historyAt(space, rev);
      if (!rows.length) return send(res, 404, { error: "لا توجد هذه النسخة" });
      return send(res, 200, { rev, files: rows[0].files, device: rows[0].device });
    }

    if (url.pathname === "/sync" && req.method === "POST") {
      const body = await readBody(req);
      const space = cleanSpace(body.space);
      if (!space) return send(res, 400, { error: "space مطلوب" });

      const files = body.files && typeof body.files === "object" ? body.files : null;
      if (!files) return send(res, 400, { error: "files مطلوب" });
      const names = Object.keys(files);
      if (names.length > MAX_FILES) return send(res, 413, { error: `أكثر من ${MAX_FILES} ملف` });
      if (JSON.stringify(files).length > MAX_BYTES) {
        return send(res, 413, { error: "الحمولة أكبر من الحد" });
      }

      const baseRev = Number.isFinite(Number(body.base_rev)) ? Number(body.base_rev) : null;
      const device = String(body.device || "unknown").slice(0, 64);

      // Supabase path: the decision lives in Postgres, under the row lock.
      if (cloudEnabled) {
        const out = await rpcPush(space, baseRev, device, files);
        if (out.error === "stale") {
          return send(res, 409, { error: "stale", rev: out.rev, hint: "سحب ثم دمج ثم إعادة المحاولة" });
        }
        if (out.error) return send(res, 400, { error: out.error });
        return send(res, 200, {
          ok: true,
          rev: out.rev,
          storage: "supabase",
          files: Object.keys(out.files || {}).length,
          written: names.length,
          at: new Date().toISOString(),
        });
      }

      // In-memory fallback: same rules, so the two paths cannot drift apart in behaviour.
      const current = await loadSpace(space);
      const currentRev = current ? Number(current.rev) : 0;
      if (baseRev === null && currentRev !== 0) {
        return send(res, 409, {
          error: "stale",
          rev: currentRev,
          hint: "الفضاء ليس فارغًا — اسحب أولًا ثم ادمج",
        });
      }
      if (baseRev !== null && baseRev !== currentRev) {
        return send(res, 409, { error: "stale", rev: currentRev, hint: "سحب ثم دمج ثم إعادة المحاولة" });
      }
      const merged = { ...(current?.files || {}) };
      for (const [name, value] of Object.entries(files)) {
        if (value === null || value === undefined) delete merged[name];
        else merged[name] = value;
      }
      const rev = currentRev + 1;
      await saveSpace(space, rev, merged, device);
      await saveHistory(space, rev, merged, device);
      return send(res, 200, {
        ok: true,
        rev,
        storage: "memory",
        files: Object.keys(merged).length,
        written: names.length,
        at: new Date().toISOString(),
      });
    }

    return send(res, 404, { error: "not found" });
  } catch (e) {
    return send(res, 500, { error: String(e.message || e) });
  }
});

server.listen(PORT, "0.0.0.0", () => {
  console.log(`djb-ai-worker listening on 0.0.0.0:${PORT} storage=${cloudEnabled ? "supabase" : "memory"}`);
});
