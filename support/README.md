# Dialbird privacy and feedback service

The live service uses the [Cloudflare Worker](cloudflare/README.md) at https://dialbird.pages.dev. The Python version below is a standalone alternative for local testing or a WSGI host.

This WSGI application serves the policy bundled in the Compose resources. It accepts private inquiries and deletion requests at `/privacy` and app feedback at `/api/feedback`. It has no public case lookup or list route.

## Run and verify

From the repository root, run `python -B -m unittest discover -s support -v`. For a local smoke test, set `DIALBIRD_SUPPORT_DB` to an absolute file path in a private writable directory. Serve `support.service:application` from the repository root using a WSGI server. Keep `android/shared-ui/src/commonMain/composeResources/values/strings.xml` in its repository location in the deployment package.

For production, use the publisher's HTTPS host, a private persistent volume and a dedicated service account. Restrict database, backup and directory access to support staff and the service. Terminate HTTPS at a reverse proxy. Forward only the two routes above, cap request bodies at 65,536 bytes, apply a rate limit and disable body and diagnostic logging. Do not expose the project directory. Monitor available storage and 5xx responses. A successful response requires a committed database write.

Support staff should review new rows in the private SQLite `cases` table. Use the reference and verify the request before deleting a case. Apply the publisher's retention process to backups too. This service stores inquiries locally and does not send email or automatically process deletion requests.

## Publication checks

1. Confirm public DNS and a valid certificate for the hostname in the release resources.
2. Open `/privacy#contact` signed out from a separate network. Confirm the TV QR code reaches the policy and form.
3. Send a synthetic case to an authorized test deployment. Check HTTP 201 and the same reference in the private inbox. Verify rejection on unavailable storage.
4. Compare the app endpoints, Apple strings and Play Console policy link with the published host. Rebuild any client whose endpoints change.
