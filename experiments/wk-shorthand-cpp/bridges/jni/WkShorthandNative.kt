package kr.kivilab.appbot.ui

/**
 * JNI declaration paired with experiments/wk-shorthand-cpp/wk_shorthand_jni.cpp.
 *
 * Symbols (static, JNI name mangling):
 *   Java_kr_kivilab_appbot_ui_WkShorthandNative_create
 *   Java_kr_kivilab_appbot_ui_WkShorthandNative_feed
 *   Java_kr_kivilab_appbot_ui_WkShorthandNative_takeRows
 *   Java_kr_kivilab_appbot_ui_WkShorthandNative_finish
 *   Java_kr_kivilab_appbot_ui_WkShorthandNative_reset
 *   Java_kr_kivilab_appbot_ui_WkShorthandNative_destroy
 *   Java_kr_kivilab_appbot_ui_WkShorthandNative_schemaVersion
 *   Java_kr_kivilab_appbot_ui_WkShorthandNative_sourceId
 *
 * Load the native library once (System.loadLibrary("wk_shorthand_jni") or
 * System.load(absolutePath)) before calling. Every returned string is ASCII
 * NDJSON, schema v1, one row per line (see ShorthandPipeAdapter for the
 * pure-Kotlin consumer of the same rows).
 */
internal object WkShorthandNative {

    /** 0 when allocation fails. nWords = lattice N, echoShadow enables the Echo Shadow Track. */
    @JvmStatic external fun create(nWords: Int, echoShadow: Boolean): Long

    /** Feeds 16 kHz mono int16 samples; returns the number of 10 ms hops processed. */
    @JvmStatic external fun feed(handle: Long, pcm: ShortArray, offset: Int, count: Int): Int

    /** NDJSON rows emitted since the last call (drain-once). */
    @JvmStatic external fun takeRows(handle: Long): String

    /** Flush the trailing partial hop, emit the status "ended" row, return every row not yet taken. */
    @JvmStatic external fun finish(handle: Long): String

    /** New stream on the same handle; seq restarts at 0. */
    @JvmStatic external fun reset(handle: Long)

    @JvmStatic external fun destroy(handle: Long)

    /** Pipe schema version (1). */
    @JvmStatic external fun schemaVersion(): Int

    /** Fixed producer id carried by every row ("wk-shorthand"). */
    @JvmStatic external fun sourceId(): String
}
