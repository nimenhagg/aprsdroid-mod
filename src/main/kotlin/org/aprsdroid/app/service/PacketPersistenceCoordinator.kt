package org.aprsdroid.app.service

import org.aprsdroid.app.model.PostType
import net.ab0oo.aprs.parser.APRSPacket
import net.ab0oo.aprs.parser.APRSTypes
import net.ab0oo.aprs.parser.CourseAndSpeedExtension
import net.ab0oo.aprs.parser.InformationField
import net.ab0oo.aprs.parser.MessagePacket
import net.ab0oo.aprs.parser.ObjectPacket
import net.ab0oo.aprs.parser.Parser
import net.ab0oo.aprs.parser.Position as AprsPosition
import net.ab0oo.aprs.parser.PositionPacket
import org.aprsdroid.app.data.repository.PacketPostRepository
import org.aprsdroid.app.data.repository.PacketLog

internal enum class PostRoute {
    PARSE,
    LOG_ONLY,
}

internal fun postRoute(postType: Int): PostRoute = when (postType) {
    PostType.TYPE_POST,
    PostType.TYPE_INCMG,
    PostType.TYPE_TX -> PostRoute.PARSE

    else -> PostRoute.LOG_ONLY
}

/**
 * Owns APRS post persistence and packet parsing/routing previously performed by AprsService.
 *
 * Android broadcasts and notifications stay outside this class and are exposed as callbacks,
 * keeping the Service as the platform boundary while removing database/parser orchestration.
 */
internal class PacketPersistenceCoordinator(
    private val repository: PacketPostRepository,
    private val callSsid: () -> String,
    private val onOwnDigipeat: (lastDigi: String, information: String) -> Unit,
    private val onMessage: suspend (ts: Long, packet: APRSPacket, message: MessagePacket) -> Unit,
    private val onPositionPersisted: (
        ts: Long,
        packet: APRSPacket,
        position: AprsPosition,
        courseAndSpeed: CourseAndSpeedExtension?,
        objectName: String?,
    ) -> Unit,
    private val onPostUpdated: (postType: Int, message: String, call: String?) -> Unit,
    private val onLogOnly: (status: String?, message: String) -> Unit,
    private val onDebug: (message: String) -> Unit,
    private val onParseFailure: (message: String, error: Exception) -> Unit,
    private val packetParser: (String) -> APRSPacket = { Parser.parse(it) },
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    suspend fun addPost(postType: Int, status: String?, message: String) {
        addPosts(listOf(ServicePost(postType, status, message)))
    }

    private fun prepare(post: ServicePost): PacketLog {
        val (postType, status, message) = post
        val ts = clock()
        val extractedCall = if (postType == PostType.TYPE_POST ||
            postType == PostType.TYPE_INCMG ||
            postType == PostType.TYPE_TX) {
            val idx = message.indexOf('>')
            if (idx > 0) message.substring(0, idx).trim() else null
        } else null

        return PacketLog(ts, postType, status, message, extractedCall)
    }

    /** Only the raw log insert is batched. Parsing, ACKs and events run in order after commit. */
    suspend fun addPosts(posts: List<ServicePost>) {
        val rows = posts.map(::prepare)
        repository.addPosts(rows)
        for ((index, row) in rows.withIndex()) {
            try {
                dispatch(row)
                posts[index].afterCommit()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Failure in one callback must not skip the remaining committed packets.
                onParseFailure(row.message, error)
            }
        }
    }

    private suspend fun dispatch(row: PacketLog) {
        val (ts, postType, status, message, extractedCall) = row

        when (postRoute(postType)) {
            PostRoute.PARSE -> parsePacket(ts, message, postType)
            PostRoute.LOG_ONLY -> onLogOnly(status, message)
        }

        ServiceEventBus.postPacketEvent(
            AprsPacketEvent(
                callsign = extractedCall.orEmpty(),
                type = postType,
                source = "",
                packet = message,
                timestamp = ts,
            )
        )

        onPostUpdated(postType, message, extractedCall)
    }

    suspend fun parsePacket(ts: Long, message: String, source: Int) {
        try {
            var rawToParse = message
            val unwrapped = org.aprsdroid.app.aprs.AprsThirdParty.unwrapRecursively(message)
            if (unwrapped.gateways.isNotEmpty()) {
                onDebug("parsePacket: unwrapped ${unwrapped.gateways.size} third-party hop(s), originator: ${unwrapped.innermostSource}")
                rawToParse = unwrapped.innermostRaw
            }

            var packet = packetParser(rawToParse)
            if (packet.type == APRSTypes.T_THIRDPARTY) {
                onDebug("parsePacket: third-party packet from ${packet.sourceCall}")
                val inner = packet.aprsInformation.toString()
                packet = packetParser(inner.substring(1))
            }

            if (
                source == PostType.TYPE_INCMG &&
                packet.sourceCall.equals(callSsid(), ignoreCase = true) &&
                packet.lastUsedDigi != null
            ) {
                onOwnDigipeat(
                    packet.lastUsedDigi.toString(),
                    packet.aprsInformation.toString(),
                )
                return
            }

            if (packet.aprsInformation == null) {
                onDebug("parsePacket() misses payload: $message")
                return
            }
            if (packet.hasFault()) {
                throw Exception("FAP fault")
            }

            when (val information = packet.aprsInformation) {
                is PositionPacket -> addPosition(
                    ts,
                    packet,
                    information,
                    information.position,
                    null,
                )

                is ObjectPacket -> addPosition(
                    ts,
                    packet,
                    information,
                    information.position,
                    information.objectName,
                )

                is MessagePacket -> onMessage(ts, packet, information)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            onParseFailure(message, e)
        }
    }

    fun courseAndSpeed(field: InformationField): CourseAndSpeedExtension? {
        return field.extension as? CourseAndSpeedExtension
    }

    suspend fun addPosition(
        ts: Long,
        packet: APRSPacket,
        field: InformationField,
        position: AprsPosition,
        objectName: String?,
    ) {
        val courseAndSpeed = courseAndSpeed(field)
        repository.addPosition(ts, packet, position, courseAndSpeed, objectName)
        onPositionPersisted(ts, packet, position, courseAndSpeed, objectName)
    }
}
