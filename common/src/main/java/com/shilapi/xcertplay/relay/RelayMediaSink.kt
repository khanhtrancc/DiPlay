package com.shilapi.xcertplay.relay

import com.shilapi.relay.SessionMessage
import com.shilapi.relay.SessionSender
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.AudioStreamId
import com.shilapi.xcertplay.airplay.MediaSink
import com.shilapi.xcertplay.airplay.MicrophoneConfig
import com.shilapi.xcertplay.airplay.VideoCodec
import com.shilapi.xcertplay.media.MediaCodecSupport
import java.util.concurrent.atomic.AtomicLong

/**
 * Sends the CarPlay session's media to the head unit instead of playing it (docs/PHONE_RELAY.md, 3.7):
 * the main screen's H.264/HEVC goes through unchanged (as Annex-B), audio is decoded here to PCM.
 * The microphone stays on the phone: [microphone] (DiPlay's own sink) records it as usual.
 */
internal class RelayMediaSink(
    private val sender: SessionSender,
    private val videoWidth: Int,
    private val videoHeight: Int,
    private val microphone: MediaSink?,
    private val log: (String) -> Unit,
) : MediaSink {
    @Volatile private var codec = VideoCodec.H264
    @Volatile private var recovery: (() -> Unit)? = null
    @Volatile private var lastConfig: SessionMessage.VideoConfig? = null
    private val attachments = AtomicLong(1)
    private val streams = HashMap<AudioStreamId, Stream>()
    private var nextStream = 1
    @Volatile var videoFrames = 0L
        private set
    @Volatile var videoBytes = 0L
        private set

    private class Stream(val number: Int, val format: AudioFormat, val decoder: RelayAudioDecoder)

    /** The head unit asked for a keyframe, or the link dropped video. */
    fun requestKeyframe() {
        attachments.incrementAndGet()
        // The head unit may have dropped its decoder: the keyframe needs the config in front of it.
        lastConfig?.let(sender::sendVideo)
        recovery?.invoke()
    }

    override fun onVideoCodec(type: Int, codec: VideoCodec) {
        if (type == MAIN) this.codec = codec
    }

    override fun onVideoConfig(type: Int, codecData: ByteArray) {
        if (type != MAIN) return
        val config = if (codec == VideoCodec.H265) {
            SessionMessage.VideoConfig(
                HEVC, videoWidth, videoHeight,
                listOf(MediaCodecSupport.hevcCodecSpecificData(codecData)).filter { it.isNotEmpty() },
            )
        } else {
            val (sps, pps) = MediaCodecSupport.avcParameterSets(codecData)
            SessionMessage.VideoConfig(AVC, videoWidth, videoHeight, listOf(START_CODE + sps, START_CODE + pps))
        }
        log("video config $config")
        lastConfig = config
        sender.sendVideo(config)
    }

    override fun onVideoFrame(type: Int, naluBytes: ByteArray) =
        onVideoFrame(type, naluBytes, 0L, System.nanoTime())

    override fun onVideoFrame(type: Int, naluBytes: ByteArray, senderNanos: Long, arrivalNanos: Long) {
        if (type != MAIN) return
        val annexB = MediaCodecSupport.toAnnexB(naluBytes)
        if (annexB.isEmpty()) return
        videoFrames++
        videoBytes += annexB.size
        sender.sendVideo(
            SessionMessage.VideoFrame(arrivalNanos / 1000, MediaCodecSupport.isRandomAccess(annexB, codec), annexB),
        )
    }

    override fun setVideoRecoveryHandler(type: Int, handler: () -> Unit) {
        if (type == MAIN) recovery = handler
    }

    override fun hasVideoOutput(type: Int): Boolean = type == MAIN

    override fun videoOutputAttachments(type: Int): Long = if (type == MAIN) attachments.get() else 0L

    override fun onAudioStarted(id: AudioStreamId, format: AudioFormat, firstSample: Int) {
        stream(id, format)
    }

    override fun onAudioRtp(id: AudioStreamId, format: AudioFormat, rtp: ByteArray, sample: Int) {
        stream(id, format).decoder.submit(rtp)
    }

    override fun onAudioStopped(id: AudioStreamId) {
        val stream = synchronized(streams) { streams.remove(id) } ?: return
        stream.decoder.close()
        sender.sendAudio(SessionMessage.AudioStop(stream.number))
    }

    override fun onAudioDuck(ducked: Boolean) = sender.send(SessionMessage.AudioDuck(ducked))

    override fun onMicrophoneStarted(id: AudioStreamId, config: MicrophoneConfig) {
        microphone?.onMicrophoneStarted(id, config)
    }

    override fun onMicrophoneStopped(id: AudioStreamId) {
        microphone?.onMicrophoneStopped(id)
    }

    private fun stream(id: AudioStreamId, format: AudioFormat): Stream {
        val replaced: Stream?
        val created: Stream
        synchronized(streams) {
            streams[id]?.let { if (it.format == format) return it }
            replaced = streams.remove(id)
            val number = nextStream
            nextStream = if (nextStream >= MAX_STREAM) 1 else nextStream + 1
            val kind = kindOf(format.audioType, format.payloadType)
            val decoder = RelayAudioDecoder(
                format,
                onFormat = { rate, channels ->
                    log("audio stream $number ${format.audioType} → $kind ${rate} Hz × $channels")
                    sender.sendAudio(SessionMessage.AudioStart(number, kind, rate, channels))
                },
                onPcm = { pcm -> sender.sendAudio(SessionMessage.AudioPcm(number, pcm)) },
                log = log,
            )
            created = Stream(number, format, decoder)
            streams[id] = created
        }
        replaced?.let {
            it.decoder.close()
            sender.sendAudio(SessionMessage.AudioStop(it.number))
        }
        return created
    }

    fun close() {
        val all = synchronized(streams) { streams.values.toList().also { streams.clear() } }
        all.forEach { it.decoder.close() }
    }

    companion object {
        private const val MAIN = 110
        private const val STREAM_TYPE_MAIN_HIGH_AUDIO = 102
        private const val MAX_STREAM = 255
        private const val AVC = "video/avc"
        private const val HEVC = "video/hevc"
        private val START_CODE = byteArrayOf(0, 0, 0, 1)

        /** CarPlay's audioType names ([com.shilapi.xcertplay.media.AudioChannelMapper]) to the relay's kinds. */
        fun kindOf(audioType: String, payloadType: Int): SessionMessage.AudioKind = when (audioType.lowercase()) {
            "media", "compatibility" -> SessionMessage.AudioKind.MEDIA
            "telephony" -> SessionMessage.AudioKind.CALL
            "speechrecognition" -> SessionMessage.AudioKind.VOICE_ASSISTANT
            "alert" -> SessionMessage.AudioKind.ALERT
            // "default" carries navigation prompts.
            "default" -> SessionMessage.AudioKind.NAVIGATION
            else -> if (payloadType == STREAM_TYPE_MAIN_HIGH_AUDIO) SessionMessage.AudioKind.MEDIA else SessionMessage.AudioKind.NAVIGATION
        }
    }
}
