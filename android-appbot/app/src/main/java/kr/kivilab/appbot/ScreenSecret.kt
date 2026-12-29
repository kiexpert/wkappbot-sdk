package kr.kivilab.appbot

import org.json.JSONObject

/**
 * The connection code is for the person at the phone. AppBot's own answers never carry it: the node that shows it reads
 * as [HIDDEN] (also for matching, so it cannot be searched for piece by piece), and a reply that holds the live code by
 * any other road is scrubbed. It stays readable to Android's own accessibility clients such as a screen reader.
 */
object ScreenSecret {
    const val NODE_ID = "chatgpt_pairing_code"
    const val HIDDEN = "[pairing code hidden]"

    /** What AppBot reads as the text of a node with this view id. */
    fun nodeText(viewId: String?, text: String): String =
        if (viewId?.substringAfter(":id/") == NODE_ID && text.isNotEmpty()) HIDDEN else text

    fun scrub(reply: JSONObject, live: String?): JSONObject {
        if (live.isNullOrEmpty()) return reply
        val raw = reply.toString()
        return if (raw.contains(live, true)) JSONObject(raw.replace(live, HIDDEN, true)) else reply
    }
}
