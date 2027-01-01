# Dialbird on Cloudflare Pages

The public [homepage](https://dialbird.pages.dev/) and [privacy page](https://dialbird.pages.dev/privacy) use the dialbird Pages project in the publisher's Cloudflare account. Apps send JSON to https://dialbird.pages.dev/api/feedback. Old bookmarks redirect to the new host. The previous support database is separate and remains private.

Open D1 in the Cloudflare dashboard and choose dialbird-support, then cases. Find the reference supplied by the user or notification. Only authorized staff should review the record. Process replies, deletion requests and retention manually. The public site has no case list or lookup route. A successful submission means the record was stored.

## Notifications

The production Pages secret ALERT_RECIPIENT holds the publisher inbox. The first request to FormSubmit can require email confirmation. No sender-supplied text, reply address or diagnostics go into an alert. Only request type and a server-generated reference leave the database. Pages uses waitUntil so that a slow notification cannot delay an app receipt.

Check the notification and relay_result columns. The accepted state records the relay's acknowledgement, which does not guarantee inbox delivery. Cases with a missing or failed acknowledgement remain pending. In particular, HTTP 429 means the relay rate-limited the request. During verification, direct requests from Pages were rate-limited. Monitor the private inbox even if no email arrives.

To send a digest of up to 25 pending references from Windows, use PowerShell 7 with the authenticated publisher's Wrangler session and the generated Pages configuration. Run one instance of ./retry-alerts.ps1 and provide the same verified inbox when prompted. The script only selects references and request categories for cases older than two minutes. It acknowledges the cases after a successful relay response. A connection failure after delivery can cause a duplicate digest. Do not run overlapping copies.

## Update the site

Use Node 24, Python 3 and the locked npm dependencies from this directory. The production project is a direct upload with the main branch. Use an account session with Pages and D1 access.

~~~powershell
npm ci
npm test
python -B build_site.py
$wr = (Resolve-Path ./node_modules/.bin/wrangler.cmd).Path
$db = & $wr d1 list --json | ConvertFrom-Json | Where-Object name -eq 'dialbird-support'
if (!$db.uuid) { throw 'Verify the publisher account and database' }
python -B build_pages.py $db.uuid
if ($LASTEXITCODE) { throw 'Pages build failed' }
Push-Location .wrangler/pages
try {
    & $wr pages deploy dist --project-name=dialbird --branch=main
} finally { Pop-Location }
~~~

Only the generated dist folder goes online. The embedded assets are explicitly listed in build_hosted.py. Keep the Pages secret, generated configuration, service credentials and database exports out of source control. Set secrets with Wrangler's interactive pages secret put command. Keep the DB binding attached. The production schema has already been applied. Use schema.sql only for a new database and migrate existing tables explicitly. The per-instance request limiter is best effort.

Run the app repository's support/verify_links.py against the signed AAB and shared JVM JAR. Confirm the policy, the TV QR code and the contact form. For an authorized synthetic submission, check that HTTP 201 returns the reference stored in D1 and verify the inbox separately.
