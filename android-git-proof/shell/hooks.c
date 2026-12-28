/* Hooks are never skipped in silence: a hook git would run is run and obeyed, or the command is refused by its name.
 * On the phone (WK_PROC set) the hook's own text goes to the app, which judges it like any command before it runs, so
 * a hook cannot do what a typed command may not. Elsewhere it runs under /bin/sh. Only sh and bash hooks can run. */
#include "wkgit.h"
#include <fcntl.h>
#include <limits.h>
#include <signal.h>
#include <stddef.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>

#define HOOK_MAX 8192

/* 1 and its path when git would run this hook: it is in the hooks folder and may be executed. */
static int find(git_repository *repo, const char *name, char *path, size_t size) {
    git_config *cfg = NULL, *snap = NULL;
    const char *dir = NULL, *work = git_repository_workdir(repo);
    char folder[PATH_MAX];
    if (!git_repository_config(&cfg, repo) && !git_config_snapshot(&snap, cfg)) (void)git_config_get_string(&dir, snap, "core.hookspath");
    if (!dir) snprintf(folder, sizeof folder, "%shooks", git_repository_commondir(repo));
    else if (dir[0] == '/') snprintf(folder, sizeof folder, "%s", dir);
    else if (dir[0] == '~' && dir[1] == '/' && getenv("HOME")) snprintf(folder, sizeof folder, "%s/%s", getenv("HOME"), dir + 2);
    else snprintf(folder, sizeof folder, "%s%s", work ? work : git_repository_path(repo), dir);
    git_config_free(snap);
    git_config_free(cfg);
    return (size_t)snprintf(path, size, "%s/%s", folder, name) < size && !access(path, X_OK);
}

/* The hook's text when it is a shell script short enough to be judged; 0 otherwise. */
static int shell_text(const char *path, char *text) {
    FILE *f = fopen(path, "rb");
    if (!f) return 0;
    size_t n = fread(text, 1, HOOK_MAX + 1, f);
    fclose(f);
    if (n == 0 || n > HOOK_MAX || memchr(text, 0, n)) return 0;
    text[n] = 0;
    char first[128] = "";
    memcpy(first, text, n < sizeof first - 1 ? n : sizeof first - 1);
    first[strcspn(first, "\r\n")] = 0;
    if (strncmp(first, "#!", 2)) return 1; /* git runs such a file with the shell */
    const char *word = strstr(first, "env ") ? strstr(first, "env ") + 4 : strrchr(first, '/') ? strrchr(first, '/') + 1 : first + 2;
    return !strcmp(word, "sh") || !strcmp(word, "bash");
}

typedef struct { char *p; size_t n, cap; } buf;
static void add(buf *b, const char *s, size_t len) {
    if (b->n + len + 1 > b->cap) {
        size_t cap = (b->n + len + 1) * 2;
        char *p = realloc(b->p, cap);
        if (!p) return;
        b->p = p; b->cap = cap;
    }
    memcpy(b->p + b->n, s, len);
    b->n += len;
    b->p[b->n] = 0;
}
static void text_of(buf *b, const char *s) { add(b, s, strlen(s)); }
static void json_string(buf *b, const char *s) {
    add(b, "\"", 1);
    for (; *s; s++) {
        unsigned char c = (unsigned char)*s;
        char esc[8];
        if (c == '"' || c == '\\') { esc[0] = '\\'; esc[1] = (char)c; add(b, esc, 2); }
        else if (c < 0x20) { snprintf(esc, sizeof esc, "\\u%04x", c); add(b, esc, 6); }
        else add(b, s, 1);
    }
    add(b, "\"", 1);
}
static void quoted(buf *b, const char *s) { /* one shell word */
    text_of(b, "'");
    for (; *s; s++) if (*s == '\'') text_of(b, "'\\''"); else add(b, s, 1);
    text_of(b, "'");
}

/* Prints the value of a JSON string member of the app's answer to the stream; the answer is the app's own writing. */
static void print_member(const char *json, const char *key, FILE *to) {
    const char *at = strstr(json, key);
    if (!at) return;
    for (at += strlen(key); *at && *at != '"'; at++) if (*at != ':' && *at != ' ') return;
    if (!*at) return;
    for (at++; *at && *at != '"'; at++) {
        if (*at != '\\') { fputc(*at, to); continue; }
        if (!*++at) return;
        if (*at == 'n') fputc('\n', to);
        else if (*at == 't') fputc('\t', to);
        else if (*at == 'u' && at[1] && at[2] && at[3] && at[4]) { fputc('?', to); at += 4; }
        else fputc(*at, to);
    }
}

