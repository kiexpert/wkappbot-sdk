package kr.kivilab.appbot

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.CopyOnWriteArrayList

/** One JS core: its script, the manifest it came with, and where it came from (bundled in the APK, or installed from an update). */
data class CoreBundle(val version: String, val minHostApi: Int, val source: String, val origin: String, val manifestText: String)

/**
 * Where cores come from and what makes one trustworthy. A core is a manifest {version, minHostApi, sha256, signature} plus a
 * script. The signature is ECDSA P-256 (SHA256withECDSA, DER) over "version|minHostApi|sha256" by a trusted key; the sha256 must
 * be the script's own. The APK-bundled core needs no signature: it ships inside the signed APK and is the rollback target.
 */
object CoreStore {
    private const val ASSET_JS = "core/core.js"
    private const val ASSET_MANIFEST = "core/manifest.json"
    private const val ASSET_KEY = "core/release-pubkey.txt"

    /** Keys a debug build trusts for this process only (never persisted), so a CI emulator test can sign its own cores. */
    private val sessionKeys = CopyOnWriteArrayList<PublicKey>()

    private fun root(ctx: Context): File {
        val r = File(ctx.filesDir, "core")
        r.mkdirs()
        return r
    }

    fun bundled(ctx: Context): CoreBundle? {
        return try {
            val js = ctx.assets.open(ASSET_JS).use { it.readBytes() }.toString(Charsets.UTF_8)
            val m = ctx.assets.open(ASSET_MANIFEST).use { it.readBytes() }.toString(Charsets.UTF_8)
            val o = JSONObject(m)
            CoreBundle(o.getString("version"), o.optInt("minHostApi", 1), js, "bundled", m)
        } catch (e: Exception) {
            null
        }
    }

    fun parseKey(b64: String): PublicKey =
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.decode(b64, Base64.DEFAULT)))

    /** "" when the key was added, else why not. */
    fun trustForSession(b64: String): String {
        return try {
            sessionKeys.add(parseKey(b64))
            ""
        } catch (e: Exception) {
            "bad key: ${e.message}"
        }
    }

    /** The release key shipped as an asset (an empty file until the owner publishes one) plus this process's session keys. */
    fun trustedKeys(ctx: Context): List<PublicKey> {
        val out = ArrayList<PublicKey>()
        try {
            val b64 = ctx.assets.open(ASSET_KEY).use { it.readBytes() }.toString(Charsets.UTF_8).trim()
            if (b64.isNotEmpty()) out.add(parseKey(b64))
        } catch (e: Exception) {
            // no release key shipped: only session keys can verify
        }
        out.addAll(sessionKeys)
        return out
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** "" when the manifest names exactly this script and a trusted key signed it; otherwise the reason it is refused. */
    fun verify(manifest: JSONObject, source: ByteArray, keys: List<PublicKey>): String {
        val ver = manifest.optString("version")
        val minApi = manifest.optInt("minHostApi", -1)
        val sha = manifest.optString("sha256")
        val sigB64 = manifest.optString("signature")
        if (ver.isEmpty() || minApi < 0 || sha.isEmpty() || sigB64.isEmpty()) return "manifest is missing a field"
        if (sha256Hex(source) != sha.lowercase()) return "sha256 mismatch: the bundle was altered"
        if (keys.isEmpty()) return "no trusted key"
        val payload = "$ver|$minApi|$sha".toByteArray(Charsets.UTF_8)
        val sig = try {
            Base64.decode(sigB64, Base64.DEFAULT)
        } catch (e: Exception) {
            return "signature is not base64"
        }
        for (k in keys) {
            try {
                val s = Signature.getInstance("SHA256withECDSA")
                s.initVerify(k)
                s.update(payload)
                if (s.verify(sig)) return ""
            } catch (e: Exception) {
                // this key cannot verify it; try the next
            }
        }
        return "signature does not match a trusted key"
    }

    /** The installed core named by the pointer file, verified again on load; null when none or when it no longer verifies. */
    fun installed(ctx: Context): CoreBundle? {
        return try {
            val ver = File(root(ctx), "current").readText().trim()
            val dir = File(root(ctx), ver)
            val m = File(dir, "manifest.json").readText()
            val js = File(dir, "core.js").readBytes()
            val o = JSONObject(m)
            if (verify(o, js, trustedKeys(ctx)) != "") null
            else CoreBundle(o.getString("version"), o.optInt("minHostApi", 1), js.toString(Charsets.UTF_8), "installed", m)
        } catch (e: Exception) {
            null
        }
    }

    /** Writes the verified core, then flips the pointer last, each step by rename, so a crash leaves the old pointer intact. */
    fun persist(ctx: Context, b: CoreBundle): String {
        return try {
            val r = root(ctx)
            val tmp = File(r, b.version + ".tmp")
            tmp.deleteRecursively()
            tmp.mkdirs()
            File(tmp, "core.js").writeBytes(b.source.toByteArray(Charsets.UTF_8))
            File(tmp, "manifest.json").writeText(b.manifestText)
            val dir = File(r, b.version)
            dir.deleteRecursively()
            if (!tmp.renameTo(dir)) throw IOException("rename of the core folder failed")
            val ptmp = File(r, "current.tmp")
            ptmp.writeText(b.version)
            if (!ptmp.renameTo(File(r, "current"))) throw IOException("rename of the pointer failed")
            ""
        } catch (e: Exception) {
            "persist failed: ${e.message}"
        }
    }
}
