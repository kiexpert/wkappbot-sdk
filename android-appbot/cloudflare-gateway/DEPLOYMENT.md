# Cloudflare deployment: agent handoff

Updated 2026-12-02. Branch: feat/android-chatgpt-oauth, PR #691. Main unchanged.

## Observed evidence

| Check | Result |
|---|---|
| CFLARE_TOKEN | absent in SDK Actions environment |
| CLOUDFLARE_API_TOKEN | present |
| GET /user/tokens/verify | 200, active |
| GET /accounts | 200, empty array |
| GET /accounts/{account_id}/tokens/verify | 401 |
| GET /accounts/{account_id}/workers/scripts | 200, empty array |
| GET /accounts/{account_id}/workers/subdomain | 403, code 10000 |
| GET /accounts/{account_id}/workers/scripts/wkappbot-mcp | 403 |
| GET /accounts/{account_id}/workers/scripts/wkappbot-mcp/deployments | 403 |
| Wrangler 4 deploy | resource access denied |
| Direct multipart PUT Workers script | 403, resource access denied |

Evidence: [dual-token diagnostics](https://github.com/kiexpert/wkappbot-sdk/actions/runs/46879505812), [account-token diagnostics](https://github.com/kiexpert/wkappbot-sdk/actions/runs/46881870566). Earlier attempts: 46876999614, 46877513970, 46878204759, 46878393404.

## Lessons and limits

- Token validity is not proof of authorization for a specific resource. Empty account or Worker listings do not independently prove account mismatch or missing permissions.
- User-owned and account-owned tokens use distinct verification endpoints. A 401 on one endpoint does not conclusively classify a token.
- The owner reports all available permissions are enabled and the old Workers Scripts permission label is absent. Do not insist on obsolete UI labels. Current role names, scope, and creation versus update requirements must be checked against live official documentation before prescribing changes. Earlier proposed role mappings are not independently verified in this handoff.
- Switching secret precedence did not help: CFLARE_TOKEN was absent. Never read, print, commit, or transfer token values through logs.
- jq -e returns failure for boolean false; use jq -r when false is a legitimate diagnostic result.
- Direct API upload did not bypass the denial. Repeating the same credentials and request is not a new experiment.
- The exact root cause (token scope, role, account ID, or other policy) remains unproven. No successful deployment yet.

## Next agent

1. Read current official [Workers authorization](https://developers.cloudflare.com/workers/authorization/), [API token documentation](https://developers.cloudflare.com/fundamentals/api/get-started/create-token/) and [Wrangler documentation](https://developers.cloudflare.com/workers/wrangler/).
2. Establish token issuer/type, account scope, and current role policy using supported APIs or owner-side settings. Log only sanitized status, counts and booleans.
3. Distinguish creation of a new Worker from deployment of an existing Worker. Do not modify existing production Workers.
4. Retry only when a new hypothesis or credential configuration is tested. Verify actual Actions logs, not just commit status.
5. Verify public HTTPS health and authenticated MCP separately. Current gateway is a provisioning skeleton returning 503 for MCP; health alone is not completion. Never forward credentials to an untrusted or changing origin.
6. Do not merge main, weaken authentication, or claim public ChatGPT plugin registration without evidence.

Expected development endpoint (not verified): https://wkappbot-mcp.kiexpert.workers.dev/mcp
