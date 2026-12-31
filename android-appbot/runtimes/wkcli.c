/* wkcli: the phone's `wkappbot` command for the shells the app starts (agy, exec). usage: wkappbot ARGS...
 *
 * It sends its arguments to the app (CliBroker.kt) over the abstract socket named in WKAPPBOT_CLI_SOCKET and prints the
 * app's answer. The app answers only the read-only skill catalogue verbs (skill read|search|list, reflex <words>) and
 * refuses every other verb: nothing sent here starts a program, reads a file or changes anything.
 * The same file is compiled a second time as libwkhippo.so (`exec wkhippo` / the `wkhippo` link in PATH) with
 * -DWKCLI_NAME='"wkhippo"' -DWKCLI_ENV='"WKHIPPO_SOCKET"': its arguments go to HippoBroker.kt, the app's read-only
 * reader of its own recorded session files (help | stats | list | search); every other verb is refused there.
 * wkhippo is also built with -DWKCLI_TOKEN='"WKHIPPO_TOKEN"': that variable's value ("-" when unset) is sent ahead of the
 * arguments, and the app answers only over the recordings of the caller it gave the token to.
 * Wire: each argument, then a NUL, then one more NUL; back: '0' (ok) or '1' (failed), then the UTF-8 text.
 * Exit: 0 the app answered ok, 1 the app refused or failed (its text is printed), 2 the app could not be reached. */
#ifndef WKCLI_NAME
#define WKCLI_NAME "wkappbot"
#endif
#ifndef WKCLI_ENV
#define WKCLI_ENV "WKAPPBOT_CLI_SOCKET"
#endif
#define _GNU_SOURCE
#include <errno.h>
#include <signal.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#define LIMIT (64 * 1024)
#define SECONDS 60

static int no(const char *why) {
    fprintf(stderr, WKCLI_NAME ": %s\n", why);
    return 2;
}

static int send_all(int fd, const char *data, size_t length) {
    while (length > 0) {
        ssize_t n = send(fd, data, length, MSG_NOSIGNAL);
        if (n <= 0) return 0;
        data += n;
        length -= (size_t)n;
    }
    return 1;
}

int main(int argc, char **argv) {
    const char *name = getenv(WKCLI_ENV);
    if (name == NULL || *name == '\0') return no("this shell was not started by the app (" WKCLI_ENV " is not set)");
    size_t name_length = strlen(name);
    struct sockaddr_un address = {.sun_family = AF_UNIX};
    if (name_length >= sizeof address.sun_path - 1) return no("the socket name is too long");
    size_t length = 1; /* the empty argument that ends the request */
#ifdef WKCLI_TOKEN
    const char *token = getenv(WKCLI_TOKEN);
    if (token == NULL || *token == '\0') token = "-";
    length += strlen(token) + 1;
#endif
    for (int i = 1; i < argc; i++) {
        size_t arg = strlen(argv[i]);
        if (arg == 0) return no("an empty argument cannot be sent");
        length += arg + 1;
        if (length > LIMIT) return no("the arguments are too long");
    }
    signal(SIGPIPE, SIG_IGN);
    alarm(SECONDS); /* any wait past this ends the command */

    memcpy(address.sun_path + 1, name, name_length); /* the abstract namespace: a leading zero byte */
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0 || connect(fd, (struct sockaddr *)&address, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + name_length)))
        return no("the app does not answer");
    struct ucred peer;
    socklen_t size = sizeof peer;
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &size) || peer.uid != getuid()) return no("not the app's socket");

#ifdef WKCLI_TOKEN
    if (!send_all(fd, token, strlen(token)) || !send_all(fd, "", 1)) return no("the arguments were not sent");
#endif
    for (int i = 1; i < argc; i++) {
        if (!send_all(fd, argv[i], strlen(argv[i])) || !send_all(fd, "", 1)) return no("the arguments were not sent");
    }
    if (!send_all(fd, "", 1)) return no("the arguments were not sent");

    char status;
    ssize_t first = read(fd, &status, 1);
    if (first != 1 || (status != '0' && status != '1')) return no("the app gave no answer");
    char buffer[8192];
    for (;;) {
        ssize_t n = read(fd, buffer, sizeof buffer);
        if (n < 0) {
            if (errno == EINTR) continue;
            return no("the answer was cut");
        }
        if (n == 0) break;
        if (fwrite(buffer, 1, (size_t)n, stdout) != (size_t)n) return no("the answer could not be printed");
    }
    if (fflush(stdout) != 0) return no("the answer could not be printed");
    return status == '0' ? 0 : 1;
}
