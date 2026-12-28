/* libwkdotnet.so: starts the managed tools inside the app. Android executes only files of the native library folder,
 * and the .NET single-file and apphost forms expect the DLLs beside the program, so this host loads libcoreclr.so from
 * its own folder and runs wktools.dll from the folder named by WKDOTNET_APP, which holds nothing but data.
 *
 * usage: wkdotnet ARG...   (WKDOTNET_APP=<folder of *.dll>) */
#include <dirent.h>
#include <dlfcn.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

typedef int (*initialize_fn)(const char *, const char *, int, const char **, const char **, void **, unsigned int *);
typedef int (*execute_fn)(void *, unsigned int, int, const char **, const char *, unsigned int *);
typedef int (*shutdown_fn)(void *, unsigned int, int *);

static int fail(const char *what, const char *detail) {
    fprintf(stderr, "wkdotnet: %s: %s\n", what, detail ? detail : "");
    return 125;
}

int main(int argc, char **argv) {
    char self[PATH_MAX], path[PATH_MAX + 64];
    ssize_t n = readlink("/proc/self/exe", self, sizeof self - 1);
    if (n < 0) return fail("own path", "not readable");
    self[n] = 0;
    char *slash = strrchr(self, '/');
    if (!slash) return fail("own path", self);
    *slash = 0;
    const char *app = getenv("WKDOTNET_APP");
    if (!app || !*app) return fail("WKDOTNET_APP", "not set");

    DIR *dir = opendir(app);
    if (!dir) return fail("no such folder", app);
    size_t size = 1, used = 0;
    char *tpa = calloc(1, size);
    for (struct dirent *e; tpa && (e = readdir(dir));) {
        size_t len = strlen(e->d_name);
        if (len < 4 || strcmp(e->d_name + len - 4, ".dll")) continue;
        size += strlen(app) + len + 2;
        tpa = realloc(tpa, size);
        if (tpa) used += (size_t)snprintf(tpa + used, size - used, "%s/%s:", app, e->d_name);
    }
    closedir(dir);
    if (!tpa || !used) return fail("no managed files in", app);

    snprintf(path, sizeof path, "%s/libcoreclr.so", self);
    void *runtime = dlopen(path, RTLD_NOW | RTLD_GLOBAL);
    if (!runtime) return fail("load", dlerror());
    initialize_fn initialize = (initialize_fn)dlsym(runtime, "coreclr_initialize");
    execute_fn execute = (execute_fn)dlsym(runtime, "coreclr_execute_assembly");
    shutdown_fn stop = (shutdown_fn)dlsym(runtime, "coreclr_shutdown_2");
    if (!initialize || !execute || !stop) return fail("runtime", "hosting functions are missing");

    const char *keys[] = {"TRUSTED_PLATFORM_ASSEMBLIES", "APP_PATHS", "APP_CONTEXT_BASE_DIRECTORY",
                          "NATIVE_DLL_SEARCH_DIRECTORIES", "System.Globalization.Invariant"};
    char base[PATH_MAX];
    snprintf(base, sizeof base, "%s/", app);
    const char *values[] = {tpa, app, base, self, "true"};
    setenv("DOTNET_SYSTEM_GLOBALIZATION_INVARIANT", "1", 1);
    void *host = NULL;
    unsigned int domain = 0, result = 125;
    snprintf(path, sizeof path, "%s/libwkdotnet.so", self);
    int rc = initialize(path, "wktools", 5, keys, values, &host, &domain);
    if (rc < 0) return fail("coreclr_initialize", "failed");
    snprintf(path, sizeof path, "%s/wktools.dll", app);
    rc = execute(host, domain, argc - 1, (const char **)argv + 1, path, &result);
    if (rc < 0) return fail("coreclr_execute_assembly", path);
    int latched = 0;
    stop(host, domain, &latched);
    fflush(NULL);
    return latched ? latched : (int)result;
}
