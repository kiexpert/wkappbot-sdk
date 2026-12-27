package kr.kivilab.appbot

import java.io.File
import java.nio.file.Paths

/**
 * Local files a judged node script loads with a relative literal, `require('./x')` or `require("../x")`.
 * Each file is read once (ExecTool.readOnce), judged by the harness on its own, and run from exactly those bytes:
 * node-boot.js serves the judged text, never the file on disk. A refused file stops the script with the gate's own text.
 *
 * Limits, chosen here: at most [MAX_MODULES] files, [MAX_TOTAL_BYTES] bytes in all, and each file at most the gate's
 * [ExecTool.MAX_SCRIPT_BYTES] (the gate cannot judge more). The file count bounds the number of gate calls; the total
 * keeps the launcher's environment block small.
 *
 * Not covered, on purpose: a non-literal require (node-boot.js still refuses it), and `import()` of a local file,
 * which node-boot.js refuses. A `require('./x')` that names no file is refused here, so the script fails before it runs.
 */
object ExecModules {
    const val MAX_MODULES = 8
    const val MAX_TOTAL_BYTES = 32 * 1024

    /** The relative literal in a require call; group 2 is the path as written. */
    private val REQUIRE = Regex("""require\(\s*(['"])(\.{1,2}/[^'"\\\r\n]+)\1\s*\)""")

    class Module(val path: String, val text: String)

    sealed class Collected {
        class Ok(val modules: List<Module>) : Collected()
        class Refused(val why: String) : Collected()
    }

    /** Walks the requires of the script, then of each module it finds, breadth first. [mainPath] is the script's canonical path. */
    fun collect(mainPath: String, mainText: String, workDir: File, appData: File?, home: File?): Collected {
        val found = LinkedHashMap<String, Module>()
        var total = 0
        val queue = ArrayDeque<Pair<String, String>>()
        queue.add(mainPath to mainText)
        while (queue.isNotEmpty()) {
            val (from, text) = queue.removeFirst()
            for (match in REQUIRE.findAll(text)) {
                val request = match.groupValues[2]
                val path = resolve(from, request) ?: return Collected.Refused("require('$request') names no local file")
                if (path == mainPath || found.containsKey(path)) continue
                if (found.size == MAX_MODULES) return Collected.Refused("the script loads more than $MAX_MODULES local files")
                val read = ExecTool.readOnce(File(path), workDir, appData, home)
                if (read is ExecTool.Read.Refused) return Collected.Refused("require('$request'): ${read.why}")
                val module = (read as ExecTool.Read.Text).text
                total += module.toByteArray(Charsets.UTF_8).size
                if (total > MAX_TOTAL_BYTES) return Collected.Refused("the script's local files are more than $MAX_TOTAL_BYTES bytes in all")
                found[path] = Module(path, module)
                queue.add(path to module)
            }
        }
        return Collected.Ok(found.values.toList())
    }

    /** The same order as node: the path as written, then with .js, then with .cjs; only an existing file counts. */
    fun resolve(from: String, request: String): String? {
        val dir = Paths.get(from).parent ?: return null
        val base = dir.resolve(request).normalize().toString()
        return listOf(base, "$base.js", "$base.cjs").firstOrNull { File(it).isFile }
    }
}
