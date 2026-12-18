Apply AFTER the V85 Threads Reconnect BE patch. Do not apply the old reconnect patch again afterward.
Corrects the Threads debugger contract in both OAuth reauthorization and V85 long text publishing.
Official reference: https://developers.facebook.com/documentation/threads/troubleshooting/debug-access-token
Use authenticated app access token and input_token with the documented versioned endpoint.
The documented response omits app_id; the debugger itself enforces same app. If app_id is returned, require exact match.
Require valid token, exact user_id, all three scopes, and non-expired timestamps when present.
Never accept client-supplied debugger responses. Do not log tokens, URLs, or upstream response bodies.
Do not enable HTTP wire logging for credential-bearing debugger requests.
One additional attempt for reconnect only on transport, HTTP 408 or 5xx; no retry on rate limit, denial, malformed response or interrupt.
Publish guard remains fail closed and keeps existing queue behavior; no SQL changes, JAR deployment, migration or CI/CD modifications.
Logs: THREADS_RECONNECT_VERIFY and Reply permission verification; numeric diagnostics only.
Tests: mvn -Dtest=ThreadsReplyGrantTest,ThreadsReconnectTest test
Local: 31 smoke checks with real Jackson and fake HTTP transport passed; Java syntax parsed.
Maven full compile, integration tests and LIVE Meta calls NOT performed here.
