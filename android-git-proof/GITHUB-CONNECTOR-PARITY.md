# Android GitHub connector compatibility

The target is the existing GitHub connector tool names, parameter and response contracts. Dispatch named tools to typed AppBot CLI argv through the existing harness, not directly to the transport. Preserve existing repository/client permissions and do not widen enrollment implicitly. Public reads use GitHub.com without forwarding credentials. Private and mutation parity require a provisioned GitHub App with the corresponding permissions and explicit repo scope. Test authenticated changes in an isolated repo/branch, not against production.

## Priority

Port only GitHub-specific PR, issues, reviews, Actions and repository administration. Do not rebuild existing Git branch, file, commit, or push operations. Existing native Git branch, file, commit and push support continues separately. List reads ask for 100 rows a page and follow up to 10 pages; every list reply carries `total_count` (null when GitHub gives none) and `truncated`, with `next_page` when cut. `page` / `per_page` read one page. PR patch aggregation is paginated and rejects revision changes. Replies are trimmed to content fields (users to `login` and `id`, no App permission blocks or API URLs). `github_merge_pull_request` refuses without `expected_head_sha` and returns the current head. Both `repo_full_name` and `repository_full_name` are accepted.

Tool names follow the ChatGPT GitHub connector by design, so they are not renamed.

The `not_implemented` names stay in `tools/list`: the shared contract (`android-appbot/scripts/mcp-tools-contract.json`) and its emulator and OAuth checks require them. Some reads retry with the exact repository’s existing owner enrollment when a public request returns 401, 403 or 404. GitHub Enterprise hosts are not supported by the issue-detail adapter.

## Inventory (89 connector tools)

63 locally implemented, 14 explicitly return `not_implemented`, 1 not yet advertised, 11 native Git overlaps excluded. This count does not imply Android build, permission, or device verification.

Local additions beyond the connector's 89 names (in `mcp-tools-contract.json` and the read whitelist): `github_list_releases` (paged `GET /repos/{repo}/releases`) and `github_get_release` (latest published release, or the release for a typed tag). There was no release tool name at all before; releases were reached only through `exec gh`.

