package kr.kivilab.appbot

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.JsonReader
import android.util.JsonToken
import kr.kivilab.appbot.skillhistory.LocalSkillGit
import kr.kivilab.appbot.skillhistory.SkillMerge
import org.json.JSONObject
import java.io.IOException
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.UUID

/** Local-only checkpoints for a single selected skill. No network or MCP endpoint. */
internal class SkillRecoveryStore(private val context: Context) {
    data class Edit(val id: String, val base: Map<String, String>, val fields: Map<String, String>)
    data class Loaded(val edit: Edit, val head: String)
    data class Preview(val edit: Edit, val expectedHead: String?, val result: SkillMerge.Result)

    private fun repo(id: String) =
        LocalSkillGit(context.filesDir.toPath().resolve("local-skill-history-v1"), id)

    fun load(id: String): Loaded? = repo(id).load()?.let {
        val edit = decode(it.bytes())
        check(edit.id == id) { "Skill ID does not match history" }
        Loaded(edit, it.head)
    }

    fun save(edit: Edit, expectedHead: String?): String = repo(edit.id).save(expectedHead, encode(edit))

    fun preview(id: String, currentCatalog: Map<String, String>, backup: Edit): Preview {
        require(backup.id == id) { "This backup belongs to a different skill" }
        val loaded = load(id)
        val effective = loaded?.edit?.fields ?: currentCatalog
        val result = SkillMerge.merge(backup.base, effective, backup.fields)
        // Keep the catalog baseline of the active checkout; a fresh restore uses the current catalog.
        val content = Edit(id, loaded?.edit?.base ?: currentCatalog, result.fields)
        return Preview(content, loaded?.head, result)
    }

    fun apply(preview: Preview): String {
        check(preview.result.conflicts.isEmpty()) { "Resolve conflicts before applying" }
        return save(preview.edit, preview.expectedHead)
    }

    fun importDocument(uri: Uri): Edit {
        require(uri.scheme == "content")
        return decode(readDocument(uri))
    }

    /** Never overwrite an older good snapshot; use a new provider document and verify its bytes. */
    fun exportNew(id: String, treeUri: Uri, expectedHead: String? = null, beforeWrite: () -> Unit = {}): Uri {
        require(treeUri.scheme == "content" && DocumentsContract.isTreeUri(treeUri))
        val saved = load(id) ?: throw IOException("Save a local edit first")
        check(expectedHead == null || saved.head == expectedHead) { "Local revision changed before backup" }
        val bytes = encode(saved.edit)
        val parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
        beforeWrite()
        val target = DocumentsContract.createDocument(context.contentResolver, parent, "application/json",
            "WKAppBot-skill-${id.replace('/', '-')}-${UUID.randomUUID()}.json")
            ?: throw IOException("Document provider could not create the backup")
        try {
            beforeWrite()
            context.contentResolver.openOutputStream(target, "w")?.use { it.write(bytes) }
                ?: throw IOException("Document provider could not write the backup")
            if (!readDocument(target).contentEquals(bytes)) throw IOException("Backup read-back did not match")
            return target
        } catch (error: Exception) {
            // Only the newly created document is eligible for cleanup; never replace old snapshots.
            runCatching {
                beforeWrite()
                DocumentsContract.deleteDocument(context.contentResolver, target)
            }
            throw error
        }
    }

    private fun readDocument(uri: Uri): ByteArray = context.contentResolver.openInputStream(uri)?.use {
        LocalSkillGit.readBounded(it, LocalSkillGit.MAX_SNAPSHOT)
    } ?: throw IOException("Document provider could not open the selected file")

    companion object {
        private fun quote(s: String) = JSONObject.quote(s)

        fun fieldsText(fields: Map<String, String>): String = fields.toSortedMap().entries
            .joinToString(",", "{", "}") { (k, v) -> "${quote(k)}:$v" }

        fun parseFields(text: String): Map<String, String> = json(text) { readFields(it, 0) }

        fun encode(edit: Edit): ByteArray {
            require(LocalSkillGit.validId(edit.id))
            val bytes = ("{\"version\":1,\"id\":${quote(edit.id)},\"base\":${fieldsText(edit.base)}," +
                "\"fields\":${fieldsText(edit.fields)}}").toByteArray(Charsets.UTF_8)
            require(bytes.size <= LocalSkillGit.MAX_SNAPSHOT) { "Skill backup is too large" }
            return bytes
        }

        fun decode(bytes: ByteArray): Edit {
            val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            return json(text) { reader ->
                var id: String? = null
                var base: Map<String, String>? = null
                var fields: Map<String, String>? = null
                var version: Int? = null
                val seen = mutableSetOf<String>()
                reader.beginObject()
                while (reader.hasNext()) {
                    val key = reader.nextName()
                    require(seen.add(key)) { "Duplicate backup field" }
                    when (key) {
                        "version" -> version = reader.nextInt()
                        "id" -> id = reader.nextString()
                        "base" -> base = readFields(reader, 0)
                        "fields" -> fields = readFields(reader, 0)
                        else -> throw IOException("Unknown backup field")
                    }
                }
                reader.endObject()
                val skill = requireNotNull(id)
                require(version == 1 && LocalSkillGit.validId(skill)) { "Unsupported skill backup" }
                Edit(skill, requireNotNull(base), requireNotNull(fields))
            }
        }

        private fun <T> json(text: String, read: (JsonReader) -> T): T {
            require(text.toByteArray(Charsets.UTF_8).size <= LocalSkillGit.MAX_SNAPSHOT)
            return JsonReader(StringReader(text)).use {
                it.isLenient = false
                val value = read(it)
                require(it.peek() == JsonToken.END_DOCUMENT) { "Unexpected data after skill JSON" }
                value
            }
        }

        private fun readFields(reader: JsonReader, depth: Int): Map<String, String> {
            require(depth <= 24) { "Skill JSON is nested too deeply" }
            val fields = sortedMapOf<String, String>()
            reader.beginObject()
            while (reader.hasNext()) {
                val key = reader.nextName()
                require(fields.size < 512 && key.length <= 512 && !fields.containsKey(key)) {
                    "Too many, oversized, or duplicate skill fields"
                }
                fields[key] = value(reader, depth + 1)
            }
            reader.endObject()
            return fields
        }

        private fun value(reader: JsonReader, depth: Int): String {
            require(depth <= 24) { "Skill JSON is nested too deeply" }
            return when (reader.peek()) {
                JsonToken.BEGIN_OBJECT -> fieldsText(readFields(reader, depth))
                JsonToken.BEGIN_ARRAY -> {
                    val parts = mutableListOf<String>()
                    reader.beginArray()
                    while (reader.hasNext()) {
                        require(parts.size < 1024) { "Too many skill items" }
                        parts += value(reader, depth + 1)
                    }
                    reader.endArray()
                    parts.joinToString(",", "[", "]")
                }
                JsonToken.STRING -> quote(reader.nextString())
                JsonToken.NUMBER -> reader.nextString()
                JsonToken.BOOLEAN -> reader.nextBoolean().toString()
                JsonToken.NULL -> { reader.nextNull(); "null" }
                else -> throw IOException("Unsupported JSON value")
            }
        }
    }
}
