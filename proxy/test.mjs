// Run: node proxy/test.mjs   (no network, no keys: fetch and KV are fakes)
import assert from "node:assert/strict";
import worker, { validate, toGemini, fromGemini } from "./src/index.js";

const kv = new Map();
const env = { APP_TOKEN: "t0ken", GEMINI_API_KEY: "fake-key", DAILY_LIMIT: "2", GEMINI_MODEL: "gemini-test",
  RATE: { get: async (k) => kv.get(k) ?? null, put: async (k, v) => { kv.set(k, v); } } };
let upstreamCalls = [];
globalThis.fetch = async (url, init) => {
  upstreamCalls.push({ url, init });
  return new Response(JSON.stringify({ candidates: [{ content: { parts: [{ text: "أهلًا، عامل إيه؟" }] },
    groundingMetadata: { groundingChunks: [{ web: { uri: "https://www.who.int/x", title: "WHO" } }, { web: { uri: "http://bad" } }] } }] }), { status: 200 });
};
const req = (body, token = "t0ken", path = "/chat") => new Request("https://p.example" + path, {
  method: "POST", headers: { authorization: "Bearer " + token, "x-device": "dev-1", "content-type": "application/json" },
  body: typeof body === "string" ? body : JSON.stringify(body) });
const good = { system: "إنتِ خديجة", messages: [{ role: "user", text: "صباح الخير" }] };

// validation
assert.equal(validate(good), null);
assert.match(validate({ system: "x", messages: [] }), /messages/);
assert.match(validate({ system: "x", messages: [{ role: "assistant", text: "hi" }] }), /last message/);
assert.match(validate({ system: "x", messages: [{ role: "system", text: "hi" }] }), /role/);
// mapping
const g = toGemini({ system: "s", messages: [{ role: "user", text: "a" }, { role: "assistant", text: "b" }, { role: "user", text: "c" }] });
assert.deepEqual(g.contents.map((c) => c.role), ["user", "model", "user"]);
assert.deepEqual(g.tools, [{ google_search: {} }]);
assert.deepEqual(fromGemini({}), { text: "", sources: [] });

// auth
assert.equal((await worker.fetch(req(good, "wrong"), env)).status, 401);
assert.equal((await worker.fetch(req(good, "t0ken", "/other"), env)).status, 404);
assert.equal((await worker.fetch(req("{not json"), env)).status, 400);
// happy path
let r = await worker.fetch(req(good), env); let j = await r.json();
assert.equal(r.status, 200); assert.equal(j.text, "أهلًا، عامل إيه؟"); assert.equal(j.remaining, 1);
assert.deepEqual(j.sources, [{ title: "WHO", url: "https://www.who.int/x" }]);
assert.equal(upstreamCalls[0].init.headers["x-goog-api-key"], "fake-key");
assert.ok(upstreamCalls[0].url.includes("/models/gemini-test:generateContent"));
// quota
r = await worker.fetch(req(good), env); assert.equal(r.status, 200);
r = await worker.fetch(req(good), env); assert.equal(r.status, 429); assert.equal((await r.json()).error, "quota");
assert.equal(upstreamCalls.length, 2, "no upstream call once the quota is used");
// upstream errors
globalThis.fetch = async () => new Response("{}", { status: 429 });
kv.clear(); r = await worker.fetch(req(good), env); assert.equal(r.status, 429);
globalThis.fetch = async () => new Response("{}", { status: 500 });
r = await worker.fetch(req(good), env); assert.equal(r.status, 502);
globalThis.fetch = async () => { throw new Error("down"); };
r = await worker.fetch(req(good), env); assert.equal(r.status, 502);
// feedback
globalThis.fetch = async () => { throw new Error("feedback must not call Gemini"); };
kv.clear();
env.RATE.list = async ({ prefix }) => ({ keys: [...kv.keys()].filter((k) => k.startsWith(prefix)).map((name) => ({ name })), list_complete: true });
const fbReq = (body, token = "t0ken") => new Request("https://p.example/feedback", {
  method: "POST", headers: { authorization: "Bearer " + token, "x-device": "dev-9" }, body: JSON.stringify(body) });
const fb = { rating: "down", provider: "local", app_version: "1.0.9", items: [{ role: "user", text: "[اسم] تعبان" }, { role: "assistant", text: "رد" }] };
assert.equal((await worker.fetch(fbReq(fb, "nope"), env)).status, 401);
assert.equal((await worker.fetch(fbReq({ ...fb, rating: "meh" }), env)).status, 400);
assert.equal((await worker.fetch(fbReq({ ...fb, items: [] }), env)).status, 400);
r = await worker.fetch(fbReq(fb), env); assert.equal(r.status, 200);
const stored = [...kv.entries()].filter(([k]) => k.startsWith("fb:"));
assert.equal(stored.length, 1);
assert.ok(!stored[0][1].includes("dev-9"), "device id must not be stored with feedback");
// export
const exp = (token) => new Request("https://p.example/feedback/export", { headers: { authorization: "Bearer " + token } });
assert.equal((await worker.fetch(exp("x"), env)).status, 401, "no EXPORT_TOKEN set means no export");
env.EXPORT_TOKEN = "exp0rt";
assert.equal((await worker.fetch(exp("wrong"), env)).status, 401);
r = await worker.fetch(exp("exp0rt"), env); assert.equal(r.status, 200);
const lines = (await r.text()).trim().split("\n");
assert.equal(lines.length, 1); assert.equal(JSON.parse(lines[0]).items[0].text, "[اسم] تعبان");
// per-device feedback limit
for (let i = 0; i < 19; i++) await worker.fetch(fbReq(fb), env);
assert.equal((await worker.fetch(fbReq(fb), env)).status, 429);
console.log("proxy tests: all passed");
