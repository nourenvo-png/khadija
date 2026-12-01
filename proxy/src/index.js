// Khadija proxy: holds the Gemini API key, checks the app token, and enforces a daily
// per-device allowance. The app never sees the Gemini key.
//
// Secrets (set with `npx wrangler secret put NAME`, never in this file):
//   GEMINI_API_KEY  Google AI Studio key
//   APP_TOKEN       long random string; the same value is typed into the app's Settings
//   EXPORT_TOKEN    optional; lets the project owner download opt-in feedback (GET /feedback/export)
// Vars (wrangler.toml): DAILY_LIMIT, GEMINI_MODEL
// KV binding: RATE (daily counters, and opt-in feedback under fb: keys, kept 180 days)

const MAX_SYSTEM_CHARS = 20000;
const MAX_MESSAGES = 40;
const MAX_TEXT_CHARS = 4000;

function json(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "content-type": "application/json; charset=utf-8", "cache-control": "no-store" },
  });
}

// Constant-time comparison so the token cannot be guessed byte by byte from timing.
function sameToken(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

export function validate(body) {
  if (!body || typeof body !== "object") return "body must be a JSON object";
  if (typeof body.system !== "string" || body.system.length > MAX_SYSTEM_CHARS) return "bad system";
  if (!Array.isArray(body.messages) || body.messages.length === 0 || body.messages.length > MAX_MESSAGES) return "bad messages";
  for (const m of body.messages) {
    if (!m || (m.role !== "user" && m.role !== "assistant")) return "bad role";
    if (typeof m.text !== "string" || !m.text.trim() || m.text.length > MAX_TEXT_CHARS) return "bad text";
  }
  if (body.messages[body.messages.length - 1].role !== "user") return "last message must be from the user";
  return null;
}

export function validateFeedback(body) {
  if (!body || typeof body !== "object") return "body must be a JSON object";
  if (body.rating !== "up" && body.rating !== "down") return "bad rating";
  if (!Array.isArray(body.items) || body.items.length === 0 || body.items.length > 8) return "bad items";
  for (const m of body.items) {
    if (!m || (m.role !== "user" && m.role !== "assistant")) return "bad role";
    if (typeof m.text !== "string" || m.text.length > 2000) return "bad text";
  }
  return null;
}

async function feedback(request, env, device) {
  let body;
  try { body = await request.json(); } catch { return json({ error: "bad_json" }, 400); }
  const problem = validateFeedback(body);
  if (problem) return json({ error: "bad_request", detail: problem }, 400);
  const day = new Date().toISOString().slice(0, 10);
  const countKey = `fbcount:${device}:${day}`;
  const used = parseInt((await env.RATE.get(countKey)) || "0", 10);
  if (used >= 20) return json({ error: "quota" }, 429);
  const record = {
    day, rating: body.rating, provider: String(body.provider || "").slice(0, 16),
    app_version: String(body.app_version || "").slice(0, 32), items: body.items,
  };
  // No device id is stored with the feedback itself.
  await env.RATE.put(`fb:${day}:${crypto.randomUUID()}`, JSON.stringify(record), { expirationTtl: 60 * 60 * 24 * 180 });
  await env.RATE.put(countKey, String(used + 1), { expirationTtl: 60 * 60 * 48 });
  return json({ ok: true });
}

async function exportFeedback(request, env) {
  const auth = request.headers.get("authorization") || "";
  if (!env.EXPORT_TOKEN || !sameToken(auth, "Bearer " + env.EXPORT_TOKEN)) return json({ error: "unauthorized" }, 401);
  const lines = [];
  let cursor;
  do {
    const page = await env.RATE.list({ prefix: "fb:", cursor });
    for (const k of page.keys) {
      const v = await env.RATE.get(k.name);
      if (v) lines.push(v);
    }
    cursor = page.list_complete ? undefined : page.cursor;
  } while (cursor);
  return new Response(lines.join("\n") + (lines.length ? "\n" : ""), {
    headers: { "content-type": "application/x-ndjson; charset=utf-8", "cache-control": "no-store" },
  });
}

export function toGemini(body) {
  return {
    systemInstruction: { parts: [{ text: body.system }] },
    contents: body.messages.map((m) => ({ role: m.role === "assistant" ? "model" : "user", parts: [{ text: m.text }] })),
    // Grounding with Google Search: Gemini decides when a question needs fresh web facts.
    tools: [{ google_search: {} }],
    generationConfig: { temperature: 0.7, maxOutputTokens: 800 },
  };
}

export function fromGemini(data) {
  const cand = (data && data.candidates && data.candidates[0]) || {};
  const parts = (cand.content && cand.content.parts) || [];
  const text = parts.map((p) => (typeof p.text === "string" ? p.text : "")).join("").trim();
  const chunks = (cand.groundingMetadata && cand.groundingMetadata.groundingChunks) || [];
  const sources = chunks
    .map((c) => c && c.web)
    .filter((w) => w && typeof w.uri === "string" && w.uri.startsWith("https://"))
    .slice(0, 5)
    .map((w) => ({ title: String(w.title || ""), url: w.uri }));
  return { text, sources };
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (request.method === "GET" && url.pathname === "/feedback/export") return exportFeedback(request, env);
    if (request.method !== "POST" || (url.pathname !== "/chat" && url.pathname !== "/feedback")) return json({ error: "not_found" }, 404);

    const auth = request.headers.get("authorization") || "";
    if (!env.APP_TOKEN || !sameToken(auth, "Bearer " + env.APP_TOKEN)) return json({ error: "unauthorized" }, 401);
    const device = (request.headers.get("x-device") || "anon").replace(/[^A-Za-z0-9-]/g, "").slice(0, 64) || "anon";
    if (url.pathname === "/feedback") return feedback(request, env, device);
    if (!env.GEMINI_API_KEY) return json({ error: "server_not_configured" }, 500);

    let body;
    try { body = await request.json(); } catch { return json({ error: "bad_json" }, 400); }
    const problem = validate(body);
    if (problem) return json({ error: "bad_request", detail: problem }, 400);

    // Daily allowance per device (UTC day). KV is not atomic: fine for a small test group.
    const day = new Date().toISOString().slice(0, 10);
    const key = `rl:${device}:${day}`;
    const limit = parseInt(env.DAILY_LIMIT || "50", 10);
    const used = parseInt((await env.RATE.get(key)) || "0", 10);
    if (used >= limit) return json({ error: "quota", remaining: 0 }, 429);

    const model = env.GEMINI_MODEL || "gemini-2.5-flash";
    let upstream;
    try {
      upstream = await fetch(`https://generativelanguage.googleapis.com/v1beta/models/${encodeURIComponent(model)}:generateContent`, {
        method: "POST",
        headers: { "content-type": "application/json", "x-goog-api-key": env.GEMINI_API_KEY },
        body: JSON.stringify(toGemini(body)),
      });
    } catch {
      return json({ error: "upstream_unreachable" }, 502);
    }
    if (upstream.status === 429) return json({ error: "quota", detail: "upstream" }, 429);
    if (!upstream.ok) return json({ error: "upstream", status: upstream.status }, 502);

    const out = fromGemini(await upstream.json());
    if (!out.text) return json({ error: "empty" }, 502);

    await env.RATE.put(key, String(used + 1), { expirationTtl: 60 * 60 * 48 });
    return json({ text: out.text, sources: out.sources, remaining: Math.max(0, limit - used - 1) });
  },
};
