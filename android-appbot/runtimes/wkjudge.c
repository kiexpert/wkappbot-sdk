/* wkjudge: asks the app whether a command may run. usage: wkjudge SOCKET TIMEOUT_SECONDS < "the command as a JSON string"
 *
 * The family hook is plain shell; a command too long for its gate is judged by the app itself (JudgeBroker.kt). The
 * socket only judges: nothing sent to it runs. Exit 0 only for the answer "allow"; everything else is 2: no socket, a
 * socket owned by another uid, a late, cut or different answer. */
#define _GNU_SOURCE
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#define LIMIT (64 * 1024)

static int no(const char *why) {
    fprintf(stderr, "wkjudge: %s\n", why);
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
    static char request[LIMIT + 1];
    if (argc != 3) return no("usage: wkjudge SOCKET TIMEOUT_SECONDS");
    int seconds = atoi(argv[2]);
    size_t name = strlen(argv[1]);
    struct sockaddr_un address = {.sun_family = AF_UNIX};
    if (seconds <= 0 || name == 0 || name >= sizeof address.sun_path - 1) return no("bad arguments");
    alarm((unsigned)seconds); /* the default action ends the process: any wait past this is a refusal */

    size_t length = fread(request, 1, sizeof request, stdin);
    if (length == 0 || length > LIMIT || memchr(request, '\n', length) || memchr(request, '\0', length))
        return no("the command cannot be sent");

    memcpy(address.sun_path + 1, argv[1], name); /* the abstract namespace: a leading zero byte */
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0 || connect(fd, (struct sockaddr *)&address, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + name)))
        return no("the app does not answer");
    struct ucred peer;
    socklen_t size = sizeof peer;
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &size) || peer.uid != getuid()) return no("not the app's socket");
    if (!send_all(fd, "judge ", 6) || !send_all(fd, request, length) || !send_all(fd, "\n", 1))
        return no("the command was not sent");

    char reply[16];
    size_t got = 0;
    while (got < sizeof reply) {
        ssize_t n = read(fd, reply + got, sizeof reply - got);
        if (n <= 0) break;
        got += (size_t)n;
    }
    return got == 6 && memcmp(reply, "allow\n", 6) == 0 ? 0 : no("refused");
}
