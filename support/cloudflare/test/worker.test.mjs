import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { DatabaseSync } from "node:sqlite";
import worker from "../worker.mjs";

const base = "https://dialbird.example";
const ip = "192.0.2.25";
const schema = readFileSync(new URL("../schema.sql", import.meta.url), "utf8");

function fixture(t) {
  const db = new DatabaseSync(":memory:");
  t.after(() => db.close());
  db.exec(schema);
  db.exec(schema);
  const env = {
    ASSETS: { fetch: request => new Response("public " + new URL(request.url).pathname) },
    FEEDBACK_LIMITER: { limit: async () => ({ success: true }) },
    DB: { prepare: sql => ({ bind: (...values) => ({
      run: async () => ({ success: true, meta: db.prepare(sql).run(...values) }),
    }) }) },
  };
  const fetch = (path, options) => worker.fetch(new Request(base + path, options), env);
  const post = (body, headers = {}) => fetch("/api/feedback", {
    method: "POST", body,
    headers: { "content-type": "application/json; charset=utf-8", "CF-Connecting-IP": ip, ...headers },
  });
  const contact = (body, origin = base) => fetch("/privacy", {
    method: "POST", body,
    headers: { "content-type": "application/x-www-form-urlencoded", ...(origin ? { origin } : {}) },
  });
  const rows = () => db.prepare("SELECT * FROM cases ORDER BY rowid").all();
  return { db, env, fetch, post, contact, rows };
}

test("feedback matches the app contract and the private contact form returns its own reference", async t => {
  const { post, contact, rows, fetch } = fixture(t);
  const res = await post(JSON.stringify({ message: "Question 🎥", diagnostics: "Android 36" }));
  assert.equal(res.status, 201);
  assert.equal(res.headers.get("cache-control"), "no-store");
  const { reference } = await res.json();
  assert.match(reference, /^[a-f0-9]{32}$/);
  const reply = await contact("email=abc%40example.org&message=Remove+" + reference + "&company=");
  assert.equal(reply.status, 201);
  const html = await reply.text();
  const [feedback, inquiry] = rows();
  assert.equal(feedback.reference, reference);
  assert.equal(feedback.message, "Question 🎥");
  assert.equal(feedback.diagnostics, "Android 36");
  assert.equal(feedback.email, null);
  assert.equal(inquiry.email, "abc@example.org");
  assert.equal(inquiry.message, "Remove " + reference);
  assert.equal(inquiry.diagnostics, null);
  assert.ok(html.includes(inquiry.reference) && !html.includes(reference));
  assert.equal((await fetch("/api/feedback")).status, 405);
  assert.equal(await (await fetch("/privacy")).text(), "public /privacy");
  assert.equal(await (await fetch("/cases")).text(), "public /cases");
});

test("cross-origin, spam, duplicate and malformed form submissions never write data", async t => {
  const { contact, post, rows } = fixture(t);
  const body = "email=test%40example.org&message=hello";
  for (const origin of ["https://other.example", "", "null"]) {
    assert.equal((await contact(body, origin)).status, 403);
  }
  assert.equal((await post('{"message":"hello"}', { origin: "https://other.example" })).status, 403);
  for (const value of ["&message=a", "&email=b", "&extra=1", "&company=robot", "&company=&company=", "%ff"]) {
    assert.equal((await contact(body + value)).status, 400);
  }
  assert.equal((await contact("email=no-at&message=hello")).status, 400);
  assert.equal(rows().length, 0);
});

test("rejects invalid data and caps both declared and actual request bodies", async t => {
  const { post, rows } = fixture(t);
  for (const value of [null, [], {}, { message: 1 }, { message: "\u0000" }, { message: "\uD800" },
    { message: " " }, { message: "a".repeat(2001) }, { message: "hi", extra: true },
    { message: "hi", diagnostics: [] }]) {
    assert.equal((await post(JSON.stringify(value))).status, 400);
  }
  assert.equal((await post("oops")).status, 400);
  assert.equal((await post(Uint8Array.of(0xff))).status, 400);
  assert.equal((await post("{}", { "content-type": "text/plain" })).status, 415);
  assert.equal((await post("x".repeat(65537))).status, 413);
  assert.equal((await post("{}", { "Content-Length": "65537" })).status, 413);
  assert.equal(rows().length, 0);
});

