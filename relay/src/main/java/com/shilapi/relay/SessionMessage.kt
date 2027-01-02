package com.shilapi.relay

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException

/**
 * Messages of a source session, between a source app and the head unit: `type:1 | flags:1 | body`.
 * The hub carries them on the session's channel without reading them. Big-endian.
 */
sealed class SessionMessage {
    /** Source → head unit, first message of a session. */
    data class Hello(val version: Int, val kind: String, val label: String) : SessionMessage()

    /** Head unit → source, the answer to [Hello]: what the screen is and what it can decode. */
    data class DisplayCaps(
        val widthPx: Int,
        val heightPx: Int,
        val widthMm: Int,
        val heightMm: Int,
        val densityDpi: Int,
        /** MIME types the head unit decodes, such as `video/avc`. */
        val videoCodecs: List<String>,
        val night: Boolean,
        val locale: String,
    ) : SessionMessage()

    /** Source → head unit: what the source is doing, for the waiting screen and the call keys. */
    data class Status(val state: SourceStatus, val inCall: Boolean, val text: String) : SessionMessage()

    /** Either side: the session is over. */
    data class End(val reason: String) : SessionMessage()

    /**
     * Source → head unit: the video stream's format. [mime] is `video/avc` or `video/hevc`; [csd] are the
     * decoder's codec-specific buffers (`csd-0`, `csd-1`, …) as Annex-B NAL units with start codes.
     */
    class VideoConfig(val mime: String, val widthPx: Int, val heightPx: Int, val csd: List<ByteArray>) : SessionMessage() {
        override fun equals(other: Any?): Boolean =
            other is VideoConfig && other.mime == mime && other.widthPx == widthPx && other.heightPx == heightPx &&
                other.csd.size == csd.size && other.csd.indices.all { other.csd[it].contentEquals(csd[it]) }

        override fun hashCode(): Int = (mime.hashCode() * 31 + widthPx) * 31 + heightPx

        override fun toString(): String = "VideoConfig($mime ${widthPx}x$heightPx, csd ${csd.map { it.size }})"
    }

    /** Source → head unit: one access unit as Annex-B NAL units. [ptsMicros] is the source's clock. */
    class VideoFrame(val ptsMicros: Long, val keyframe: Boolean, val data: ByteArray) : SessionMessage() {
        override fun equals(other: Any?): Boolean =
            other is VideoFrame && other.ptsMicros == ptsMicros && other.keyframe == keyframe && other.data.contentEquals(data)

        override fun hashCode(): Int = (ptsMicros.hashCode() * 31 + keyframe.hashCode()) * 31 + data.contentHashCode()

        override fun toString(): String = "VideoFrame(pts=$ptsMicros, keyframe=$keyframe, ${data.size} bytes)"
    }

    /** Source → head unit: audio stream [stream] starts; [AudioPcm] for it carries 16-bit little-endian PCM. */
    data class AudioStart(val stream: Int, val kind: AudioKind, val sampleRate: Int, val channels: Int) : SessionMessage()

    /** Source → head unit: interleaved signed 16-bit little-endian PCM samples of [stream]. */
    class AudioPcm(val stream: Int, val data: ByteArray) : SessionMessage() {
        override fun equals(other: Any?): Boolean = other is AudioPcm && other.stream == stream && other.data.contentEquals(data)

        override fun hashCode(): Int = stream * 31 + data.contentHashCode()

        override fun toString(): String = "AudioPcm(stream=$stream, ${data.size} bytes)"
    }

    /** Source → head unit: audio stream [stream] ended. */
    data class AudioStop(val stream: Int) : SessionMessage()

    /** Source → head unit: lower media audio for a navigation prompt ([ducked]) or restore it. */
    data class AudioDuck(val ducked: Boolean) : SessionMessage()

    /** Head unit → source: the fingers on the screen now; an empty list or `down = false` lifts them. */
    data class Touch(val contacts: List<Contact>) : SessionMessage()

    /** One finger, in pixels of the video stream ([VideoConfig.widthPx] × [VideoConfig.heightPx]). */
    data class Contact(val id: Int, val x: Int, val y: Int, val down: Boolean)

    /** Head unit → source: a semantic key (docs/PHONE_RELAY.md, 3.9), pressed ([down]) or released. */
    data class Key(val action: KeyAction, val down: Boolean) : SessionMessage()

    /** Head unit → source: send a keyframe (a surface was attached or the decoder failed). */
    data object KeyframeRequest : SessionMessage()

