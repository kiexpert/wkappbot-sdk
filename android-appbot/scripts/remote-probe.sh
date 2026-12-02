#!/usr/bin/env bash
set -euo pipefail
base=${1:?HTTPS tunnel URL required}
base=${base%/}
curl -fsS --max-time 20 "$base/health" | jq -e '{version,mcpPortListening,accessibilityServiceBound} | select(.mcpPortListening == true)'
code=$(curl -sS --max-time 20 -o /dev/null -w '%{http_code}' -H 'Content-Type: application/json' -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2024-11-05","capabilities":{},"clientInfo":{"name":"remote-probe","version":"1"}}}' "$base/mcp")
echo "Unauthenticated MCP status: $code"
test "$code" = 401
