package com.shilapi.relay

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException

/** A source app the hub can start, as the head unit lists it. */
class SourceInfo(val id: String, val label: String, val icon: ByteArray = ByteArray(0)) {
    override fun equals(other: Any?): Boolean =
        other is SourceInfo && other.id == id && other.label == label && other.icon.contentEquals(icon)

    override fun hashCode(): Int = (id.hashCode() * 31 + label.hashCode()) * 31 + icon.contentHashCode()

    override fun toString(): String = "SourceInfo(id=$id, label=$label, icon=${icon.size} bytes)"
}

/** Messages on channel 0 between the Relay Hub and the head unit. */
sealed class ControlMessage {
    data class HuHello(val version: Int, val huId: String) : ControlMessage()
    data class HubHello(val version: Int, val sources: List<SourceInfo>) : ControlMessage()
    data class StartSource(val sourceId: String) : ControlMessage()
    object StopSource : ControlMessage() {
        override fun toString() = "StopSource"
    }
    data class SourceState(
        val sourceId: String,
        val channel: Int,
        val state: State,
        val errorCode: Int = 0,
        val message: String = "",
    ) : ControlMessage()
    data class Ping(val nonce: Long, val sentNanos: Long) : ControlMessage()
    data class Pong(val nonce: Long, val sentNanos: Long) : ControlMessage()

    /**
     * The phone that runs the hub, for the head unit's screen: its [name], and how it is on the air. [ssid] is the
     * Wi-Fi network it is on, [hotspotSsid] and [hotspotPassword] are the settings of its own hotspot, also while that
     * is off, [bluetoothName] is what other devices see it as; blank when Android does not tell. Sent after the hello and at
     * every change.
     */
    data class PhoneState(
        val name: String,
        val network: Network,
        val ssid: String = "",
        val hotspotSsid: String = "",
        val hotspotPassword: String = "",
        val bluetoothName: String = "",
    ) : ControlMessage() {
        // For logs, so without the networks.
        override fun toString() = "PhoneState(name=$name, network=$network)"
    }

    /** The driver has the phone join the Wi-Fi network [ssid]; a blank [password] uses the one the phone has saved. For when no source has [SessionMessage.WifiConfig]. */
    data class JoinWifi(val ssid: String, val password: String = "") : ControlMessage() {
        // For logs, so without the network.
        override fun toString() = "JoinWifi"
    }

    /**
     * Says that the hub takes [JoinWifi]. [saved] are the networks the phone has a password for, as far as Android tells;
     * [problem] is what went wrong with the last [JoinWifi], or blank. Sent after the hello, at every change and as an answer.
     */
    data class WifiNetworks(val saved: List<String> = emptyList(), val problem: String = "") : ControlMessage() {
        override fun toString() = "WifiNetworks(${saved.size} saved, problem=${problem.isNotEmpty()})"
    }

    /**
     * Whether the phone keeps its screen on while the head unit is connected, because Wi-Fi is slow with the screen off.
     * The head unit sends what the driver chose; the hub sends what holds, after the hello and at every change, which
     * also says that it takes this message.
     */
    data class KeepScreenOn(val on: Boolean) : ControlMessage()

    /**
     * The sources that run on, unseen, while another one has the screen, or whose apps are open on the phone, with commas
     * between; blank for none. Sent when a head unit's source
     * starts and at every change, which also says that the hub takes [StopOne].
     */
    data class PlaysBehind(val sourceId: String) : ControlMessage()

    /** Stops only [sourceId], where [StopSource] stops all. When it had the screen, the source that played behind gets it. */
    data class StopOne(val sourceId: String) : ControlMessage()

    /**
     * The settings of the head units, which the hub keeps. The hub sends all of them before its [HubHello] and again as the
     * answer to a change; the head unit sends those that changed. A hub that sends this also takes [LogPart].
     * What the keys mean is up to the head units.
     */
    data class Settings(val values: Map<String, String>) : ControlMessage() {
        // For logs, so without the networks and passwords in it.
        override fun toString() = "Settings(${values.size} values)"
    }

    /**
     * A piece of the head unit's log file [name], for the hub to keep: [data] belongs at [offset], and [last] ends the file.
     * The head unit waits for [LogTaken] before it sends the next one, so that the link stays free for picture and sound.
     */
    class LogPart(val name: String, val offset: Int, val last: Boolean, val data: ByteArray) : ControlMessage() {
        override fun equals(other: Any?): Boolean =
            other is LogPart && other.name == name && other.offset == offset && other.last == last && other.data.contentEquals(data)

        override fun hashCode(): Int = (name.hashCode() * 31 + offset) * 31 + data.contentHashCode()