    /** Head unit → source: the head unit's day/night state. */
    data class Appearance(val night: Boolean) : SessionMessage()

    /**
     * Source → head unit: how the source's Wi-Fi link to the car phone can be set up. [supported] are the
     * modes the source offers and [current] the one it uses now (null when it is none of them).
     * [credentialModes] are the modes that need a network name and password typed in; [ssid] is the name
     * stored for [current] (the password is never sent back).
     */
    data class WifiConfig(
        val supported: List<WifiLinkMode>,
        val current: WifiLinkMode?,
        val credentialModes: List<WifiLinkMode> = emptyList(),
        val ssid: String = "",
    ) : SessionMessage()

    /**
     * Head unit → source: use [mode] for the Wi-Fi link to the car phone; the source applies it and reconnects.
     * A blank [ssid] or [password] keeps what the source has stored.
     */
    data class SetWifiMode(val mode: WifiLinkMode, val ssid: String = "", val password: String = "") : SessionMessage()

    /**
     * Source → head unit: the ways the source can reach the car phone. [current] is null when it uses one that is
     * not in [supported]. Each has its own Wi-Fi links, so a [WifiConfig] follows a change.
     */
    data class ConnectionModes(val supported: List<ConnectionMode>, val current: ConnectionMode?) : SessionMessage()

    /** Head unit → source: reach the car phone through [mode]; the source applies it and reconnects. */
    data class SetConnectionMode(val mode: ConnectionMode) : SessionMessage()

    /**
     * Relay Hub → source: whether anyone sees the source's picture. While it only plays behind another source
     * ([wanted] is false), it need not encode one; when it is wanted again, it goes on with a keyframe.
     */
    data class Picture(val wanted: Boolean) : SessionMessage()

    /**
     * Head unit → source: whether it shows what plays. Until it says so the source tells nothing of it, and does nothing
     * for it: no listeners, no pictures.
     */
    data class NowPlayingWanted(val wanted: Boolean) : SessionMessage()

    /** Source → head unit: the song or video that [playing] tells of; a blank [title] when there is none. See [NowPlayingSender]. */
    data class NowPlaying(val title: String, val artist: String = "", val playing: Boolean = false) : SessionMessage()

    /** Source → head unit: the picture (JPEG or PNG) of the last [NowPlaying]; empty when it has none. */
    class NowPlayingArt(val data: ByteArray) : SessionMessage() {
        override fun equals(other: Any?): Boolean = other is NowPlayingArt && other.data.contentEquals(data)

        override fun hashCode(): Int = data.contentHashCode()

        override fun toString(): String = "NowPlayingArt(${data.size} bytes)"
    }

    /** A message this version does not decode. */
    class Other(val type: Int, val flags: Int, val body: ByteArray) : SessionMessage() {
        override fun equals(other: Any?): Boolean =
            other is Other && other.type == type && other.flags == flags && other.body.contentEquals(body)

        override fun hashCode(): Int = (type * 31 + flags) * 31 + body.contentHashCode()

        override fun toString(): String = "Other(type=$type, flags=$flags, ${body.size} bytes)"
    }

    enum class SourceStatus(val code: Int) {
        WAITING_FOR_PHONE(1), CONNECTING(2), RUNNING(3), ERROR(4);

        companion object {
            fun of(code: Int): SourceStatus =
                entries.firstOrNull { it.code == code } ?: throw RelayProtocolException("unknown source status $code")
        }
    }

    /** How the source and the car phone (the one running Android Auto or CarPlay) share a network. */
    enum class WifiLinkMode(val code: Int) {
        /** A Wi-Fi network both already share (home, router, or any common LAN). */
        COMMON_WIFI(1),

        /** The car phone's own hotspot; the source's phone joins it. */
        CAR_PHONE_HOTSPOT(2),

        /** The hotspot of the phone that runs the source app; the car phone joins it. */
        SOURCE_HOTSPOT(3);

        companion object {
            fun of(code: Int): WifiLinkMode? = entries.firstOrNull { it.code == code }
        }
    }

    /** How the source and the car phone find each other. */
    enum class ConnectionMode(val code: Int) {
        /** The source connects to the head unit server that runs in the Android Auto app of the car phone. */
        HEADUNIT_SERVER(1),

        /** The car phone starts by itself: it hears of the network over Bluetooth. */
        NATIVE(2);

        companion object {
            fun of(code: Int): ConnectionMode? = entries.firstOrNull { it.code == code }
        }
    }

