# Security review

A review of the code by its author's assistant on 25 December 2026, not an independent audit or a penetration test.

## What the design protects

- **Secrets stay with the runner.** Store passwords, user IDs and values never reach the server. It receives hashed IDs,
  counts, field names and record locations.
- **The runner only calls out.** Nothing listens beside your stores. Every request it sends is signed with its own
  Ed25519 key and carries the time; the server's jobs are signed too, and checked before being run.
- **Faults only where you said.** The runner breaks an environment only if its database holds your test marker.
- **Workspaces are separated in the database**, by row-level security under a role that cannot bypass it, and not only
  by the code. A test fails if a new table with a `workspace_id` lacks it.
- **Passwords** are stored with bcrypt; registration and CI tokens only as hashes.
- **Browser:** HttpOnly, SameSite=Strict session cookie, CSRF tokens, a content policy that loads nothing from elsewhere.

## Fixed in this review

| Found | Now |
|---|---|
| A signed-out caller could send a body of any size | 256 KB, except signed runner batches, which have 4 MB |
| One password could be tried on any number of accounts | 50 failed logins per address in 5 minutes, beside 10 per account |
| Accounts could be made without limit | 30 per address in 5 minutes |
| Webhooks could reach the AWS IPv6 and Alibaba metadata services | Refused |

## Still open, and what to do

| Risk | What to do |
|---|---|
| No HTTPS | Put it behind a proxy that does TLS, and set `POD_SECURE_COOKIE=true` |
| Signup is open by default | Set `POD_OPEN_SIGNUP=false` once your people have accounts |
| Default database passwords in Compose are public | Set `POD_DB_OWNER_PASSWORD` and `POD_DB_APP_PASSWORD` **before the first start**; changing them later needs `ALTER ROLE` |
| Behind a proxy, every caller has the proxy's address | The per-address limits then apply to everyone together. Limit at the proxy too |
| Ten wrong passwords lock that account out for 5 minutes | A deliberate trade: anyone who knows an email can do it |
| Signing up says whether an address already has an account | Close signup |
| No password reset, no password change, no second factor | Put single sign-on in front, or accept it |
| A webhook name could change what it points to between the check and the send | Restrict the server's outgoing network |
| Private network addresses are allowed for webhooks | By design, for self-hosted chat; restrict outgoing traffic if that matters |
| The report-signing key is in the database | Whoever can read the database can sign reports. Restrict it, and back it up with care |
| A runner reports its own results | A signed report shows the server signed it, not that the runner or the app behaved honestly |

## Not done

- No scan of dependencies for known vulnerabilities (`npm audit`, OWASP Dependency-Check).
- No fuzzing, no penetration test, no review by a second person.
- The load test was run against one machine and says nothing about deliberate overload.
