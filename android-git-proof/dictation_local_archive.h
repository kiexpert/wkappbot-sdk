#pragma once
#include <stddef.h>
/* Dedicated private bare repo only. No network, owner credential, working tree or remote operations. */
enum { WK_DICTATION_ARCHIVE_OK = 0, WK_DICTATION_ARCHIVE_UNCHANGED = 1, WK_DICTATION_ARCHIVE_REFUSED = 2 };
#define WK_DICTATION_ARCHIVE_LIMIT (16u * 1024u * 1024u)
int wk_dictation_archive(const char *path, const void *snapshot, size_t snapshot_size,
                         const void *review, size_t review_size, char oid[41]);

int wk_dictation_archive_files(const char *path, const char *snapshot_path,
                               const char *review_path, char oid[41]);
