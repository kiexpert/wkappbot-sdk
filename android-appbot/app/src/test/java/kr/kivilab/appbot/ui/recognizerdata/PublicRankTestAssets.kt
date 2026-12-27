package kr.kivilab.appbot.ui.recognizerdata

import java.nio.file.Files
import java.nio.file.Path

/** Gradle unit worker may run at app module, android-appbot project, or repository root.
 * Test source uses exact bundled public inputs, never a committed duplicate or generated fixture. */
internal object PublicRankTestAssets {
    private val relative = listOf("src/main/assets/dictation-candidates", "app/src/main/assets/dictation-candidates",
        "android-appbot/app/src/main/assets/dictation-candidates")
    fun bank(): Path = file("rank15-public-syllables-v2.bin",299504,
        "ab14ad0673471860cfe3d8a05a308ab31f76e8392677b2038e47f69fd7c0a1ff")
    fun index(): Path = file("rank15-public-syllables-v2.json",675,
        "835e41c89e080f1cc7ca25164add6e79eedd6992c59633df6dbfbd6356c5e9ed")
    private fun file(name: String, size: Long, digest: String): Path {
        val f = relative.map { Path.of(it).resolve(name) }.firstOrNull { Files.isRegularFile(it) }
            ?: error("Bundled public Rank15 asset not found: $name")
        check(Files.size(f) == size && sha256(Files.readAllBytes(f)) == digest)
        return f
    }
}
