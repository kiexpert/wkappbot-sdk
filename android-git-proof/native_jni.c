/* Debug APK bridge. Only a trusted, app-private, synthetic checkout is supported. */
#include <git2.h>
#include <jni.h>
#include <stdio.h>
#include <string.h>

enum { WK_OUT = 49152, WK_STATUS_MAX = 128 };
struct output { char data[WK_OUT]; size_t len; };

static int append(struct output *out, const char *s, size_t size)
{
    if (size >= sizeof(out->data) - out->len) return -1;
    memcpy(out->data + out->len, s, size);
    out->len += size;
    return 0;
}
static int putstr(struct output *out, const char *s) { return append(out, s, strlen(s)); }

static int diff_line(const git_diff_delta *delta, const git_diff_hunk *hunk,
                     const git_diff_line *line, void *opaque)
{
    (void)delta;
    (void)hunk;
    struct output *out = opaque;
    switch (line->origin) {
        case GIT_DIFF_LINE_CONTEXT:
        case GIT_DIFF_LINE_ADDITION:
        case GIT_DIFF_LINE_DELETION:
            if (append(out, &line->origin, 1) != 0) return -1;
    }
    return append(out, line->content, line->content_len);
}

static int status_read(git_repository *repo, struct output *out)
{
    git_status_options opts;
    git_status_list *list = NULL;
    int rc = -1;
    if (git_status_options_init(&opts, GIT_STATUS_OPTIONS_VERSION) != 0) return -1;
    opts.flags = GIT_STATUS_OPT_INCLUDE_UNTRACKED | GIT_STATUS_OPT_NO_REFRESH;
    opts.show = GIT_STATUS_SHOW_INDEX_AND_WORKDIR;
    if (git_status_list_new(&list, repo, &opts) != 0) goto done;
    size_t count = git_status_list_entrycount(list);
    if (count > WK_STATUS_MAX) goto done;
    for (size_t i = 0; i < count; ++i) {
        const git_status_entry *entry = git_status_byindex(list, i);
        if (!entry) goto done;
        const git_diff_delta *delta = entry->index_to_workdir ? entry->index_to_workdir : entry->head_to_index;
        const char *name = delta ? delta->new_file.path : NULL;
        char flags[24];
        int n = snprintf(flags, sizeof(flags), "%04x\t", entry->status);
        if (!name || n <= 0 || (size_t)n >= sizeof(flags) || putstr(out, flags) ||
                putstr(out, name) || putstr(out, "\n")) goto done;
    }
    rc = count ? 0 : putstr(out, "clean\n");
done:
    git_status_list_free(list);
    return rc;
}

static int head_read(git_repository *repo, struct output *out)
{
    git_reference *head = NULL;
    git_commit *commit = NULL;
    char oid[128];
    int rc = -1;
    if (git_repository_head(&head, repo) != 0) goto done;
    const git_oid *id = git_reference_target(head);
    if (!id || git_commit_lookup(&commit, repo, id) != 0) goto done;
    const char *summary = git_commit_summary(commit);
    if (summary && git_oid_tostr(oid, sizeof(oid), id) && !putstr(out, oid) &&
            !putstr(out, " ") && !putstr(out, summary) && !putstr(out, "\n")) rc = 0;
done:
    git_commit_free(commit);
    git_reference_free(head);
    return rc;
}

static int diff_read(git_repository *repo, struct output *out)
{
    git_diff *diff = NULL;
    int rc = git_diff_index_to_workdir(&diff, repo, NULL, NULL);
    if (rc == 0) rc = git_diff_print(diff, GIT_DIFF_FORMAT_PATCH, diff_line, out);
    git_diff_free(diff);
    return rc;
}

JNIEXPORT jbyteArray JNICALL
Java_kr_kivilab_appbot_EmbeddedGitPilot_read(JNIEnv *env, jobject self, jstring path, jint verb)
{
    (void)self;
    if (verb < 0 || verb > 2 || path == NULL) return NULL;
    const char *local = (*env)->GetStringUTFChars(env, path, NULL);
    if (!local) return NULL;
    struct output out = {{0}, 0};
    git_repository *repo = NULL;
    jbyteArray bytes = NULL;
    int initialized = git_libgit2_init() > 0;
    if (initialized && !(git_libgit2_features() & (GIT_FEATURE_HTTPS | GIT_FEATURE_SSH)) &&
            git_repository_open_ext(&repo, local, GIT_REPOSITORY_OPEN_NO_SEARCH, NULL) == 0 &&
            !git_repository_is_bare(repo) &&
            (verb == 0 ? status_read(repo, &out) : verb == 1 ? head_read(repo, &out) : diff_read(repo, &out)) == 0) {
        bytes = (*env)->NewByteArray(env, (jsize)out.len);
        if (bytes && out.len) (*env)->SetByteArrayRegion(env, bytes, 0, (jsize)out.len, (const jbyte *)out.data);
    }
    git_repository_free(repo);
    if (initialized) git_libgit2_shutdown();
    (*env)->ReleaseStringUTFChars(env, path, local);
    return bytes;
}
