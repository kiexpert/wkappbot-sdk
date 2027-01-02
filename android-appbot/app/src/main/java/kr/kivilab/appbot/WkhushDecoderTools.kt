package kr.kivilab.appbot

import android.content.Context
import kr.kivilab.appbot.ui.WkhushDecoderContract
import kr.kivilab.appbot.ui.WkhushDecoderHost
import kr.kivilab.appbot.ui.WkhushDecoderImport
import org.json.JSONObject
import java.io.File

/**
 * Host MCP tool `wkhush_decoder_install`: the official import path for a pure-token wkhush
 * decoder package (`package.wkdec` + `release.json`). It copies the two files into the
 * app-private install root's `incoming/` folder from a source folder and hands them to the
 * existing boot contract (WkhushDecoderHost.boot -> WkhushDecoderStore.bootIncoming): release
 * pin, SHA-256, ABI, manifest, decoder smoke and the atomic swap stay in the store.
 * The answer carries the same `decoder_status` that `dictation_status` reports.
 *
 * Sources: `workspace` (default) is the app work folder `files/work/home`, the folder `exec`
 * writes (its default cwd is `work`); `saf` is a folder granted with `saf_grant` (Documents,
 * Download, ...). No switch and no extra limit is added: with no package installed the shipped
 * `wkhush_only` dictation path is unchanged.
 */
object WkhushDecoderTools {
    const val NAME = "wkhush_decoder_install"
    private const val USAGE = "usage: wkhush_decoder_install [{\"source\":\"workspace|saf\",\"path\":\"<folder>\",\"label\":\"<saf label>\"}]"

    private fun str(desc: String) = JSONObject().put("type", "string").put("description", desc)

    val TOOLS: List<Triple<String, String, JSONObject>> = listOf(
        Triple(NAME,
            "Install a pure-token wkhush syllable decoder package (package.wkdec + release.json) into the app-private install root and activate it now. " +
                "Copies the two files into noBackupFilesDir/wkhush-decoder/incoming/ and runs the existing host boot contract (release pin, SHA-256, ABI, manifest, decoder smoke, atomic swap). " +
                "Returns ok, state, version, labels, refs, last_error and the same decoder_status that dictation_status reports. " +
                "source=workspace (default) reads a folder under the app work folder files/work/home (where exec writes; its default cwd is work); " +
                "source=saf reads a folder granted with saf_grant (Documents, Download, ...; label default documents). " +
                "With no package installed the shipped wkhush_only dictation path is unchanged.",
            JSONObject()
                .put("source", str("workspace (default): the app work folder files/work/home; saf: a folder granted with saf_grant"))
                .put("path", str("Slash path of the folder holding package.wkdec and release.json below the source root; empty = the root. Files written by exec in its default cwd are under path \"work\""))
                .put("label", str("SAF grant label when source=saf (default documents)"))),
    )
    val NAMES: Set<String> = TOOLS.map { it.first }.toSet()
    val DESTRUCTIVE: Set<String> = setOf(NAME)

    /** A granted SAF folder (Documents, Download, ...) as an import source. */
    private class SafSource(private val ctx: Context, private val label: String, override val path: String) : WkhushDecoderImport.Source {
        override val kind: String get() = "saf"

        override fun copy(name: String, dest: File, maxBytes: Int) {
            val c = WkhushDecoderContract
            if (path.contains('\u0000') || path.startsWith("/")) c.refuse("path_invalid")
            val segments = path.split('/').filter { it.isNotEmpty() }
            if (segments.any { it == "." || it == ".." || it.contains('\\') }) c.refuse("path_invalid")
            val full = (segments + name).joinToString("/")
            val input = SafStore.openGranted(ctx, label, full, maxBytes.toLong())
            input.use { WkhushDecoderImport.copyBounded(it, dest, maxBytes) }
        }
    }

    private fun invalid(): JSONObject = JSONObject().put("ok", false).put("schema", WkhushDecoderImport.SCHEMA)
        .put("error", "invalid_arguments").put("message", USAGE)

    /** Runs one `wkhush_decoder_install` call; null when [name] is another tool. */
    fun call(ctx: Context, name: String, a: JSONObject): String? {
        if (name != NAME) return null
        return install(ctx, a).toString()
    }

    fun install(ctx: Context, a: JSONObject): JSONObject {
        val req = WkhushDecoderImport.parseRequest(a) ?: return invalid()
        val root = WkhushDecoderHost.root(ctx.noBackupFilesDir)
        val src: WkhushDecoderImport.Source = if (req.source == "workspace") {
            WkhushDecoderImport.WorkspaceSource(ExecTool.home(ctx.filesDir), req.path)
        } else {
            SafSource(ctx, req.label, req.path)
        }
        return WkhushDecoderImport.install(root, src)
    }
}
