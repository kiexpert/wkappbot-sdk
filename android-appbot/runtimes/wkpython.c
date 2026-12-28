/*
 * The phone's `python3`: python.org's Android release ships libpython only, so this is its launcher.
 *
 *   wkpython -c CODE [ARG...]   run CODE (the only way in: a script file, -m or stdin would skip the command gate)
 *   wkpython --wait             initialise, then read "work folder NUL code" from stdin up to EOF and run it
 *
 * One process runs one piece of code and exits, so nothing is left for the next call.
 * WKRT_HOME is the unpacked stdlib. The app's read-only native library folder is where this file itself lives.
 *
 * wkfs.c, linked in, keeps every write inside the work, HOME and temp folders and starts no program. On top of it an audit
 * hook added in C before the interpreter starts (Python code cannot remove it) names the refusal for programs and
 * forks, and keeps native code to the app's own: no ctypes, no extension from elsewhere, no tree delete.
 */
#define PY_SSIZE_T_CLEAN
#include <Python.h>
#include <dlfcn.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "wkfs.h"

#define MAX_REQUEST (64 * 1024)

static char libdir[PATH_MAX];

/* Run before a script's own code, only when the app names a script file (WKRT_FILE): sets __file__ and sys.argv as
 * python3 does for a file. WKRT_ARGV holds each argument preceded by ^A (ExecTool.encodeArgs). The code itself is the
 * judged text from stdin, never read from the path. */
static const char script_prelude[] =
    "import os as _wk_os, sys as _wk_sys\n"
    "_wk_file = _wk_os.environ.pop('WKRT_FILE')\n"
    "_wk_sys.argv = [_wk_file] + _wk_os.environ.pop('WKRT_ARGV', '').split('\\x01')[1:]\n"
    "__file__ = _wk_file\n"
    "del _wk_os, _wk_sys, _wk_file\n";

static int refuse(const char *what) {
    PyErr_Format(PyExc_PermissionError,
                 "refused on the phone: %s is not available to python3 (run shell commands with exec bash -c, "
                 "which the command gate judges)", what);
    return -1;
}

static int audit(const char *event, PyObject *args, void *data) {
    static const char *const denied[] = {
        "os.system", "os.exec", "os.posix_spawn", "os.spawn", "os.fork", "os.forkpty", "os.startfile",
        "pty.spawn", "subprocess.Popen", "_posixsubprocess.fork_exec", "shutil.rmtree", "sys.remote_exec", NULL};
    (void)data;
    for (int i = 0; denied[i]; i++)
        if (strcmp(event, denied[i]) == 0) return refuse(event);
    if (strncmp(event, "ctypes.", 7) == 0) return refuse("ctypes");
    /* "import" carries the file name only when a native extension is about to be loaded. */
    if (strcmp(event, "import") == 0 && PyTuple_Check(args) && PyTuple_GET_SIZE(args) > 1) {
        PyObject *name = PyTuple_GET_ITEM(args, 1);
        if (name != Py_None) {
            PyObject *bytes = NULL;
            char real[PATH_MAX];
            size_t n = strlen(libdir);
            if (!PyUnicode_FSConverter(name, &bytes)) return -1;
            int ok = realpath(PyBytes_AS_STRING(bytes), real) && strncmp(real, libdir, n) == 0 && real[n] == '/';
            Py_DECREF(bytes);
            if (!ok) return refuse("a native extension from outside the app");
        }
    }
    return 0;
}

static int fail(PyStatus status) {
    fprintf(stderr, "python3 could not start: %s\n", status.err_msg ? status.err_msg : "unknown error");
    return 70;
}

/* libssl, libcrypto and libsqlite3 for the extension modules: loaded by full path here, so no LD_LIBRARY_PATH is needed. */
static void preload(void) {
    static const char *const names[] = {"libcrypto_python.so", "libssl_python.so", "libsqlite3_python.so", NULL};
    for (int i = 0; names[i]; i++) {
        char path[PATH_MAX];
        if (snprintf(path, sizeof path, "%s/%s", libdir, names[i]) < (int)sizeof path) dlopen(path, RTLD_NOW | RTLD_GLOBAL);
    }
}

static int own_folder(void) {
    ssize_t n = readlink("/proc/self/exe", libdir, sizeof libdir - 1);
    if (n <= 0) return 0;
    libdir[n] = '\0';
    char *slash = strrchr(libdir, '/');
    if (!slash || slash == libdir) return 0;
    *slash = '\0';
    return 1;
}