- `github_add_comment_to_issue` — owner-scoped adapter; JVM only
- `github_add_issue_assignees` — owner-scoped adapter; JVM only
- `github_add_issue_labels` — owner-scoped adapter; JVM only
- `github_add_reaction_to_issue_comment` — owner-scoped adapter; JVM only
- `github_add_reaction_to_pr` — owner-scoped adapter; JVM only
- `github_add_reaction_to_pr_review_comment` — owner-scoped adapter; JVM only
- `github_add_review_to_pr` — owner-scoped adapter; JVM only
- `github_compare_commits` — excluded where equivalent native Git suffices
- `github_convert_pull_request_to_draft` — adapter, JVM only
- `github_create_blob` — excluded where equivalent native Git suffices
- `github_create_branch` — excluded where equivalent native Git suffices
- `github_create_commit` — excluded where equivalent native Git suffices
- `github_create_file` — excluded where equivalent native Git suffices
- `github_create_issue` — owner-scoped adapter; JVM only
- `github_create_pull_request` — owner-scoped adapter; JVM only
- `github_create_tree` — excluded where equivalent native Git suffices
- `github_delete_file` — excluded where equivalent native Git suffices
- `github_dismiss_pull_request_review` — pending
- `github_download_user_content` — pending
- `github_download_workflow_artifact` — pending
- `github_enable_auto_merge` — pending
- `github_fetch` — pending
- `github_fetch_blob` — excluded where equivalent native Git suffices
- `github_fetch_commit` — public read, adapter, JVM only
- `github_fetch_commit_workflow_runs` — public read implemented locally
- `github_fetch_file` — public read (files up to 1 MB), adapter, JVM only
- `github_fetch_issue` — GitHub.com name, ID or URL, adapter, JVM only
- `github_fetch_issue_comments` — public read implemented locally
- `github_fetch_pr` — public read implemented locally
- `github_fetch_pr_comments` — public read implemented locally
- `github_fetch_pr_file_patch` — adapter, JVM only
- `github_fetch_pr_patch` — adapter, JVM only
- `github_fetch_workflow_job_logs` — adapter, JVM only
- `github_fetch_workflow_job_steps` — public read implemented locally
- `github_fetch_workflow_run_artifacts` — public read implemented locally
- `github_fetch_workflow_run_jobs` — public read implemented locally
- `github_get_commit_combined_status` — public read implemented locally
- `github_get_issue_comment_reactions` — public read implemented locally
- `github_get_pr_diff` — adapter, JVM only
- `github_get_pr_info` — adapter, JVM only
- `github_get_pr_reactions` — public read implemented locally
- `github_get_pr_review_comment_reactions` — public read implemented locally
- `github_get_profile` — paired-owner account read implemented locally (GET /user)
- `github_get_repo` — public read, adapter, JVM only
- `github_get_repo_collaborator_permission` — public read with paired-owner repository fallback implemented locally
- `github_get_user_login` — paired-owner account read implemented locally (GET /user)
- `github_get_users_recent_prs_in_repo` — pending
- `github_label_pr` — owner-scoped adapter; JVM only
- `github_list_installations` — pending
- `github_list_installed_accounts` — pending
- `github_list_pr_changed_filenames` — public read implemented locally
- `github_list_pull_request_review_threads` — public read, adapter, JVM only; resolution state not reported (GitHub answers it only over GraphQL)
- `github_list_pull_request_reviews` — public read implemented locally
- `github_list_recent_issues` — one repository (argument, or the paired enrollment), adapter, JVM only
- `github_list_repositories` — public listing with owner, paired-owner `/user/repos` without owner, implemented locally
- `github_list_repositories_by_affiliation` — pending
- `github_list_repositories_by_installation` — pending
- `github_list_user_org_memberships` — paired-owner account read implemented locally (GET /user/memberships/orgs)
- `github_list_user_orgs` — paired-owner account read implemented locally (GET /user/orgs)
- `github_lock_issue_conversation` — owner-scoped adapter; JVM only
- `github_mark_pull_request_ready_for_review` — adapter, JVM only
- `github_merge_pull_request` — owner-scoped adapter; JVM only
- `github_remove_issue_assignees` — owner-scoped adapter; JVM only
- `github_remove_issue_label` — owner-scoped adapter; JVM only
- `github_remove_pull_request_reviewers` — owner-scoped adapter; JVM only
- `github_remove_reaction_from_issue_comment` — owner-scoped adapter; JVM only
- `github_remove_reaction_from_pr` — owner-scoped adapter; JVM only
- `github_remove_reaction_from_pr_review_comment` — owner-scoped adapter; JVM only
- `github_reply_to_review_comment` — owner-scoped adapter; JVM only
- `github_request_pull_request_reviewers` — owner-scoped adapter; JVM only
- `github_rerun_failed_workflow_run_jobs` — owner-scoped adapter; JVM only
- `github_rerun_workflow_job` — owner-scoped adapter; JVM only
- `github_resolve_review_thread` — pending
- `github_search` — pending
- `github_search_branches` — excluded where equivalent native Git suffices
- `github_search_commits` — public read, adapter, JVM only
- `github_search_installed_repositories_streaming` — pending
- `github_search_installed_repositories_v2` — pending
- `github_search_issues` — public read, adapter, JVM only
- `github_search_prs` — public exact-repository search, JVM host proof only
- `github_search_repositories` — public read implemented locally
- `github_unlock_issue_conversation` — owner-scoped adapter; JVM only
- `github_unresolve_review_thread` — pending
- `github_update_file` — excluded where equivalent native Git suffices
- `github_update_issue` — owner-scoped adapter; JVM only
- `github_update_issue_comment` — owner-scoped adapter; JVM only
- `github_update_pull_request` — owner-scoped adapter; JVM only
- `github_update_ref` — excluded where equivalent native Git suffices
- `github_update_review_comment` — owner-scoped adapter; JVM only

## QA
- Compare named MCP vs CLI argument mapping and response shape.
- For each added read, test valid result, malformed input, not found, rate limiting, and redirect handling.
- For writes, verify the exact repository/object and independent readback; harness refusal must make no provider request.
- Verify fresh tools/list and exact signed installed version before claiming real-device parity.
