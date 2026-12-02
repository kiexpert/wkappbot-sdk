# WKAppBot — ChatGPT Plugin Directory draft

This folder is a **portable Agent Plugins package draft**. It is not an installed or approved ChatGPT plugin.

## Purpose

After publication, users should be able to install **WKAppBot** from the ChatGPT plugin directory and select it as they currently select GitHub. This is **not** the personal "Add custom MCP server" flow.

## Packaging

ZIP the **contents** of this folder so `plugin.json`, `mcp.json`, and `assets/logo.svg` are at the ZIP root. Upload through **Plugins → Upload new or existing plugin → With MCP**.

MCP URL: `https://wkappbot-mcp.kiexpert.workers.dev/mcp`.
The OAuth registration mode is **DCR**, already exercised by the SDK integration test.

## Blockers before public submission

1. **Public plugin website, privacy policy, terms, support**: publication requires all four valid URLs. Existing project homepage/support are filled; publisher must approve and publish accurate privacy and terms documents. Do not use invented policy statements.
2. **Dedicated reviewer demo account/device**: current WKAppBot uses a single owner phone and time-limited pairing code. Public review requires a reproducible demo account that doesn't depend on a private owner's phone, transient pairing or additional manual approval. Implement demo isolation and multi-device/user routing before asking reviewers to connect.
3. **Domain verification**: the publisher must obtain a verification token from the portal and serve exactly that text at `https://wkappbot-mcp.kiexpert.workers.dev/.well-known/openai-apps-challenge`. Never guess this token.
4. **Demo video and actual review cases**: the package includes five *proposed* positive and three negative cases. Run them against the dedicated reviewer account and supply an accessible video.
5. **Developer identity**: verify the selected individual/business in the OpenAI Platform dashboard; upload, scan, submit, and publish require that account owner to act in the portal. Acceptance is not guaranteed.

Do not publish a plugin that could route other users' commands to the owner's phone. The current single-device bridge must be changed before public release.

Official docs: https://developers.openai.com/plugins/deploy/submission
