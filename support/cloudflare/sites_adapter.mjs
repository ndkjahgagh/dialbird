// The managed host provides D1. Static files and throttling live in this module.
const assets = {
  fetch(request) {
    const path = new URL(request.url).pathname;
    const name = path === "/" ? "/index.html" : (path === "/privacy" || path === "/privacy/") ? "/privacy.html" : path;
    if (!Object.hasOwn(files, name)) return reply(404, "Page not found.");
    const [type, data] = files[name];
    const isPng = type === "image/png";
    const body = request.method === "HEAD" ? null :
      isPng ? Uint8Array.from(atob(data), char => char.charCodeAt(0)) : data;
    return new Response(body, {headers: {
      ...staticHeaders,
      "Content-Type": type + (isPng ? "" : "; charset=utf-8"),
      "Cache-Control": type === "text/html" ? "no-cache" : "public, max-age=3600"
    }});
  }
};

const MAX_LIMITER_KEYS = 4096;
const counts = new Map();
let windowStart = 0;
const limiter = {
  limit({ key }) {
    const now = Math.floor(Date.now() / 60000);
    if (windowStart !== now) {
      counts.clear();
      windowStart = now;
    }
    const used = counts.get(key) || 0;
    if (used >= 5) {
      // Refresh recency so an active abuser stays tracked while blocked.
      counts.delete(key);
      counts.set(key, used);
      return { success: false };
    }
    if (!used && counts.size >= MAX_LIMITER_KEYS) {
      // Bounded eviction: drop the oldest entry (preferring non-blocked entries first)
      // rather than failing closed for all legitimate callers on this isolate.
      let victim = null;
      for (const [candidate, count] of counts) {
        if (victim === null) victim = candidate;
        if (count < 5) {
          victim = candidate;
          break;
        }
      }
      if (victim !== null) counts.delete(victim);
    } else if (used) {
      counts.delete(key);
    }
    counts.set(key, used + 1);
    return { success: true };
  }
};

function makeEnv(env) {
  return {
    DB: env.DB,
    ASSETS: assets,
    FEEDBACK_LIMITER: env.FEEDBACK_LIMITER || limiter,
    ALERT_RECIPIENT: env.ALERT_RECIPIENT,
    RETENTION_DAYS: env.RETENTION_DAYS,
    APP_VERSION: env.APP_VERSION,
  };
}

export default {
  fetch(request, env, ctx) {
    return handler.fetch(request, makeEnv(env), ctx);
  },
  scheduled(event, env, ctx) {
    return handler.scheduled(event, makeEnv(env), ctx);
  }
};
