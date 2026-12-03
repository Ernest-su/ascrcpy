package ernest.ascrcpy.scrcpy

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import ernest.ascrcpy.adb.AdbChannel
import java.nio.ByteBuffer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal class AudioStreamDecoder(channel: AdbChannel) {
    private val stream = AudioStreamReader(channel)
    private var track: AudioTrack? = null

    suspend fun run() {
        if (!stream.readAacHeader()) return

        val config = stream.readPacket()
        check(config.isConfig) { "Missing scrcpy AAC AudioSpecificConfig" }
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNEL_COUNT)
        format.setByteBuffer("csd-0", ByteBuffer.wrap(config.data))

        val decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        try {
            decoder.configure(format, null, null, 0)
            decoder.start()
            val info = MediaCodec.BufferInfo()
            while (true) {
                val packet = stream.readPacket()
                queue(decoder, info, packet)
                drain(decoder, info)
            }
        } finally {
            try {
                track?.release()
            } finally {
                runCatching { decoder.stop() }
                decoder.release()
            }
        }
    }

    private suspend fun queue(decoder: MediaCodec, info: MediaCodec.BufferInfo, packet: AudioStreamReader.Packet) {
        while (true) {
            currentCoroutineContext().ensureActive()
            val index = decoder.dequeueInputBuffer(INPUT_TIMEOUT_US)
            if (index < 0) {
                drain(decoder, info)
                continue
            }
            val input = checkNotNull(decoder.getInputBuffer(index))
            check(packet.data.size <= input.remaining()) { "scrcpy AAC packet exceeds decoder input buffer" }
            input.put(packet.data)
            val flags = if (packet.isConfig) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0
            decoder.queueInputBuffer(index, 0, packet.data.size, packet.presentationTimeUs, flags)
            return
        }
    }

    private suspend fun drain(decoder: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            currentCoroutineContext().ensureActive()
            when (val index = decoder.dequeueOutputBuffer(info, 0)) {
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    track?.release()
                    track = null
                    val output = createTrack(decoder.outputFormat)
                    track = output
                    output.play()
                }
                else -> {
                    if (index < 0) return
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val pcm = checkNotNull(decoder.getOutputBuffer(index))
                            pcm.limit(info.offset + info.size)
                            pcm.position(info.offset)
                            writePcm(checkNotNull(track), pcm)
                        }
                    } finally {
                        decoder.releaseOutputBuffer(index, false)
                    }
                }
            }
        }
    }

    private fun createTrack(format: MediaFormat): AudioTrack {
        val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channelMask = when (format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)) {
            1 -> AudioFormat.CHANNEL_OUT_MONO
            2 -> AudioFormat.CHANNEL_OUT_STEREO
            else -> error("Unsupported scrcpy PCM channel count")
        }
        val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            format.getInteger(MediaFormat.KEY_PCM_ENCODING)
        } else {
            AudioFormat.ENCODING_PCM_16BIT
        }
        val bufferSize = AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding)
        check(bufferSize > 0) { "Unsupported scrcpy PCM output format" }

        return AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build())
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setChannelMask(channelMask)
                .setEncoding(encoding)
                .build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(bufferSize)
            .build()
    }

    private suspend fun writePcm(track: AudioTrack, pcm: ByteBuffer) {
        while (pcm.hasRemaining()) {
            currentCoroutineContext().ensureActive()
            val written = track.write(pcm, pcm.remaining(), AudioTrack.WRITE_NON_BLOCKING)
            check(written >= 0) { "scrcpy AudioTrack write failed: $written" }
            if (written == 0) delay(5)
        }
    }

    private companion object {
        const val SAMPLE_RATE = 48_000
        const val CHANNEL_COUNT = 2
        const val INPUT_TIMEOUT_US = 10_000L
    }
}