/* The exit code of the script run by the app, or 126 when it was refused or could not be run. */
static int ask_app(const char *address, const char *script, const char *cwd, const char *gitdir, const char *input) {
    struct sockaddr_un to;
    size_t len = strlen(address);
    memset(&to, 0, sizeof to);
    to.sun_family = AF_UNIX;
    if (len + 1 > sizeof to.sun_path) return 126;
    memcpy(to.sun_path + 1, address, len); /* the abstract namespace starts with a zero byte */
    int fd = socket(AF_UNIX, SOCK_STREAM, 0), code = 126;
    if (fd < 0 || connect(fd, (struct sockaddr *)&to, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + len))) goto out;
    buf q = {0};
    text_of(&q, "{\"argv\":[\"sh\",\"-c\",");
    json_string(&q, script);
    text_of(&q, "],\"cwd\":");
    json_string(&q, cwd);
    text_of(&q, ",\"env\":{\"GIT_DIR\":");
    json_string(&q, gitdir);
    text_of(&q, "},\"input\":");
    if (input) json_string(&q, input); else text_of(&q, "null");
    text_of(&q, "}\n");
    for (size_t sent = 0; q.p && sent < q.n;) {
        ssize_t w = send(fd, q.p + sent, q.n - sent, MSG_NOSIGNAL);
        if (w <= 0) break;
        sent += (size_t)w;
    }
    free(q.p);
    buf a = {0};
    char chunk[4096];
    for (ssize_t r; a.n < (1u << 20) && (r = read(fd, chunk, sizeof chunk)) > 0;) add(&a, chunk, (size_t)r);
    if (a.p) {
        print_member(a.p, "\"refused\"", stderr);
        print_member(a.p, "\"stdout\"", stdout);
        print_member(a.p, "\"stderr\"", stderr);
        /* passed only when the answer carries a real number and nothing says it did not run */
        const char *exit_at = strstr(a.p, "\"exitCode\":");
        if (exit_at && exit_at[11] >= '0' && exit_at[11] <= '9') code = atoi(exit_at + 11);
        if (strstr(a.p, "\"refused\"")) code = 126;
        if (strstr(a.p, "\"timedOut\":true")) code = 124;
    }
    free(a.p);
out:
    if (fd >= 0) close(fd);
    return code;
}

static int run_here(const char *path, const char *const *args, const char *cwd, const char *gitdir, const char *input) {
    int pipe_fd[2] = {-1, -1};
    if (input && pipe(pipe_fd)) return 126;
    fflush(NULL);
    pid_t pid = fork();
    if (pid < 0) return 126;
    if (pid == 0) {
        const char *argv[8] = {"sh", path};
        for (int i = 0; i < 5 && args && args[i]; i++) argv[2 + i] = args[i];
        if (input) { dup2(pipe_fd[0], 0); close(pipe_fd[0]); close(pipe_fd[1]); }
        if (chdir(cwd) || setenv("GIT_DIR", gitdir, 1)) _exit(126);
        execv("/bin/sh", (char *const *)argv);
        execv("/system/bin/sh", (char *const *)argv);
        _exit(127);
    }
    if (input) {
        close(pipe_fd[0]);
        void (*before)(int) = signal(SIGPIPE, SIG_IGN); /* a hook need not read its input */
        if (write(pipe_fd[1], input, strlen(input)) < 0) {}
        close(pipe_fd[1]);
        signal(SIGPIPE, before);
    }
    int status = 0;
    if (waitpid(pid, &status, 0) != pid) return 126;
    return WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status);
}

int wk_hook(git_repository *repo, const char *name, const char *const *args, const char *input) {
    char path[PATH_MAX], text[HOOK_MAX + 2];
    if (!find(repo, name, path, sizeof path)) return 0;
    if (!shell_text(path, text)) {
        fprintf(stderr, "git: refused: the %s hook is not a shell script the phone can run\n", name);
        return 126;
    }
    const char *work = git_repository_workdir(repo), *gitdir = git_repository_path(repo);
    const char *cwd = work ? work : gitdir, *app = getenv("WK_PROC");
    int code;
    if (app && *app) {
        buf script = {0};
        text_of(&script, "set --");
        for (int i = 0; args && args[i]; i++) { text_of(&script, " "); quoted(&script, args[i]); }
        text_of(&script, "\n");
        text_of(&script, text);
        code = script.p ? ask_app(app, script.p, cwd, gitdir, input) : 126;
        free(script.p);
    } else code = run_here(path, args, cwd, gitdir, input);
    if (code) fprintf(stderr, "git: the %s hook failed (exit %d)\n", name, code);
    return code;
}

/* Hooks this program has no road for: when one exists the command is refused, by name. */
int wk_hook_refuse(git_repository *repo, const char *const *names) {
    char path[PATH_MAX];
    for (; *names; names++)
        if (find(repo, *names, path, sizeof path)) {
            fprintf(stderr, "git: refused: the repository has a %s hook, which this git cannot run\n", *names);
            return 1;
        }
    return 0;
}

char *wk_commit_message(git_repository *repo, const char *text, const char *source) {
    char path[PATH_MAX];
    if ((size_t)snprintf(path, sizeof path, "%sCOMMIT_EDITMSG", git_repository_path(repo)) >= sizeof path) return NULL;
    FILE *f = fopen(path, "wb");
    if (!f || fputs(text, f) < 0 || fclose(f)) return NULL;
    const char *prepare[] = {path, source, NULL}, *check[] = {path, NULL};
    if (wk_hook(repo, "prepare-commit-msg", prepare, NULL) || wk_hook(repo, "commit-msg", check, NULL)) return NULL;
    /* a hook may rewrite the message */
    buf b = {0};
    char chunk[4096];
    if (!(f = fopen(path, "rb"))) return NULL;
    for (size_t n; (n = fread(chunk, 1, sizeof chunk, f)) > 0;) add(&b, chunk, n);
    fclose(f);
    git_buf clean = {0};
    char *result = NULL;
    if (b.p && !git_message_prettify(&clean, b.p, 0, '#') && clean.size) result = strdup(clean.ptr);
    else fputs("Aborting commit due to empty commit message.\n", stderr);
    git_buf_dispose(&clean);
    free(b.p);
    return result;
}
