package kr.kivilab.appbot

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** The phone's parts behind `--model codex`: the keystore key, the sign-in file and the one sign-in that may wait. */
internal class ChatGptLocal(files: File) {
    private val network = HttpUrlChatGptNetwork()
    private val vault = ChatGptTokenVault(File(files, "chatgpt-plan/sign-in.bin"), ::key)
    private val signIn = ChatGptSignIn(network, vault, File(files, "chatgpt-plan/host-id"))

    fun ready(): Boolean = !Distribution.PLAY && vault.load() != null

    fun start(brief: String, newLogin: Boolean, cli: SectorCli, deliver: (String) -> Unit): JSONObject = ChatGptDispatch(
        play = Distribution.PLAY,
        signedIn = { vault.load() != null },
        signInUrl = { fresh -> signIn.url(newLogin = fresh) },
        run = { ChatGptSector(network, vault, ChatGptCommands(cli)).run(it) },
        deliver = deliver
    ).start(brief, newLogin)

    /** Made once in the Android keystore; it cannot be read out of the phone. */
    private fun key(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build())
        }.generateKey()
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "appbot-chatgpt-plan"
    }
}