    /** What an audio stream is for; the head unit picks its output and ducking from it. */
    enum class AudioKind(val code: Int) {
        MEDIA(1), NAVIGATION(2), CALL(3), VOICE_ASSISTANT(4), ALERT(5);

        companion object {
            fun of(code: Int): AudioKind? = entries.firstOrNull { it.code == code }
        }
    }

    /** Semantic keys: the head unit maps its own buttons to these, each source maps them to its protocol. */
    enum class KeyAction(val code: Int) {
        PLAY_PAUSE(1), PLAY(2), PAUSE(3), NEXT(4), PREVIOUS(5),
        VOICE(6), ANSWER(7), HANG_UP(8),
        KNOB_ROTATE_LEFT(9), KNOB_ROTATE_RIGHT(10), KNOB_SELECT(11), KNOB_BACK(12),
        KNOB_UP(13), KNOB_DOWN(14), KNOB_LEFT(15), KNOB_RIGHT(16),
        HOME(17),
        /** The list of open apps; only the phone's own screen has one. */
        RECENTS(18);

        companion object {
            fun of(code: Int): KeyAction? = entries.firstOrNull { it.code == code }
        }
    }

    fun encode(): ByteArray {
        when (this) {
            // Media goes out many times a second: build it without stream copies.
            is VideoFrame -> {
                val bytes = ByteArray(HEADER + 8 + data.size)
                bytes[0] = TYPE_VIDEO_FRAME.toByte()
                bytes[1] = (if (keyframe) FLAG_KEYFRAME else 0).toByte()
                for (i in 0 until 8) bytes[HEADER + i] = (ptsMicros ushr (56 - 8 * i)).toByte()
                data.copyInto(bytes, HEADER + 8)
                return bytes
            }
            is AudioPcm -> {
                val bytes = ByteArray(HEADER + 1 + data.size)
                bytes[0] = TYPE_AUDIO_PCM.toByte()
                bytes[2] = stream.toByte()
                data.copyInto(bytes, HEADER + 1)
                return bytes
            }
            else -> Unit
        }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            when (this) {
                is Hello -> {
                    out.writeByte(TYPE_HELLO); out.writeByte(0)
                    out.writeInt(version); out.writeUTF(kind); out.writeUTF(label)
                }
                is DisplayCaps -> {
                    out.writeByte(TYPE_DISPLAY_CAPS); out.writeByte(if (night) FLAG_NIGHT else 0)
                    out.writeInt(widthPx); out.writeInt(heightPx); out.writeInt(widthMm); out.writeInt(heightMm)
                    out.writeInt(densityDpi)
                    out.writeByte(videoCodecs.size); videoCodecs.forEach(out::writeUTF)
                    out.writeUTF(locale)
                }
                is Status -> {
                    out.writeByte(TYPE_STATUS); out.writeByte(if (inCall) FLAG_IN_CALL else 0)
                    out.writeByte(state.code); out.writeUTF(text)
                }
                is End -> {
                    out.writeByte(TYPE_END); out.writeByte(0); out.writeUTF(reason)
                }
                is VideoConfig -> {
                    out.writeByte(TYPE_VIDEO_CONFIG); out.writeByte(0)
                    out.writeUTF(mime); out.writeInt(widthPx); out.writeInt(heightPx)
                    out.writeByte(csd.size)
                    csd.forEach { out.writeInt(it.size); out.write(it) }
                }
                is AudioStart -> {
                    out.writeByte(TYPE_AUDIO_START); out.writeByte(0)
                    out.writeByte(stream); out.writeByte(kind.code); out.writeInt(sampleRate); out.writeByte(channels)
                }
                is AudioStop -> {
                    out.writeByte(TYPE_AUDIO_STOP); out.writeByte(0); out.writeByte(stream)
                }
                is AudioDuck -> {
                    out.writeByte(TYPE_AUDIO_DUCK); out.writeByte(if (ducked) FLAG_DUCKED else 0)
                }
                is Touch -> {
                    out.writeByte(TYPE_TOUCH); out.writeByte(0)
                    out.writeByte(contacts.size)
                    contacts.forEach {
                        out.writeByte(it.id); out.writeByte(if (it.down) 1 else 0); out.writeInt(it.x); out.writeInt(it.y)
                    }
                }
                is Key -> {
                    out.writeByte(TYPE_KEY); out.writeByte(if (down) FLAG_DOWN else 0); out.writeByte(action.code)
                }
                KeyframeRequest -> {
                    out.writeByte(TYPE_KEYFRAME_REQUEST); out.writeByte(0)
                }
                is Appearance -> {
                    out.writeByte(TYPE_APPEARANCE); out.writeByte(if (night) FLAG_NIGHT else 0)
                }
                is WifiConfig -> {
                    out.writeByte(TYPE_WIFI_CONFIG); out.writeByte(0)
                    out.writeByte(current?.code ?: 0)
                    out.writeByte(supported.size); supported.forEach { out.writeByte(it.code) }
                    out.writeByte(credentialModes.size); credentialModes.forEach { out.writeByte(it.code) }
                    out.writeUTF(ssid)
                }
                is SetWifiMode -> {
                    out.writeByte(TYPE_SET_WIFI_MODE); out.writeByte(0); out.writeByte(mode.code)
                    out.writeUTF(ssid); out.writeUTF(password)
                }
                is ConnectionModes -> {
                    out.writeByte(TYPE_CONNECTION_MODES); out.writeByte(0)
                    out.writeByte(current?.code ?: 0)
                    out.writeByte(supported.size); supported.forEach { out.writeByte(it.code) }
                }
                is SetConnectionMode -> {
                    out.writeByte(TYPE_SET_CONNECTION_MODE); out.writeByte(0); out.writeByte(mode.code)
                }
                is Picture -> {
                    out.writeByte(TYPE_PICTURE); out.writeByte(if (wanted) FLAG_WANTED else 0)
                }
                is NowPlayingWanted -> {
                    out.writeByte(TYPE_NOW_PLAYING_WANTED); out.writeByte(if (wanted) FLAG_WANTED else 0)
                }
                is NowPlaying -> {
                    out.writeByte(TYPE_NOW_PLAYING); out.writeByte(if (playing) FLAG_PLAYING else 0)
                    out.writeUTF(title); out.writeUTF(artist)
                }
                is NowPlayingArt -> {
                    out.writeByte(TYPE_NOW_PLAYING_ART); out.writeByte(0); out.write(data)
                }
                is Other -> {
                    out.writeByte(type); out.writeByte(flags); out.write(body)
                }
                is VideoFrame, is AudioPcm -> error("encoded above")
            }
        }
        return bytes.toByteArray()
    }

    companion object {
        const val TYPE_HELLO = 1
        const val TYPE_DISPLAY_CAPS = 2
        const val TYPE_STATUS = 3
        const val TYPE_END = 4
        const val TYPE_VIDEO_CONFIG = 5
        const val TYPE_VIDEO_FRAME = 6
        const val TYPE_AUDIO_START = 7
        const val TYPE_AUDIO_PCM = 8
        const val TYPE_AUDIO_STOP = 9
        const val TYPE_AUDIO_DUCK = 10
        const val TYPE_TOUCH = 11
        const val TYPE_KEY = 12
        const val TYPE_KEYFRAME_REQUEST = 13
        const val TYPE_APPEARANCE = 14
        const val TYPE_WIFI_CONFIG = 15
        const val TYPE_SET_WIFI_MODE = 16
        const val TYPE_PICTURE = 17
        const val TYPE_NOW_PLAYING = 18
        const val TYPE_NOW_PLAYING_ART = 19
        const val TYPE_NOW_PLAYING_WANTED = 20
        const val TYPE_CONNECTION_MODES = 21
        const val TYPE_SET_CONNECTION_MODE = 22

        private const val HEADER = 2
        private const val FLAG_NIGHT = 1
        private const val FLAG_IN_CALL = 1
        private const val FLAG_KEYFRAME = 1
        private const val FLAG_DUCKED = 1
        private const val FLAG_DOWN = 1
        private const val FLAG_WANTED = 1
        private const val FLAG_PLAYING = 1

        fun decode(payload: ByteArray): SessionMessage {
            if (payload.size < HEADER) throw RelayProtocolException("session message of ${payload.size} bytes")
            val type = payload[0].toInt() and 0xFF
            val flags = payload[1].toInt() and 0xFF
            val other = { Other(type, flags, payload.copyOfRange(HEADER, payload.size)) }
            when (type) {
                TYPE_VIDEO_FRAME -> {
                    if (payload.size < HEADER + 8) throw RelayProtocolException("truncated session message $type")
                    var pts = 0L
                    for (i in 0 until 8) pts = (pts shl 8) or (payload[HEADER + i].toLong() and 0xFF)
                    return VideoFrame(pts, flags and FLAG_KEYFRAME != 0, payload.copyOfRange(HEADER + 8, payload.size))
                }
                TYPE_AUDIO_PCM -> {
                    if (payload.size < HEADER + 1) throw RelayProtocolException("truncated session message $type")
                    return AudioPcm(payload[HEADER].toInt() and 0xFF, payload.copyOfRange(HEADER + 1, payload.size))
                }
            }
            try {
                DataInputStream(ByteArrayInputStream(payload, HEADER, payload.size - HEADER)).use { input ->
                    return when (type) {
                        TYPE_HELLO -> Hello(input.readInt(), input.readUTF(), input.readUTF())
                        TYPE_DISPLAY_CAPS -> DisplayCaps(
                            widthPx = input.readInt(),
                            heightPx = input.readInt(),
                            widthMm = input.readInt(),
                            heightMm = input.readInt(),
                            densityDpi = input.readInt(),
                            videoCodecs = List(input.readUnsignedByte()) { input.readUTF() },
                            night = flags and FLAG_NIGHT != 0,
                            locale = input.readUTF(),
                        )
                        TYPE_STATUS -> Status(
                            state = SourceStatus.of(input.readUnsignedByte()),
                            inCall = flags and FLAG_IN_CALL != 0,
                            text = input.readUTF(),
                        )
                        TYPE_END -> End(input.readUTF())
                        TYPE_VIDEO_CONFIG -> {
                            val mime = input.readUTF()
                            val width = input.readInt()
                            val height = input.readInt()
                            val csd = List(input.readUnsignedByte()) {
                                val size = input.readInt()
                                if (size < 0 || size > payload.size) throw RelayProtocolException("csd of $size bytes")
                                ByteArray(size).also(input::readFully)
                            }
                            VideoConfig(mime, width, height, csd)
                        }
                        TYPE_AUDIO_START -> {
                            val stream = input.readUnsignedByte()
                            val kind = AudioKind.of(input.readUnsignedByte())
                            val rate = input.readInt()
                            val channels = input.readUnsignedByte()
                            if (kind == null) other() else AudioStart(stream, kind, rate, channels)
                        }
                        TYPE_AUDIO_STOP -> AudioStop(input.readUnsignedByte())
                        TYPE_AUDIO_DUCK -> AudioDuck(flags and FLAG_DUCKED != 0)
                        TYPE_TOUCH -> Touch(
                            List(input.readUnsignedByte()) {
                                val id = input.readUnsignedByte()
                                val down = input.readUnsignedByte() != 0
                                Contact(id, input.readInt(), input.readInt(), down)
                            },
                        )
                        TYPE_KEY -> KeyAction.of(input.readUnsignedByte())?.let { Key(it, flags and FLAG_DOWN != 0) } ?: other()
                        TYPE_KEYFRAME_REQUEST -> KeyframeRequest
                        TYPE_APPEARANCE -> Appearance(flags and FLAG_NIGHT != 0)
                        TYPE_WIFI_CONFIG -> {
                            val current = WifiLinkMode.of(input.readUnsignedByte())
                            // A mode this version does not know is left out of the list.
                            val supported = List(input.readUnsignedByte()) { WifiLinkMode.of(input.readUnsignedByte()) }.filterNotNull()
                            val credentialModes = List(input.readUnsignedByte()) { WifiLinkMode.of(input.readUnsignedByte()) }.filterNotNull()
                            WifiConfig(supported, current, credentialModes, input.readUTF())
                        }
                        TYPE_SET_WIFI_MODE -> WifiLinkMode.of(input.readUnsignedByte())?.let { SetWifiMode(it, input.readUTF(), input.readUTF()) } ?: other()
                        TYPE_CONNECTION_MODES -> {
                            val current = ConnectionMode.of(input.readUnsignedByte())
                            // A mode this version does not know is left out of the list.
                            ConnectionModes(List(input.readUnsignedByte()) { ConnectionMode.of(input.readUnsignedByte()) }.filterNotNull(), current)
                        }
                        TYPE_SET_CONNECTION_MODE -> ConnectionMode.of(input.readUnsignedByte())?.let(::SetConnectionMode) ?: other()
                        TYPE_PICTURE -> Picture(flags and FLAG_WANTED != 0)
                        TYPE_NOW_PLAYING_WANTED -> NowPlayingWanted(flags and FLAG_WANTED != 0)
                        TYPE_NOW_PLAYING -> NowPlaying(input.readUTF(), input.readUTF(), flags and FLAG_PLAYING != 0)
                        TYPE_NOW_PLAYING_ART -> NowPlayingArt(payload.copyOfRange(HEADER, payload.size))
                        else -> other()
                    }
                }
            } catch (_: EOFException) {
                throw RelayProtocolException("truncated session message $type")
            }
        }
    }
}
