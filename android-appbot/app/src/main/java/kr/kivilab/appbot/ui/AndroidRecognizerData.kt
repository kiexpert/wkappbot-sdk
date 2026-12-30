package kr.kivilab.appbot.ui

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.os.Looper
import kr.kivilab.appbot.ui.recognizerdata.ApprovedRecognizerFormats
import kr.kivilab.appbot.ui.recognizerdata.Entry
import kr.kivilab.appbot.ui.recognizerdata.Kind
import kr.kivilab.appbot.ui.recognizerdata.ManifestTrust
import kr.kivilab.appbot.ui.recognizerdata.RecognizerDataStore
import kr.kivilab.appbot.ui.recognizerdata.RecognizerDataTrustRoot
import kr.kivilab.appbot.ui.recognizerdata.ReviewDataFallback
import kr.kivilab.appbot.ui.recognizerdata.expectedDataOrNull
import kr.kivilab.appbot.ui.recognizerdata.sha256
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Store and format wiring for signed recognizer data (Rank15 bank/index + closed-schema policy).
 * No network here: [DictationEngineOta] owns the signed channel and swap/rollback state machine;
 * no capture control or automatic acceptance. All functions run on an explicit IO worker. */
internal object AndroidRecognizerData {
    private const val SCHEMA = 1
    private const val ENGINE_API = 1
    private const val PACKAGE_CAP = 800_000_000L
    private const val DISK_CAP = 1_600_000_000L
    private const val RESERVE = 256_000_000L

    /** Trust root exists only if an intentionally approved app build provisions the dedicated DER public key. */
    fun open(context: Context, includeOwnerApprovedOptionalStream: Boolean = false): RecognizerDataStore? {
        check(Looper.myLooper() != Looper.getMainLooper())
        return openKeyed(
            openKey = { context.assets.open(RecognizerDataTrustRoot.APK_ASSET) },
            root = { context.noBackupFilesDir.toPath().toRealPath().resolve("recognizer-data-v1") },
            legacyRank = { Rank15PublicCandidateBundle.load(context.assets.open(Rank15PublicCandidateBundle.ASSET_PATH)) },
            includeOwnerApprovedOptionalStream = includeOwnerApprovedOptionalStream,
        )
    }

    /** The key gate, free of Android types so it runs in JVM tests: without a usable packaged public key
     * this returns null before [root] is even resolved, so nothing is created or written. */
    fun openKeyed(
        openKey: () -> InputStream?,
        root: () -> Path,
        legacyRank: () -> Rank15PublicCandidateBundle?,
        includeOwnerApprovedOptionalStream: Boolean = false,
    ): RecognizerDataStore? {
        val key = RecognizerDataTrustRoot.fromPackagedAsset(openKey) ?: return null
        val formats = formats(includeOwnerApprovedOptionalStream)
        val rankPolicy = SignedRankReviewPolicy(legacyRank)
        return expectedDataOrNull {
            RecognizerDataStore(root(),
                ManifestTrust(key, SCHEMA, ENGINE_API, formats.allowed(), PACKAGE_CAP),
                formats::validates, DISK_CAP, RESERVE,
                validateBundle = { m, dir -> rankPolicy.validates(m, dir) && Rank15EnginePolicy.validates(m, dir) })
        }
    }

    private fun formats(optionalStream: Boolean): ApprovedRecognizerFormats {
        fun entry(kind: Kind, model: OfflineWhisperSession.Model) = Entry(kind, model.size, model.sha256)
        val entries = listOf(
            entry(Kind.ASR, DictationCanaryModels.asr), entry(Kind.VAD, DictationCanaryModels.vad),
            Entry(Kind.RANK15_BANK, 299504, "ab14ad0673471860cfe3d8a05a308ab31f76e8392677b2038e47f69fd7c0a1ff"),
            Entry(Kind.RANK15_INDEX, 675, "835e41c89e080f1cc7ca25164add6e79eedd6992c59633df6dbfbd6356c5e9ed"),
            Entry(Kind.LEXICON, 7159808, "42538c98fe7e70a29bdaee5b7f403b8f3913ee81d551b07f341e97ba64322923"),
        ) + if (optionalStream) listOf(Kind.STREAM_ENCODER,Kind.STREAM_DECODER,Kind.STREAM_JOINER,Kind.STREAM_TOKENS)
            .zip(DictationCanaryModels.stream).map { (k, model) -> entry(k,model.first) } else emptyList()
        return ApprovedRecognizerFormats(entries.associateBy { it.kind },
            { p -> Rank15PublicCandidateBundle.load(Files.newInputStream(p, NOFOLLOW_LINKS)) != null },
            ::validateExactWordReview, allowSignedRankRevision = true,
            validatePolicy = { p -> Rank15EnginePolicy.parse(Files.readAllBytes(p)) != null },
            extraAllowed = setOf(Kind.RANK15_POLICY))
    }

