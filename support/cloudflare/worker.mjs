// Static files come only from the public asset binding. No route reads cases.
const MAX_BYTES = 65536;
const encoder = new TextEncoder();
const decoder = new TextDecoder("utf-8", { fatal: true });

function reply(status, body, type = "text/plain", extra = {}) {
  return new Response(body, {
    status,
    headers: {
      "Content-Type": type + "; charset=utf-8",
      "Cache-Control": "no-store",
      "Content-Security-Policy": "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'",
      "X-Content-Type-Options": "nosniff",
      ...extra,
    },
  });
}

// Only a short-lived pseudonymous key reaches the rate limiter. D1 never receives it.
async function withinLimit(request, env) {
  const source = request.headers.get("CF-Connecting-IP") || "unknown";
  const hour = Math.floor(Date.now() / 3600000);
  const hash = await crypto.subtle.digest("SHA-256", encoder.encode(hour + "/" + source));
  const key = btoa(String.fromCharCode(...new Uint8Array(hash)));
  return (await env.FEEDBACK_LIMITER.limit({ key })).success;
}

// Bound the actual stream even if a request has no Content-Length.
async function readBody(request) {
  const declared = request.headers.get("Content-Length");
  if (declared !== null && (!/^\d+$/.test(declared) || Number(declared) > MAX_BYTES)) return null;
  if (!request.body) return null;
  const reader = request.body.getReader();
  const data = new Uint8Array(MAX_BYTES);
  let length = 0;
  for (;;) {
    const { value, done } = await reader.read();
    if (done) break;
    if (length + value.length > MAX_BYTES) {
      await reader.cancel();
      return null;
    }
    data.set(value, length);
    length += value.length;
  }
  if (declared !== null && Number(declared) !== length) return null;
  return length ? decoder.decode(data.subarray(0, length)) : null;
}

function parseInput(text, web) {
  let email = null, diagnostics = null, message;
  if (web) {
    // URLSearchParams alone silently substitutes malformed percent-encoded UTF-8.
    decodeURIComponent(text);
    const form = new URLSearchParams(text);
    if (form.getAll("company").length > 1 || form.getAll("email").length !== 1 || form.getAll("message").length !== 1 ||
        [...form.keys()].some(k => !["email", "message", "company"].includes(k)) || form.get("company")) return;
    message = form.get("message").trim();
    email = form.get("email").trim();
    if (email.length > 254 || !/^[^\s@]+@[^\s@]+$/.test(email)) return;
  } else {
    const data = JSON.parse(text);
    if (!data || typeof data !== "object" || Array.isArray(data) ||
        Object.keys(data).some(k => k !== "message" && k !== "diagnostics")) return;
    message = data.message;
    diagnostics = data.diagnostics ?? null;
  }
  if (typeof message !== "string" || !message.trim() || [...message].length > 2000) return;
  for (const field of [message, email, diagnostics]) {
    if (field !== null && (typeof field !== "string" || /[\x00\uD800-\uDFFF]/u.test(field))) return;
  }
  return { message, email, diagnostics };
}

function receipt(reference) {
  return reply(201, '<!doctype html><html lang="en"><meta charset="utf-8">' +
    '<meta name="viewport" content="width=device-width,initial-scale=1"><title>Dialbird · Inquiry received</title>' +
    '<style>body{font:1.1rem/1.6 system-ui;background:#0b1118;color:#e7f2fa;margin:12vh auto;padding:1rem;max-width:40rem}' +
    'a,code{color:#52cee6}code{overflow-wrap:anywhere}</style><main><h1>Inquiry received</h1>' +
    '<p>Keep this case reference for follow-up or deletion requests.</p><code>' + reference +
    '</code><p><a href="/privacy">Back to the privacy policy</a></p></main></html>', "text/html");
}

