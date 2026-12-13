package com.pocketcodec.codec

import net.sourceforge.lame.mp3.Lame
import net.sourceforge.lame.mp3.MPEGMode
import net.sourceforge.lame.mp3.VbrMode

/** Small Android-native wrapper around the pure-Java LAME core; avoids Java Sound APIs absent on Android. */
class AndroidLameEncoder(private val channels: Int, sampleRate: Int, bitrateKbps: Int) : AutoCloseable {
    private val lame = Lame()
    private val pcmChannels = channels.coerceIn(1, 2)
    val pcmBufferSize = 32768

    init {
        require(sampleRate == 44100 || sampleRate == 48000) { "LAME input must be 44.1 or 48 kHz" }
        val flags = lame.flags
        flags.setInNumChannels(pcmChannels)
        flags.setInSampleRate(sampleRate)
        flags.setMode(if (pcmChannels == 1) MPEGMode.MONO else MPEGMode.STEREO)
        flags.setBitRate(bitrateKbps)
        flags.setQuality(5)
        flags.setVBR(VbrMode.vbr_off)
        lame.id3.init(flags)
        flags.setWriteId3tagAutomatic(false)
        flags.setFindReplayGain(false)
        val rc = lame.initParams()
        require(rc >= 0) { "LAME initialization failed: $rc" }
    }

    fun encode(pcm: ByteArray, offset: Int, length: Int, output: ByteArray): Int {
        require(length >= 0 && offset >= 0 && offset + length <= pcm.size)
        val bytesPerFrame = pcmChannels * 2
        val frames = length / bytesPerFrame
        if (frames == 0) return 0
        val left = FloatArray(frames)
        val right = FloatArray(frames)
        var p = offset
        for (i in 0 until frames) {
            val l = ((pcm[p].toInt() and 0xff) or (pcm[p + 1].toInt() shl 8)).toShort().toInt(); p += 2
            val r = if (pcmChannels == 2) { val v = ((pcm[p].toInt() and 0xff) or (pcm[p + 1].toInt() shl 8)).toShort().toInt(); p += 2; v } else l
            left[i] = (l shl 16).toFloat()
            right[i] = (r shl 16).toFloat()
        }
        val result = lame.encodeBuffer(left, right, frames, output)
        if (result < 0) throw IllegalStateException("LAME encode failed: $result")
        return result
    }

    fun finish(output: ByteArray): Int {
        val result = lame.encodeFlush(output)
        if (result < 0) throw IllegalStateException("LAME flush failed: $result")
        return result
    }

    override fun close() { lame.close() }
}
