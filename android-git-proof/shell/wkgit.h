/* A small `git` for the phone shell, on the libgit2 the app already ships. It answers like git for the verbs and options
 * it has; anything else prints one "unsupported" line and exits non-zero. It never skips a hook or a certificate
 * check. */
#ifndef WKGIT_H
#define WKGIT_H
#include <git2.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

/* Every verb: argv[0] is the verb itself. The return value is the exit code. */
int cmd_init(int argc, char **argv);
int cmd_add(int argc, char **argv);
int cmd_rm(int argc, char **argv);
int cmd_mv(int argc, char **argv);
int cmd_commit(int argc, char **argv);
int cmd_status(int argc, char **argv);
int cmd_check_ignore(int argc, char **argv);
int cmd_branch(int argc, char **argv);
int cmd_switch(int argc, char **argv);
int cmd_checkout(int argc, char **argv);
int cmd_tag(int argc, char **argv);
int cmd_show_ref(int argc, char **argv);
int cmd_symbolic_ref(int argc, char **argv);
int cmd_cat_file(int argc, char **argv);
int cmd_ls_tree(int argc, char **argv);
int cmd_ls_files(int argc, char **argv);
int cmd_log(int argc, char **argv);
int cmd_rev_parse(int argc, char **argv);
int cmd_merge(int argc, char **argv);
int cmd_stash(int argc, char **argv);
int cmd_clone(int argc, char **argv);
int cmd_fetch(int argc, char **argv);
int cmd_push(int argc, char **argv);
int cmd_ls_remote(int argc, char **argv);

/* main.c */
int wk_unsupported(const char *verb, const char *what);      /* prints "git: unsupported: verb what", returns 129 */
int wk_fail(const char *message);                            /* prints "fatal: message[: libgit2 detail]", returns 128 */
git_repository *wk_repo(void);                               /* the repository of the current folder, or NULL after wk_fail */
/* paths typed by the user are relative to the current folder; libgit2 wants them relative to the work tree */
int wk_repo_path(git_repository *repo, const char *typed, char *out, size_t size);
/* hooks.c: 0 when there is no such hook or it passed; otherwise the command must not go on */
/* 1 when a folder on the way to this work-tree path is a link or not a folder, so the path may lead elsewhere */
int wk_beyond_link(git_repository *repo, const char *rel);
/* hooks.c: */
int wk_hook(git_repository *repo, const char *name, const char *const *args, const char *input);
/* the message after prepare-commit-msg and commit-msg, to be freed; NULL when a hook stopped the commit */
char *wk_commit_message(git_repository *repo, const char *text, const char *source);
int wk_hook_refuse(git_repository *repo, const char *const *names);
#endif
