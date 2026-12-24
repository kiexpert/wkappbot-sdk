/* Where python3 and node may write (work, HOME and temp folders), and the fixed way node is started. */
#include <limits.h>

typedef struct {
    char work[PATH_MAX];         /* real path of the work folder (Documents, else the app's files folder) */
    char temp[PATH_MAX];         /* real path of the app's temp folder for runtimes */
    char home[PATH_MAX];         /* real path of HOME, the app's files/work/home */
    char app_runtimes[PATH_MAX]; /* the unpacked stdlib and links: read, never written */
    char app_data[PATH_MAX];     /* the app's whole data folder: otherwise not even read */
    char package_name[256];
    char work_given[PATH_MAX];   /* the same folders as the app names them (before links are resolved) */
    char temp_given[PATH_MAX];
    char home_given[PATH_MAX];
} wk_places;

/* The owner switched python3 and node off in Settings: <data>/files/runtimes-off exists. */
int wk_switched_off(void);
#define WK_OFF_MESSAGE "python3 and node are switched off in the app's settings\n"

/* NULL when this binary does not live in an installed app's library folder. */
const wk_places *wk_places_get(void);

#define WK_NODE_ARGS 16
/* The only arguments libwknode.so accepts before "--": fills `out` (without the NULL) and returns how many. */
int wk_node_args(const char *out[WK_NODE_ARGS]);