        override fun toString(): String = "LogPart($name, ${data.size} bytes at $offset, last=$last)"
    }

    /** The hub has [size] bytes of the log file [name] now; [problem] is why it could not take the last piece, or blank. */
    data class LogTaken(val name: String, val size: Int, val problem: String = "") : ControlMessage()

    /**
     * The driver clears the phone's list of recent apps, but for the source in front. The hub answers with how many apps it
     * [removed], or -1 when it could not.
     */
    data class ClearRecents(val removed: Int = 0) : ControlMessage()

    /** A log line from the phone, for testing while adb cannot reach it. Debug builds only. */
    data class Log(val origin: String, val line: String) : ControlMessage()

    /** A type this version does not know; ignored so that newer peers can add messages. */
    data class Unknown(val type: Int) : ControlMessage()

    enum class State(val code: Int) {
        STARTING(1), CONNECTED(2), STOPPED(3), FAILED(4);

        companion object {
            fun of(code: Int): State =
                entries.firstOrNull { it.code == code } ?: throw RelayProtocolException("unknown source state $code")
        }
    }

    enum class Network(val code: Int) {
        /** Wi-Fi and the hotspot are both off. */
        OFF(1),

        /** Wi-Fi is on, without a network. */
        DISCONNECTED(2), CONNECTING(3), WIFI(4), HOTSPOT(5);

