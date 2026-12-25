package kr.kivilab.appbot.ui

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/** Test-only binary stdin/stdout wrapper. No capture, no files, no recognition. */
fun main() {
    val input = DataInputStream(BufferedInputStream(System.`in`))
    val output = DataOutputStream(BufferedOutputStream(System.out))
    while (true) {
        val high = input.read()
        if (high == -1) break
        val count = (high shl 24) or (input.readUnsignedByte() shl 16) or
            (input.readUnsignedByte() shl 8) or input.readUnsignedByte()
        require(count in 512..288000)
        val pcm = ShortArray(count)
        try {
            for (i in pcm.indices) {
                val low = input.readUnsignedByte()
                val upper = input.readUnsignedByte()
                pcm[i] = ((upper shl 8) or low).toShort()
            }
            // Call untouched original SDK source, not a port.
            val codes = RetrySoundCode.sketch(pcm, count)
            require(codes.size <= 128 && codes.all { it in 0..32767 })
            output.writeInt(codes.size * 2)
            for (code in codes) {
                output.writeByte(code and 255)
                output.writeByte(code ushr 8)
            }
            output.flush()
        } finally {
            pcm.fill(0)
        }
    }
}
