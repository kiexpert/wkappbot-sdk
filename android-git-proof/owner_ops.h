#pragma once

#include <stddef.h>

/* Matches the existing MCP body envelope; validate command-specific arguments separately. */
#define WK_GIT_TEXT_LIMIT 1048576

enum wk_git_result {
    WK_GIT_OK, WK_GIT_BAD_INPUT, WK_GIT_NO_REPO, WK_GIT_WRONG_BRANCH,
    WK_GIT_REPO_EXISTS, WK_GIT_AUTH_OR_TRANSPORT, WK_GIT_FILE_CONFLICT, WK_GIT_NO_CHANGES,
    WK_GIT_PUSH_REJECTED, WK_GIT_INTERNAL, WK_GIT_AUTH_REJECTED, WK_GIT_TLS_REJECTED
};

/* transport and certificate are trusted caller configuration, never CLI arguments. */
int wk_git_is_github_remote(const char *remote);
int wk_git_owner_call(const char *path, const char *remote, const char *token,
    const char *branch, const char *ca_file, const char *ca_dir,
    int operation, const char *file, const char *value, const char *replace,
    char *out, size_t out_size);
