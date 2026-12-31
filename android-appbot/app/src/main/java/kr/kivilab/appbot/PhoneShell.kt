package kr.kivilab.appbot

import java.io.File

/**
 * Which shell `exec bash -c` / `exec sh -c` runs on this phone, decided once per app start: the APK's own shell
 * (nativeLibraryDir/libwksh.so) when the Android version, the file and a short self-check allow it, else /system/bin/sh.
 * No Android types here, so the JVM unit tests run the decision and the self-check.
 */
object PhoneShell {
    const val WKSH = "wksh"
    const val SYSTEM = "system-sh"
    const val SYSTEM_PATH = "/system/bin/sh"
    /** The shell starts programs with a spawn call that first exists in this Android version. */
    const val MIN_SDK = 34

    class Choice(val name: String, val path: String, val reason: String?) {
        val isWksh: Boolean get() = name == WKSH
    }

    private fun system(reason: String) = Choice(SYSTEM, SYSTEM_PATH, reason)

    /** [check] runs the self-check and returns the failed row's name, or null. */
    fun choose(sdk: Int, binary: File, check: (File) -> String?): Choice = when {
        sdk < MIN_SDK -> system("Android API $sdk is below $MIN_SDK")
        !binary.canExecute() -> system("this APK carries no shell for this device")
        else -> {
            val failed = runCatching { check(binary) }.getOrElse { it.javaClass.simpleName }
            if (failed == null) Choice(WKSH, binary.path, null) else system("self-check failed: $failed")
        }
    }

    /** echo, a pipe into a program, an exit code, Korean text and a byte-exact copy of all 256 byte values. */
    fun selfCheck(shell: File, scratch: File, env: Map<String, String?>, kill: (Int) -> Unit, catPath: String = "/system/bin/cat"): String? {
        val dir = File(scratch, "shell-check-${System.nanoTime()}")
        if (!dir.mkdirs()) return "scratch folder"
        try {
            fun run(source: String) = ShellProcess.run(listOf(shell.path, "-c", source), dir, env, 10_000, kill)
            fun says(source: String, expect: String) = run(source).let { !it.getBoolean("timedOut") && it.getInt("exitCode") == 0 && it.getString("stdout") == expect }
            if (!says("echo ready", "ready\n")) return "echo"
            if (!says("echo piped | $catPath", "piped\n")) return "pipe"
            if (run("exit 7").getInt("exitCode") != 7) return "exit code"
            if (!says("echo 한글", "한글\n")) return "korean"
            val bytes = ByteArray(1024) { it.toByte() }
            File(dir, "in").writeBytes(bytes)
            if (run("cat in > out").getInt("exitCode") != 0 || !File(dir, "out").let { it.isFile && it.readBytes().contentEquals(bytes) }) return "byte copy"
            return null
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * [bin]/nohup points at the APK's script, [bin]/wkappbot at the app's CLI bridge (libwkcli.so: the read-only skill
     * catalogue only, [CliBroker]) and [bin]/wkhippo at its read-only session reader (libwkhippo.so, [HippoBroker]);
     * redone when an update moved the native library folder. Returns [bin].
     */
    @Synchronized
    fun linkPrograms(bin: File, shipped: File): File {
        link(File(bin, "nohup"), File(shipped, "libwknohup.so"))
        link(File(bin, "wkappbot"), File(shipped, "libwkcli.so"))
        link(File(bin, "wkhippo"), File(shipped, "libwkhippo.so"))
        return bin
    }

    /** [bin]/bash is [shellPath], for a program that looks up `bash` in PATH itself (agy does); the phone has none. */
    @Synchronized
    fun linkShell(bin: File, shellPath: String) = link(File(bin, "bash"), File(shellPath))

    private fun link(at: File, target: File) {
        runCatching {
            val link = at.toPath()
            if (!java.nio.file.Files.isSymbolicLink(link) || java.nio.file.Files.readSymbolicLink(link) != target.toPath()) {
                at.parentFile?.mkdirs()
                java.nio.file.Files.deleteIfExists(link)
                java.nio.file.Files.createSymbolicLink(link, target.toPath())
            }
        }
    }

    /** PATH with the app's own programs first (its `nohup`), then what it was, /system/bin and what the app ships. */
    fun path(bin: File, inherited: String?, shipped: String): String =
        (listOf(bin.path) + inherited.orEmpty().split(':') + "/system/bin" + shipped).filter { it.isNotEmpty() }.distinct().joinToString(":")

    /** HOME is [home] (ExecTool.home), TMPDIR the app's cache; PATH keeps /system/bin and what the app ships; no profile is read. */
    fun environment(home: File, tmp: File, path: String, shell: String): Map<String, String?> {
        return mapOf("HOME" to home.path, "TMPDIR" to tmp.path, "PATH" to path, "SHELL" to shell,
            "ENV" to null, "BASH_ENV" to null)
    }

    /** `bash` inside a command is the same shell again. */
    fun shim(shellPath: String): String = "bash() { '" + shellPath.replace("'", "'\\''") + "' \"\$@\"; }; "
}