test("per-source limiter receives only a pseudonymous key and refusal never writes a case", async t => {
  const { post, env, rows } = fixture(t);
  const keys = [];
  env.FEEDBACK_LIMITER.limit = async ({ key }) => { keys.push(key); return { success: false }; };
  const result = await post('{"message":"hello"}');
  assert.equal(result.status, 429);
  assert.equal(result.headers.get("Retry-After"), "60");
  await post('{"message":"hello"}', { "CF-Connecting-IP": "192.0.2.52" });
  assert.notEqual(keys[0], keys[1]);
  assert.ok(!keys[0].includes(ip));
  assert.equal(rows().length, 0);
});

test("never claims delivery when storage or the limiter is unavailable", async t => {
  const { post, db, env } = fixture(t);
  db.exec("DROP TABLE cases");
  assert.equal((await post('{"message":"test"}')).status, 503);
  env.DB.prepare = () => ({ bind: () => ({ run: async () => ({ success: false }) }) });
  assert.equal((await post('{"message":"test"}')).status, 503);
  delete env.FEEDBACK_LIMITER;
  assert.equal((await post('{"message":"test"}')).status, 503);
});

test("scheduled cleanup is opt-in and keeps recent cases", async t => {
  const { post, db, env, rows } = fixture(t);
  await post('{"message":"old"}');
  await post('{"message":"new"}');
  db.exec("UPDATE cases SET submitted=datetime('now','-100 days') WHERE message='old'");
  for (const value of [undefined, "", "-1", "0", "90days", "36501"]) {
    await worker.scheduled({}, { ...env, RETENTION_DAYS: value });
    assert.equal(rows().length, 2);
  }
  await worker.scheduled({}, { ...env, RETENTION_DAYS: "90" });
  assert.deepEqual(rows().map(x => x.message), ["new"]);
});

test("only fixed alert fields and server reference leave D1 for both kinds of inquiry", async t => {
  const { post, contact, env, rows } = fixture(t);
  const alerts = [];
  env.ALERT_RECIPIENT = "owner@example.org";
  env.alertFetch = async (url, opts) => {
    alerts.push([url, opts]);
    return Response.json({ success: "true", message: "Your form was submitted successfully" });
  };
  assert.equal((await post('{"message":"secret text","diagnostics":"system details"}')).status, 201);
  assert.equal((await contact("email=person%40mail.invalid&message=secret+text")).status, 201);
  assert.equal(alerts.length, 2);
  for (const [i, [url, options]] of alerts.entries()) {
    assert.equal(url, "https://formsubmit.co/ajax/owner@example.org");
    assert.equal(options.redirect, "manual");
    assert.match(options.body, i ? /Privacy inquiry/ : /App feedback/);
    assert.ok(options.body.includes(rows()[i].reference));
    assert.doesNotMatch(JSON.stringify(options), /secret text|system details|person|mail\.invalid|192\.0\.2\.25/);
    assert.equal(rows()[i].notification, "accepted");
  }
});

test("relay failures leave cases available in D1 without failing the client request", async t => {
  const { post, env, rows } = fixture(t);
  env.ALERT_RECIPIENT = "owner@example.org";
  for (const relay of [
    async () => { throw new Error("relay offline"); },
    async () => new Response("unavailable", { status: 503 }),
    async () => Response.json({ success: "false" }),
    async () => Response.json({ success: "true", message: "Activate form" }),
    async () => new Response("unexpected"),
  ]) {
    env.alertFetch = relay;
    assert.equal((await post('{"message":"feedback"}')).status, 201);
    assert.equal(rows().at(-1).notification, "pending");
  }
});

