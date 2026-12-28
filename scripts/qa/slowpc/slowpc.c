/* slowpc.so -- preloaded by slowpc-linux.mjs: every STARTED program whose name is in SLOWPC_NAMES waits first.
   A constructor runs once per exec, so a fork alone is never delayed. Logs time, name, delay and pid; never arguments. */
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

__attribute__((constructor)) static void slowpc(void) {
  int keep = errno;
  const char *names = getenv("SLOWPC_NAMES"), *ms = getenv("SLOWPC_MS"), *log = getenv("SLOWPC_LOG");
  char exe[4096], key[300], line[400];
  ssize_t n = names && ms && log ? readlink("/proc/self/exe", exe, sizeof exe - 1) : -1;
  if (n > 0) {
    exe[n] = 0;
    const char *name = strrchr(exe, '/') ? strrchr(exe, '/') + 1 : exe;
    int k = snprintf(key, sizeof key, ",%s", name);
    const char *at = names;
    while (k < (int)sizeof key && (at = strstr(at, key)) && at[k] != ',' && at[k] != '*') at++;
    if (k < (int)sizeof key && at) {
      long wait = atol(ms) * (at[k] == '*' ? atol(at + k + 1) : 1);
      struct timespec now, left = { wait / 1000, wait % 1000 * 1000000L };
      clock_gettime(CLOCK_REALTIME, &now);
      while (nanosleep(&left, &left) == -1 && errno == EINTR) {}
      int fd = open(log, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
      if (fd >= 0) {
        int len = snprintf(line, sizeof line, "%lld %s %ld %d\n", now.tv_sec * 1000LL + now.tv_nsec / 1000000, name, wait, getpid());
        if (write(fd, line, len) < 0) {}
        close(fd);
      }
    }
  }
  errno = keep;
}