    /** Only after exact pinned raw SHA check in ApprovedRecognizerFormats; never executes supplied SQL. */
    private fun validateExactWordReview(path: Path): Boolean = try {
        SQLiteDatabase.openDatabase(path.toString(), null, SQLiteDatabase.OPEN_READONLY or
            SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { db ->
            db.isReadOnly &&
                db.rawQuery("PRAGMA user_version",null).use { it.moveToFirst() && it.getInt(0)==1 } &&
                db.rawQuery("SELECT value FROM metadata WHERE key='auto_accept'",null)
                    .use { it.moveToFirst() && it.getString(0)=="0" } &&
                db.rawQuery("SELECT count(*),sum(auto_accept),sum(human_confirmed) FROM reference",null)
                    .use { it.moveToFirst() && it.getInt(0)==1352 && it.getInt(1)==0 && it.getInt(2)==0 }
        }
    } catch (_: SQLiteException) { false }

    /** Bind the cached, verified bank to the exact active signed policy and keep that lease
     * throughout the review, including any local confirmed-template lookup. A changed bank
     * requires the caller to reload; the APK-bundled and previously loaded banks stay reviewable
     * without the active policy using the original candidate-only API. */
    internal fun <T> withBoundPolicy(store: RecognizerDataStore, bank: Rank15PublicCandidateBundle,
                                     review: (Rank15EnginePolicy) -> T): T? = expectedDataOrNull {
        store.acquire().use { lease ->
            if (lease.version == 0L) return@expectedDataOrNull null
            val bankEntry = lease.descriptor(Kind.RANK15_BANK) ?: return@expectedDataOrNull null
            if (!bank.matchesVerifiedBank(bankEntry.sha256)) return@expectedDataOrNull null
            val policyEntry = lease.descriptor(Kind.RANK15_POLICY) ?: return@expectedDataOrNull null
            val policyFile = lease.file(Kind.RANK15_POLICY) ?: return@expectedDataOrNull null
            if (policyEntry.size !in 1..Rank15EnginePolicy.FILE_CAP.toLong() ||
                !Files.isRegularFile(policyFile, NOFOLLOW_LINKS)) return@expectedDataOrNull null
            val bytes = ByteArray(policyEntry.size.toInt())
            Files.newInputStream(policyFile, NOFOLLOW_LINKS).use { input ->
                var offset = 0
                while (offset < bytes.size) {
                    val n = input.read(bytes, offset, bytes.size - offset)
                    if (n <= 0) return@expectedDataOrNull null
                    offset += n
                }
                if (input.read() != -1) return@expectedDataOrNull null
            }
            if (sha256(bytes) != policyEntry.sha256) return@expectedDataOrNull null
            val policy = Rank15EnginePolicy.parse(bytes) ?: return@expectedDataOrNull null
            review(policy)
        }
    }

    /** Actual existing review loader, under an immutable leased snapshot, only if future explicit caller approves.
     * If not configured, lock busy, corrupt, or no rank overlay, existing bundled asset is used unchanged. */
    fun loadRankReview(context: Context, explicitReviewApproved: Boolean): Rank15PublicCandidateBundle? {
        check(Looper.myLooper() != Looper.getMainLooper())
        if (!explicitReviewApproved) return null
        return ReviewDataFallback.load(approvedOverlay = true, overlay = {
            open(context)?.use { store ->
                store.acquire().use { lease ->
                    val entry = lease.descriptor(Kind.RANK15_BANK)
                    val file = lease.file(Kind.RANK15_BANK)
                    if (entry == null || file == null) null else
                        SignedRankReviewPolicy { null }.load(entry, file)
                }
            }
        }, legacy = {
            Rank15PublicCandidateBundle.load(context.assets.open(Rank15PublicCandidateBundle.ASSET_PATH))
        })
    }
}
