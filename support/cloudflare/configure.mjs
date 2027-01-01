import { readFileSync, writeFileSync } from "node:fs";

// Produces a private deployment config. Does not provision or publish.
const [id] = process.argv.slice(2);
if (!/^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i.test(id || "")) {
  throw new Error("Pass the UUID of the dialbird-support D1 database.");
}
const config = JSON.parse(readFileSync(new URL("wrangler.jsonc", import.meta.url), "utf8"));
config.d1_databases[0].database_id = id;
// Optional direct Wrangler deployment uses the account’s assigned free subdomain.
config.workers_dev = true;
writeFileSync(new URL("wrangler.live.json", import.meta.url), JSON.stringify(config, null, 2) + "\n");