static int start(const char *home, int argc, char **argv) {
    PyStatus status;
    PyPreConfig pre;
    PyConfig config;
    PyPreConfig_InitIsolatedConfig(&pre);
    pre.utf8_mode = 1;
    status = Py_PreInitialize(&pre);
    if (PyStatus_Exception(status)) return fail(status);
    if (PySys_AddAuditHook(audit, NULL) < 0) return 70;
    PyConfig_InitIsolatedConfig(&config);
    config.install_signal_handlers = 1;
    config.write_bytecode = 0; /* the stdlib folder is not writable by the code it runs */
    config.parse_argv = 0;
#if PY_VERSION_HEX >= 0x030E0000
    config.remote_debug = 0;
#endif
    status = PyConfig_SetBytesArgv(&config, argc, argv);
    /* without an executable path CPython takes itself for an embedded app and sends print() to logcat */
    char self[PATH_MAX];
    snprintf(self, sizeof self, "%.*s/libwkpython.so", PATH_MAX - 20, libdir);
    if (!PyStatus_Exception(status)) status = PyConfig_SetBytesString(&config, &config.executable, self);
    if (!PyStatus_Exception(status) && home) status = PyConfig_SetBytesString(&config, &config.home, home);
    if (!PyStatus_Exception(status)) status = Py_InitializeFromConfig(&config);
    PyConfig_Clear(&config);
    return PyStatus_Exception(status) ? fail(status) : 0;
}

/* SystemExit is handled inside PyRun_SimpleString: it finalises and exits with the code Python asked for. */
static int run(const char *code) {
    int result = PyRun_SimpleString(code) == 0 ? 0 : 1;
    return Py_FinalizeEx() < 0 ? 120 : result;
}

int main(int argc, char **argv) {
    const char *home = getenv("WKRT_HOME");
    if (!own_folder()) {
        fputs("python3: cannot find the app's library folder\n", stderr);
        return 70;
    }
    preload();
    const wk_places *places = wk_places_get();
    if (getenv("LD_PRELOAD") || getenv("LD_LIBRARY_PATH") || !places) {
        fputs("python3: the runtime is not set up\n", stderr);
        return 70;
    }
    if (wk_switched_off()) {
        fputs(WK_OFF_MESSAGE, stderr);
        return 126;
    }
    setenv("TMPDIR", places->temp_given, 1);
    /* OpenSSL loads whatever its configuration names; wkfs.c refuses foreign libraries, this keeps it from trying */
    setenv("OPENSSL_CONF", "/dev/null", 1);
    unsetenv("OPENSSL_MODULES");
    unsetenv("OPENSSL_ENGINES");
    if (argc == 2 && (strcmp(argv[1], "--version") == 0 || strcmp(argv[1], "-V") == 0)) {
        printf("Python %s\n", PY_VERSION);
        return 0;
    }
    if (argc >= 3 && strcmp(argv[1], "-c") == 0) {
        /* sys.argv is ["-c", ARG...], as with a real python3 -c. */
        char *code = argv[2];
        argv[2] = argv[1];
        int failed = start(home, argc - 2, argv + 2);
        return failed ? failed : run(code);
    }
    if (argc == 2 && strcmp(argv[1], "--wait") == 0) {
        static char request[MAX_REQUEST + 1];
        static char dash_c[] = "-c";
        char *args[] = {dash_c, NULL};
        size_t used = 0;
        ssize_t got = 0;
        int failed = start(home, 1, args);
        if (failed) return failed;
        while (used < MAX_REQUEST && (got = read(0, request + used, MAX_REQUEST - used)) > 0) used += (size_t)got;
        if (got < 0 || used >= MAX_REQUEST) {
            fputs("python3: the request could not be read\n", stderr);
            return 70;
        }
        if (used == 0) return 0; /* the app went away, or dropped this waiting process */
        request[used] = '\0';
        size_t cwd = strlen(request);
        if (cwd >= used) {
            fputs("python3: the request has no code\n", stderr);
            return 70;
        }
        if (chdir(request) != 0) {
            perror("python3: cannot enter the work folder");
            return 70;
        }
        if (getenv("WKRT_FILE") && PyRun_SimpleString(script_prelude) != 0) {
            Py_FinalizeEx();
            return 1;
        }
        return run(request + cwd + 1);
    }
    fputs("python3 on the phone runs code only as: python3 -c CODE (no script file, -m or stdin: the command gate "
          "could not see the code)\n", stderr);
    return 2;
}