// A notification never contains caller-supplied data, headers or URLs.
// The case is already durable before work is handed to waitUntil().
async function sendAlert(env, reference, web) {
  const recipient = env.ALERT_RECIPIENT?.trim();
  if (!recipient || !/^[^\s/@?#]+@[^\s/@?#]+$/.test(recipient)) return "configuration";
  const kind = web ? "Privacy inquiry" : "App feedback";
  try {
    const target = "https://formsubmit.co/ajax/" + encodeURIComponent(recipient).replace("%40", "@");
    const appVersion = typeof env.APP_VERSION === "string" ? env.APP_VERSION.trim() : "";
    const userAgent = /^\d+\.\d+\.\d+$/.test(appVersion)
      ? `Dialbird/${appVersion} (+https://dialbird.pages.dev/privacy)`
      : "Dialbird-Support/1 (+https://dialbird.pages.dev/privacy)";
    const options = {
      method: "POST",
      redirect: "manual",
      ...(typeof AbortSignal?.timeout === "function" ? { signal: AbortSignal.timeout(15_000) } : {}),
      headers: {
        "Content-Type": "application/json",
        Accept: "application/json",
        "User-Agent": userAgent,
        Origin: "https://dialbird.pages.dev",
        Referer: "https://dialbird.pages.dev/privacy",
      },
      body: JSON.stringify({
        _subject: "Dialbird · " + kind + " · " + reference.slice(0, 8),
        _template: "table",
        name: "Dialbird",
        message: kind + " received. Open Cloudflare D1, dialbird-support, cases. Find reference " + reference + ".",
      }),
    };
    const response = await (env.alertFetch ? env.alertFetch(target, options) : fetch(target, options));
    if (!response.ok) {
      const delay = response.headers.get("Retry-After");
      return "http_" + response.status + (/^\d{1,6}$/.test(delay ?? "") ? "_retry_" + delay : "");
    }
    const result = await response.json();
    if (/activat|confirm/i.test(String(result.message ?? ""))) return "activation";
    if (/captcha/i.test(String(result.message ?? ""))) return "challenge";
    if (result.success === true || result.success === "true") return "accepted";
    return "rejected";
  } catch (error) {
    if (error instanceof SyntaxError) return "non_json";
    if (error instanceof TypeError) return "type_error";
    if (error instanceof ReferenceError) return "reference_error";
    return error?.name === "TimeoutError" ? "timeout" : "transport";
  }
}

async function notify(env, reference, web) {
  const result = await sendAlert(env, reference, web);
  try {
    await env.DB.prepare("UPDATE cases SET notification = ?, relay_result = ? WHERE reference = ?")
      .bind(result === "accepted" ? "accepted" : "pending", result, reference).run();
  } catch {
    // Failed delivery or status bookkeeping must not log private data or lose a case.
    console.warn("Dialbird notification status update failed.");
  }
}

export default {
  async fetch(request, env, ctx) {
    const { pathname, origin } = new URL(request.url);
    const web = pathname === "/privacy";
    const api = pathname === "/api/feedback";
    if (!api && ["GET", "HEAD"].includes(request.method)) return env.ASSETS.fetch(request);
    if (!web && !api) return reply(404, "Not found");
    if (request.method !== "POST") return reply(405, "Method not allowed", "text/plain",
      { Allow: web ? "GET, HEAD, POST" : "POST" });
    const sender = request.headers.get("Origin");
    if ((web || sender !== null) && sender !== origin) return reply(403, "Use the Dialbird contact form.");
    const mime = request.headers.get("Content-Type")?.split(";")[0].trim().toLowerCase();
    if (mime !== (web ? "application/x-www-form-urlencoded" : "application/json")) {
      return reply(415, "Unsupported media type");
    }
    try {
      if (!await withinLimit(request, env)) {
        return reply(429, "Please try again in a minute.", "text/plain", { "Retry-After": "60" });
      }
      let data;
      try {
        const text = await readBody(request);
        if (text === null) return reply(413, "Expected a non-empty request up to 65536 bytes.");
        data = parseInput(text, web);
      } catch {
        return reply(400, "Invalid request.");
      }
      if (!data) return reply(400, "Check your message and reply address.");
      const reference = crypto.randomUUID().replaceAll("-", "");
      const result = await env.DB.prepare(
        "INSERT INTO cases(reference,message,email,diagnostics) VALUES(?,?,?,?)"
      ).bind(reference, data.message, data.email, data.diagnostics).run();
      if (!result.success || result.meta.changes !== 1) return reply(503, "Service unavailable.");
      if (env.ALERT_RECIPIENT) {
        const delivery = notify(env, reference, web);
        if (ctx?.waitUntil) ctx.waitUntil(delivery);
        else await delivery;
      }
      return web ? receipt(reference) : reply(201, JSON.stringify({ reference }), "application/json");
    } catch {
      return reply(503, "Service unavailable. Please try again later.");
    }
  },

  async scheduled(_event, env) {
    // A cron trigger alone must never impose an unapproved retention policy.
    const days = env.RETENTION_DAYS;
    if (!/^[1-9]\d{0,4}$/.test(days ?? "") || Number(days) > 36500) return;
    await env.DB.prepare("DELETE FROM cases WHERE submitted < datetime('now', ?)")
      .bind("-" + days + " days").run();
  },
};