test("an invalid request or failed insert never sends an alert", async t => {
  const { post, db, env } = fixture(t);
  env.ALERT_RECIPIENT = "owner@example.org";
  let calls = 0;
  env.alertFetch = async () => { ++calls; return Response.json({success:true}); };
  assert.equal((await post('{"message":""}')).status, 400);
  db.exec("DROP TABLE cases");
  assert.equal((await post('{"message":"Hello"}')).status, 503);
  assert.equal(calls, 0);
});

test("Pages responds before a slow alert finishes and keeps the task alive", async t => {
  const { env, rows } = fixture(t);
  env.ALERT_RECIPIENT = "owner@example.org";
  const relay = Promise.withResolvers();
  env.alertFetch = () => relay.promise;
  let background;
  const res = await worker.fetch(new Request(base + "/api/feedback", {
    method: "POST", headers: {"content-type":"application/json"}, body: '{"message":"Hello"}'
  }), env, {waitUntil: task => { background = task; }});
  assert.equal(res.status, 201);
  assert.equal(rows()[0].notification, "pending");
  relay.resolve(Response.json({success:true}));
  await background;
  assert.equal(rows()[0].notification, "accepted");
});

test("relay fetch attaches an AbortSignal timeout, parameterizes User-Agent, and classifies TimeoutError", async t => {
  const { post, env, rows } = fixture(t);
  env.ALERT_RECIPIENT = "owner@example.org";
  const seen = [];
  env.alertFetch = async (_url, opts) => {
    seen.push(opts);
    return Response.json({ success: true });
  };
  assert.equal((await post('{"message":"default ua"}')).status, 201);
  assert.ok(seen[0].signal instanceof AbortSignal);
  assert.equal(seen[0].headers["User-Agent"], "Dialbird-Support/1 (+https://dialbird.pages.dev/privacy)");

  env.APP_VERSION = "3.9.1";
  assert.equal((await post('{"message":"explicit ua"}')).status, 201);
  assert.equal(seen[1].headers["User-Agent"], "Dialbird/3.9.1 (+https://dialbird.pages.dev/privacy)");

  env.alertFetch = async () => {
    const err = new Error("aborted");
    err.name = "TimeoutError";
    throw err;
  };
  assert.equal((await post('{"message":"timeout test"}')).status, 201);
  assert.equal(rows().at(-1).notification, "pending");
  assert.equal(rows().at(-1).relay_result, "timeout");
});

test("sites_adapter forwards scheduled retention and evicts oldest rate-limit keys instead of failing closed", async t => {
  const workerSrc = readFileSync(new URL("../worker.mjs", import.meta.url), "utf8")
    .replace("export default {", "const handler = {");
  const adapterSrc = readFileSync(new URL("../sites_adapter.mjs", import.meta.url), "utf8")
    .replace("export default {", "return {");
  const mod = new Function(
    "files",
    "staticHeaders",
    `${workerSrc}\n${adapterSrc}`,
  )({ "/privacy.html": ["text/html", "<h1>Privacy</h1>"] }, {});

  const { db, env, rows } = fixture(t);
  const adapterEnv = { DB: env.DB, RETENTION_DAYS: "90" };
  // Fill 4096 distinct keys + verify a 4097th distinct key is NOT rejected (eviction instead of DoS).
  for (let i = 0; i < 4098; i++) {
    const ipStr = `2001:db8:${Math.floor(i / 256)}:${i % 256}::1`;
    const res = await mod.fetch(new Request(base + "/api/feedback", {
      method: "POST",
      headers: { "content-type": "application/json", "CF-Connecting-IP": ipStr },
      body: JSON.stringify({ message: "hi " + i }),
    }), adapterEnv);
    assert.equal(res.status, 201);
  }
  // Verify scheduled() cleans old cases via forwarded RETENTION_DAYS.
  db.exec("UPDATE cases SET submitted=datetime('now','-120 days') WHERE message='hi 0'");
  await mod.scheduled({}, adapterEnv);
  assert.equal(rows().some(r => r.message === "hi 0"), false);
  assert.equal(rows().length, 4097);
});
