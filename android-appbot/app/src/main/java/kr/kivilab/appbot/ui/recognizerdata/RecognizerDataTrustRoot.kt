package kr.kivilab.appbot.ui.recognizerdata

import java.io.InputStream
import java.security.KeyFactory
import java.security.PublicKey
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec

/** No runtime-provided key. Caller may pass only an APK-owned dedicated release public key asset.
 * Absent/malformed asset disables data overlays. No license key or APK signer-key reuse. */
internal object RecognizerDataTrustRoot {
    const val APK_ASSET = "recognizer-data-release-pubkey.der"
    fun fromPackagedAsset(open: () -> InputStream?): PublicKey? = expectedDataOrNull {
        val input = open() ?: return null
        val bytes = input.use { readBoundedBytes(it, 1024) }
        val pub = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(bytes)) as? ECPublicKey ?: return null
        val secp256r1 = java.security.AlgorithmParameters.getInstance("EC").apply {
            init(java.security.spec.ECGenParameterSpec("secp256r1"))
        }.getParameterSpec(java.security.spec.ECParameterSpec::class.java)
        val p = pub.params
        pub.takeIf { p.curve == secp256r1.curve && p.generator == secp256r1.generator &&
            p.order == secp256r1.order && p.cofactor == secp256r1.cofactor }
    }
}
