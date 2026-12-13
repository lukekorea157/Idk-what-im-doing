package com.pocketcodec

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.DocumentsContract
import com.pocketcodec.codec.AndroidLameEncoder
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ConvertService : Service() {
    @Volatile private var cancelled = false
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) { cancelled = true; return START_NOT_STICKY }
        cancelled = false
        createChannel()
        startForeground(7, notification("Preparing conversion"))
        Thread {
            val input = Uri.parse(intent?.getStringExtra("input") ?: "")
            val output = Uri.parse(intent?.getStringExtra("output") ?: "")
            try {
                convert(input, output)
                sendBroadcast(Intent(ACTION_DONE).setPackage(packageName).setData(output))
            } catch (t: Throwable) {
                deletePartial(output)
                sendBroadcast(Intent(ACTION_ERROR).setPackage(packageName).putExtra("message", t.message ?: "Conversion failed"))
            } finally {
                stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(startId)
            }
        }.start()
        return START_NOT_STICKY
    }

    private fun convert(input: Uri, output: Uri) {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: AndroidLameEncoder? = null
        var stream: OutputStream? = null
        try {
            try { extractor.setDataSource(this, input, null) } catch (e: Exception) { throw IllegalStateException("Unreadable input file", e) }
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) { track = i; format = f; break }
            }
            if (track < 0 || format == null) throw IllegalArgumentException("No audio track found")
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            if (mime != "audio/opus" && mime != "audio/vorbis") throw IllegalArgumentException("Unsupported audio codec: $mime")
            val codecInfo = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.firstOrNull { info -> !info.isEncoder && info.supportedTypes.any { it.equals(mime, true) } }
                ?: throw IllegalStateException("Decoder unavailable: $mime")
            extractor.selectTrack(track)
            decoder = MediaCodec.createByCodecName(codecInfo.name)
            decoder.configure(format, null, null, 0)
            decoder.start()
            stream = contentResolver.openOutputStream(output, "w") ?: throw IllegalStateException("Output URI no longer valid; choose another destination")
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(1L) else 1L
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var sourceChannels = 0
            var targetChannels = 2
            var targetRate = 44100
            val bitrate = if (format.containsKey(MediaFormat.KEY_BIT_RATE) && format.getInteger(MediaFormat.KEY_BIT_RATE) < 96000) 64 else 128
            val mp3Buffer = ByteArray(65536)
            var bytesWritten = 0L
            var lastProgress = -1

            while (!outputDone) {
                if (cancelled) throw IllegalStateException("Cancelled")
                if (!inputDone) {
                    val inIndex = decoder.dequeueInputBuffer(10000)
                    if (inIndex >= 0) {
                        val inBuf = decoder.getInputBuffer(inIndex) ?: throw IllegalStateException("Decoder input buffer unavailable")
                        inBuf.clear()
                        val maxInput = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtMost(inBuf.remaining()) else inBuf.remaining()
                        val size = extractor.readSampleData(inBuf, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true
                        } else {
                            if (size > maxInput) throw IllegalStateException("Input sample exceeds decoder buffer limit")
                            decoder.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0); extractor.advance()
                        }
                    }
                }
                val outIndex = decoder.dequeueOutputBuffer(info, 10000)
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val pcmFormat = decoder.outputFormat
                    val sourceRate = pcmFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    sourceChannels = pcmFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    val encoding = if (pcmFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) else android.media.AudioFormat.ENCODING_PCM_16BIT
                    if (encoding != android.media.AudioFormat.ENCODING_PCM_16BIT) throw IllegalStateException("Decoder produced unsupported PCM format: $encoding")
                    targetChannels = if (bitrate <= 64) 1 else 2
                    targetRate = if (sourceRate == 44100 || sourceRate == 48000) sourceRate else 44100
                    encoder = AndroidLameEncoder(targetChannels, targetRate, bitrate)
                } else if (outIndex >= 0) {
                    val out = decoder.getOutputBuffer(outIndex)
                    if (out != null && info.size > 0) {
                        val pcm = ByteArray(info.size)
                        out.position(info.offset); out.limit(info.offset + info.size); out.get(pcm)
                        val converted = convertPcm(pcm, sourceChannels, targetChannels)
                        if (converted.isNotEmpty()) {
                            val chunkSize = (encoder?.pcmBufferSize ?: 32768).coerceAtMost(32768)
                            var offset = 0
                            while (offset < converted.size) {
                                val n = minOf(chunkSize, converted.size - offset)
                                val aligned = n - (n % (targetChannels * 2))
                                if (aligned <= 0) break
                                val wrote = encoder!!.encode(converted, offset, aligned, mp3Buffer)
                                if (wrote > 0) { stream.write(mp3Buffer, 0, wrote); bytesWritten += wrote }
                                offset += aligned
                            }
                        }
                        val percent = ((info.presentationTimeUs * 100L) / durationUs).toInt().coerceIn(0, 99)
                        if (percent != lastProgress) { lastProgress = percent; progress(percent, bytesWritten) }
                    }
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    decoder.releaseOutputBuffer(outIndex, false)
                    if (eos) outputDone = true
                }
            }
            val tail = ByteArray(8192)
            val tailSize = encoder?.finish(tail) ?: 0
            if (tailSize > 0) { stream.write(tail, 0, tailSize); bytesWritten += tailSize }
            stream.flush()
            progress(100, bytesWritten)
        } catch (e: OutOfMemoryError) {
            throw IllegalStateException("Not enough memory; partial output deleted", e)
        } catch (e: MediaCodec.CodecException) {
            throw IllegalStateException("Decoder error: ${e.diagnosticInfo ?: e.message}", e)
        } finally {
            runCatching { encoder?.close() }
            runCatching { stream?.close() }
            runCatching { decoder?.stop() }; runCatching { decoder?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun convertPcm(input: ByteArray, inChannels: Int, outChannels: Int): ByteArray {
        if (inChannels <= 0 || input.size < 2) return ByteArray(0)
        val samples = input.size / 2 / inChannels
        val src = ByteBuffer.wrap(input).order(ByteOrder.LITTLE_ENDIAN)
        val monoOrStereo = Array(outChannels) { ShortArray(samples) }
        for (i in 0 until samples) {
            val left = src.short.toInt()
            val right = if (inChannels > 1) src.short.toInt() else left
            for (extra in 2 until inChannels) src.short
            if (outChannels == 1) monoOrStereo[0][i] = ((left.toLong() + right.toLong()) / 2L).toShort()
            else { monoOrStereo[0][i] = left.toShort(); monoOrStereo[1][i] = right.toShort() }
        }
        val result = ByteBuffer.allocate(samples * outChannels * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until samples) for (ch in 0 until outChannels) result.putShort(monoOrStereo[ch][i])
        return result.array()
    }

    private fun progress(percent: Int, count: Long) {
        sendBroadcast(Intent(ACTION_PROGRESS).setPackage(packageName).putExtra("percent", percent).putExtra("bytes", count))
        getSystemService(NotificationManager::class.java).notify(7, notification("Converting… $percent%"))
    }
    private fun notification(text: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "convert") else Notification.Builder(this)
        return builder.setContentTitle("PocketCodec").setContentText(text).setSmallIcon(android.R.drawable.stat_sys_download).setOngoing(true).build()
    }
    private fun createChannel() { if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("convert", "Conversion", NotificationManager.IMPORTANCE_LOW)) }
    private fun deletePartial(uri: Uri) { runCatching { contentResolver.delete(uri, null, null) }; runCatching { DocumentsContract.deleteDocument(contentResolver, uri) } }

    companion object {
        const val ACTION_PROGRESS = "com.pocketcodec.PROGRESS"
        const val ACTION_DONE = "com.pocketcodec.DONE"
        const val ACTION_ERROR = "com.pocketcodec.ERROR"
        const val ACTION_CANCEL = "com.pocketcodec.CANCEL"
    }
}
