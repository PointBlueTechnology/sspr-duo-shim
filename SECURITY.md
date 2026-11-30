# Security

## What is being protected

The shim's output is an assertion to SSPR: "Duo verified this user." SSPR acts on it by letting the user set a new password. A forged or misdirected assertion therefore means **account takeover of any user who can reset their password**. Everything below exists to make sure the shim only asserts a username that Duo verified for that very transaction.

## Actors and trust

| Actor | Trust |
|---|---|
| SSPR server | Trusted OAuth client. Authenticated with `sspr.clientId` and `sspr.clientSecret`. Chooses which user to verify (via `/sign`). |
| User's browser | Untrusted. Carries handles, state and codes between parties, but can't choose the username. |
| Duo | Trusted to verify the second factor according to the application policy. Its results are signed and checked by the SDK. |
| Network | Untrusted. Everything runs over HTTPS. |
| Other shim nodes (cluster mode) | Trusted peers, authenticated per request with an HMAC under `cluster.secret`. A peer can act for any client, so `cluster.secret` is as sensitive as the client secrets. |
| Shim host and config file | Trusted. They hold the Duo client secret and the SSPR client secret. |

## Threats and checks

| Threat | Check |
|---|---|
| Attacker picks the username in the browser | No endpoint takes a username from the browser. `/oauth/auth` gets the user only from a handle that SSPR created at `/sign`, which needs client authentication. |
| Duo approval for user A used to finish user B's reset | The transaction stores the username. Duo's code exchange is bound to that username and a per-transaction nonce (verified by the SDK). The shim then checks again that Duo's `preferred_username` matches, ignoring case only. A unit test covers this case. |
| Replay of handles, transactions, codes or tokens | Every one is single use: atomically removed from the store when read. Short lifetimes: handle 2 min, Duo transaction 5 min (configurable), code 60 s, token 60 s. |
| Guessing handles, codes or tokens | 256 bits from `SecureRandom`. Stores are keyed by SHA-256 of the value, so lookups never compare the secret directly. Client secrets and Duo state are compared in constant time. |
| Callback forged or played in another browser (login CSRF) | The callback requires the transaction cookie (`HttpOnly`, `Secure`, `SameSite=Lax`, path limited to the shim's own context, `/duoshim`) **and** the Duo state stored in that transaction. The state is checked **before** the transaction is used up. A forged callback (for example another site sending the browser to `/duo/callback` mid-prompt) is rejected and leaves the pending attempt and its cookie intact, so the real Duo return still works. |
| Authorization code sent to an attacker | `redirect_uri` must equal `sspr.redirectUri` exactly. The token endpoint checks it again. Failures show an error page with a link back to SSPR and never redirect with a code. |
| Code stolen in transit and redeemed | `/oauth/token` needs the SSPR client secret. |
| Duo unreachable or misconfigured | Fails closed: no Duo health check means no prompt, and no `allow` means no code. There is no "fail open" mode. |
| Shared state between users | A new Duo SDK client per request. No static or servlet-field per-user state. Stores and limiters are concurrent maps. |
| Brute force or enumeration | Per-username and per-source-IP fixed-window limits on `/oauth/sign` and `/oauth/auth`. `/oauth/sign` checks client authentication first. Failed attempts use a separate per-IP budget (`ratelimit.sign.failuresPerIp`), so anonymous traffic can't use up the SSPR server's allowance, even when everyone shares a proxy address. On `/oauth/auth` the per-user limit is checked before the handle is used up. Stores have a size cap, enforced atomically, and a sweeper removes expired entries every 30 s. |
| Secrets in logs | No secrets, handles, codes, tokens or Duo client secret are logged. The audit log writes one line per outcome: event, username, result, source IP. Control characters and Unicode line separators (U+0085, U+2028, U+2029) in usernames are neutralised to prevent log forging. Handles, state, Duo codes and authorization codes do travel in URLs, so configure access logs without query strings (README ▸ Logs and URLs). `ShimConfig.toString()` excludes secrets. |
| Caching, framing, sniffing | Every response sends `Cache-Control: no-store`, `Pragma: no-cache`, `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`, a `default-src 'none'` CSP, and HSTS. HSTS is sent on every response, because the public URLs are always https even when TLS ends at a proxy. The filter also runs on container error pages. HTML output is escaped. |
| Forged or replayed requests between cluster nodes | A forwarded request is accepted only with a valid HMAC-SHA256 signature under `cluster.secret`. It covers sender, receiver, a timestamp (±60 s), a random nonce, method, path, every forwarded parameter, the `Authorization` header, the transaction cookie and the client address. Each signature is accepted once, and remembered until it would fail the time check anyway. Requests claiming to come from the receiving node itself or meant for another node are refused. Anything else gets 403 and an audit line, and the request never reaches a servlet, so a forged one can't use up a handle, code or token. Only signed requests may set the client address; a forwarded request is never forwarded again. Peer traffic is HTTPS with certificate and host-name checks. |
| Using one node to load another (cluster mode) | `/oauth/sign` and `/oauth/token` are forwarded only after the receiving node has authenticated the SSPR client; failed `/sign` attempts are counted there per IP. `/oauth/auth` is forwarded only with the right `client_id` and return address, and only values shaped like the shim's keys are forwarded at all. Only the parameters the endpoint reads are sent, at most 32 KiB. `cluster.timeoutSeconds` is capped at 30. A `/sign` falls back to the receiving node only when no connection to the home node could be made, so a slow home node can't cause a second Duo prompt. Failure logs name only the exception type, never header values; a header that can't be forwarded gets a 400. |
| Single use across a cluster | Each handle, transaction, code and token exists only on the node that issued it (its id is the key's prefix), and every use is routed to that node, so it is still removed atomically from one store. Per-username limits are counted on the user's home node. |
| Misconfiguration at startup | Every required key is checked, including https-only redirect URIs, the callback path and a minimum client-secret length. Any problem stops the web application from starting. |

## Residual risks (outside the shim)

- **Duo policy.** Duo returns `allow` without a second factor in some cases: users in *Bypass* status, *New User policy = Allow access without 2FA*, *Bypass 2FA* policies, authorized networks and remembered devices. *New User policy = Require enrollment* lets an attacker enrol their own device for a not-yet-enrolled user. The shim can't tell these apart from a real approval. See [docs/DUO-SETUP.md](docs/DUO-SETUP.md).
- **Which user SSPR asks for.** The shim verifies the username SSPR injects. SSPR must identify the user correctly (search form, *Inject User Name Value* macro, LDAP Username Search Filter).
- **Secret storage.** Both client secrets are in `duoshim.properties`, and the SSPR client secret is also in SSPR's configuration. Protect both files and rotate the secrets if either leaks.
- **State is in memory, without replication.** A node that stops takes its in-flight transactions with it (fail closed), in single-node, active/standby and active-active setups alike. See README ▸ Clustering.
- **Cluster mode: per-IP limits are per node.** One address can reach up to *N* times the per-IP limits across *N* nodes. Per-username limits stay cluster-wide, except while a user's home node is down, when they are counted on the node that took over.
- **Cluster mode: `cluster.secret`.** Anyone who has it and can reach a node can send it requests that appear to come from another node, with any client address. That gets them no further than calling the endpoints directly would (they still need valid handles, codes or tokens), but it defeats per-IP limits and falsifies the audit log's addresses. Keep it only in `duoshim.properties` and rotate it if it leaks.
- **Health endpoint.** `/health` reveals only up/down (and Duo reachability with `?duo=1`). It is not audited. The Duo probe is cached for 15 s, so it can't be used to flood Duo with requests.
- **Source IP behind proxies.** Rate limits use `getRemoteAddr()`. Without Tomcat's `RemoteIpValve`, every user appears as the proxy's IP, and the browser-facing per-IP limit on `/oauth/auth` applies to everyone together. SSPR's own `/oauth/sign` calls are protected either way (see above). README ▸ Behind a reverse proxy or tunnel.
- **Deliberate lockout of one user.** Anyone can make SSPR start a reset for a given username. Doing that `ratelimit.perUsername` times blocks that user's resets for the rest of the window. This is the price of limiting Duo prompts per user (which protects against MFA fatigue). Use SSPR's CAPTCHA or intruder detection on the forgotten-password page to make it harder.
- **A link can replace an in-progress attempt.** The shim allows one Duo attempt per browser. A link from another site that starts a new attempt (for example an attacker's own `/oauth/auth` URL) replaces the current one. No code is issued and the user starts again. A legitimate repeat comes from SSPR's redirect and carries no proof that could tell the two cases apart.
- **Dependencies.** Jackson is on 2.18.12, and okio is pinned to 1.17.6 (CVE-2023-3635); byte-buddy is excluded. The Duo SDK brings in OkHttp 3.14.9, which OSV lists for CVE-2021-0341 (hostname verification). Exploiting it would need a certificate issued for Duo's host by one of the CAs the SDK pins. java-jwt 4.0.0 has no OSV advisory; it verifies Duo's tokens, so change it only with a live Duo retest.
- **One prompt per browser.** A second reset started in the same browser replaces the first one's cookie. The first then fails closed.
- **Attempts that never return.** Duo's deny page (for example for an unenrolled user) ends at Duo, so SSPR never learns the attempt is over and keeps sending the user back. When `/oauth/auth` sees a transaction cookie from such an attempt, it voids that transaction and shows a page with *Try Duo again* or *Start over*. *Start over* goes to `/oauth/startover`. That endpoint voids the new transaction and clears the cookie, then redirects to SSPR's own cancel path. It builds that redirect from the stored transaction, never from request parameters. It also requires a `t` value derived from the transaction cookie, so another site can't cancel a user's attempt by linking to it. Neither link carries a code.

## Reporting

Report suspected vulnerabilities privately to the repository owners. Please don't open a public issue.