        companion object {
            fun of(code: Int): Network =
                entries.firstOrNull { it.code == code } ?: throw RelayProtocolException("unknown phone network $code")
        }
    }

    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            when (this) {
                is HuHello -> {
                    out.writeByte(TYPE_HU_HELLO); out.writeInt(version); out.writeUTF(huId)
                }
                is HubHello -> {
                    out.writeByte(TYPE_HUB_HELLO); out.writeInt(version); out.writeShort(sources.size)
                    sources.forEach { source ->
                        out.writeUTF(source.id); out.writeUTF(source.label)
                        out.writeInt(source.icon.size); out.write(source.icon)
                    }
                }
                is StartSource -> {
                    out.writeByte(TYPE_START_SOURCE); out.writeUTF(sourceId)
                }
                StopSource -> out.writeByte(TYPE_STOP_SOURCE)
                is SourceState -> {
                    out.writeByte(TYPE_SOURCE_STATE); out.writeUTF(sourceId); out.writeByte(channel)
                    out.writeByte(state.code); out.writeInt(errorCode); out.writeUTF(message)
                }
                is Ping -> {
                    out.writeByte(TYPE_PING); out.writeLong(nonce); out.writeLong(sentNanos)
                }
                is Pong -> {
                    out.writeByte(TYPE_PONG); out.writeLong(nonce); out.writeLong(sentNanos)
                }
                is Log -> {
                    out.writeByte(TYPE_LOG); out.writeUTF(origin); out.writeUTF(line.take(MAX_LOG_CHARS))
                }
                is PhoneState -> {
                    out.writeByte(TYPE_PHONE_STATE); out.writeUTF(name); out.writeByte(network.code); out.writeUTF(ssid)
                    out.writeUTF(hotspotSsid); out.writeUTF(hotspotPassword); out.writeUTF(bluetoothName)
                }
                is JoinWifi -> {
                    out.writeByte(TYPE_JOIN_WIFI); out.writeUTF(ssid); out.writeUTF(password)
                }
                is WifiNetworks -> {
                    out.writeByte(TYPE_WIFI_NETWORKS); out.writeShort(saved.size); saved.forEach(out::writeUTF); out.writeUTF(problem)
                }
                is KeepScreenOn -> {
                    out.writeByte(TYPE_KEEP_SCREEN_ON); out.writeBoolean(on)
                }
                is PlaysBehind -> {
                    out.writeByte(TYPE_PLAYS_BEHIND); out.writeUTF(sourceId)
                }
                is StopOne -> {
                    out.writeByte(TYPE_STOP_ONE); out.writeUTF(sourceId)
                }
                is Settings -> {
                    out.writeByte(TYPE_SETTINGS); out.writeShort(values.size)
                    values.forEach { (key, value) -> out.writeUTF(key); out.writeUTF(value) }
                }
                is LogPart -> {
                    out.writeByte(TYPE_LOG_PART); out.writeUTF(name); out.writeInt(offset); out.writeBoolean(last)
                    out.writeInt(data.size); out.write(data)
                }
                is LogTaken -> {
                    out.writeByte(TYPE_LOG_TAKEN); out.writeUTF(name); out.writeInt(size); out.writeUTF(problem)
                }
                is ClearRecents -> {
                    out.writeByte(TYPE_CLEAR_RECENTS); out.writeInt(removed)
                }
                is Unknown -> throw IllegalStateException("cannot encode an unknown message")
            }
        }
        return bytes.toByteArray()
    }

    companion object {
        private const val TYPE_HU_HELLO = 1
        private const val TYPE_HUB_HELLO = 2
        private const val TYPE_START_SOURCE = 3
        private const val TYPE_STOP_SOURCE = 4
        private const val TYPE_SOURCE_STATE = 5
        private const val TYPE_PING = 6
        private const val TYPE_PONG = 7
        private const val TYPE_LOG = 8
        private const val TYPE_PHONE_STATE = 9
        private const val TYPE_JOIN_WIFI = 10
        private const val TYPE_WIFI_NETWORKS = 11
        private const val TYPE_KEEP_SCREEN_ON = 12
        private const val TYPE_PLAYS_BEHIND = 13
        private const val TYPE_STOP_ONE = 14
        private const val TYPE_SETTINGS = 15
        private const val TYPE_LOG_PART = 16
        private const val TYPE_LOG_TAKEN = 17
        private const val TYPE_CLEAR_RECENTS = 18

        /** The most bytes of a log file in one [LogPart]. */
        const val MAX_LOG_PART = 16 * 1024

        /** writeUTF holds at most 65535 bytes; 8000 characters stay below it in any script. */
        private const val MAX_LOG_CHARS = 8000
        private const val MAX_ICON_BYTES = 256 * 1024

        fun decode(payload: ByteArray): ControlMessage {
            if (payload.isEmpty()) throw RelayProtocolException("empty control message")
            try {
                DataInputStream(ByteArrayInputStream(payload)).use { input ->
                    return when (val type = input.readUnsignedByte()) {
                        TYPE_HU_HELLO -> HuHello(input.readInt(), input.readUTF())
                        TYPE_HUB_HELLO -> {
                            val version = input.readInt()
                            val count = input.readUnsignedShort()
                            HubHello(version, List(count) {
                                val id = input.readUTF()
                                val label = input.readUTF()
                                val size = input.readInt()
                                if (size < 0 || size > MAX_ICON_BYTES) throw RelayProtocolException("icon of $size bytes")
                                SourceInfo(id, label, ByteArray(size).also { input.readFully(it) })
                            })
                        }
                        TYPE_START_SOURCE -> StartSource(input.readUTF())
                        TYPE_STOP_SOURCE -> StopSource
                        TYPE_SOURCE_STATE -> SourceState(
                            sourceId = input.readUTF(),
                            channel = input.readUnsignedByte(),
                            state = State.of(input.readUnsignedByte()),
                            errorCode = input.readInt(),
                            message = input.readUTF(),
                        )
                        TYPE_PING -> Ping(input.readLong(), input.readLong())
                        TYPE_PONG -> Pong(input.readLong(), input.readLong())
                        TYPE_LOG -> Log(input.readUTF(), input.readUTF())
                        TYPE_PHONE_STATE -> {
                            // The first hubs with this message ended it after the Wi-Fi network, later ones after the hotspot.
                            fun more() = if (input.available() > 0) input.readUTF() else ""
                            PhoneState(input.readUTF(), Network.of(input.readUnsignedByte()), input.readUTF(), more(), more(), more())
                        }
                        TYPE_JOIN_WIFI -> JoinWifi(input.readUTF(), input.readUTF())
                        TYPE_WIFI_NETWORKS -> WifiNetworks(List(input.readUnsignedShort()) { input.readUTF() }, input.readUTF())
                        TYPE_KEEP_SCREEN_ON -> KeepScreenOn(input.readBoolean())
                        TYPE_PLAYS_BEHIND -> PlaysBehind(input.readUTF())
                        TYPE_STOP_ONE -> StopOne(input.readUTF())
                        TYPE_SETTINGS -> Settings(List(input.readUnsignedShort()) { input.readUTF() to input.readUTF() }.toMap())
                        TYPE_LOG_PART -> {
                            val name = input.readUTF()
                            val offset = input.readInt()
                            val last = input.readBoolean()
                            val size = input.readInt()
                            if (offset < 0 || size < 0 || size > MAX_LOG_PART) throw RelayProtocolException("log part of $size bytes at $offset")
                            LogPart(name, offset, last, ByteArray(size).also { input.readFully(it) })
                        }
                        TYPE_LOG_TAKEN -> LogTaken(input.readUTF(), input.readInt(), input.readUTF())
                        TYPE_CLEAR_RECENTS -> ClearRecents(input.readInt())
                        else -> Unknown(type)
                    }
                }
            } catch (_: EOFException) {
                throw RelayProtocolException("truncated control message")
            }
        }
    }
}
