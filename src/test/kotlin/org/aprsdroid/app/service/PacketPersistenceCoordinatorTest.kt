package org.aprsdroid.app.service

import org.aprsdroid.app.model.PostType
import net.ab0oo.aprs.parser.APRSPacket
import net.ab0oo.aprs.parser.Position as AprsPosition
import net.ab0oo.aprs.parser.CourseAndSpeedExtension
import org.aprsdroid.app.data.repository.PacketPostRepository
import org.junit.Assert.assertEquals
import org.junit.Test

class PacketPersistenceCoordinatorTest {
    @Test
    fun postRoutingMatchesLegacyRules() = kotlinx.coroutines.test.runTest {
        assertEquals(PostRoute.PARSE, postRoute(PostType.TYPE_POST))
        assertEquals(PostRoute.PARSE, postRoute(PostType.TYPE_INCMG))
        assertEquals(PostRoute.PARSE, postRoute(PostType.TYPE_TX))
        assertEquals(PostRoute.LOG_ONLY, postRoute(PostType.TYPE_INFO))
        assertEquals(PostRoute.LOG_ONLY, postRoute(PostType.TYPE_ERROR))
    }

    @Test
    fun logOnlyPostPersistsThenLogsThenBroadcasts() = kotlinx.coroutines.test.runTest {
        val events = mutableListOf<String>()
        val repository = RecordingRepository(events)
        val coordinator = coordinator(
            repository = repository,
            events = events,
            parser = { throw AssertionError("parser must not run") },
        )

        coordinator.addPost(PostType.TYPE_INFO, null, "hello")

        assertEquals(
            listOf(
                "store:123:1::hello",
                "log:null:hello",
                "update:1:hello",
            ),
            events,
        )
    }

    @Test
    fun parsedPostPersistsThenAttemptsParseThenBroadcasts() = kotlinx.coroutines.test.runTest {
        val events = mutableListOf<String>()
        val repository = RecordingRepository(events)
        val failure = IllegalStateException("parse")
        val coordinator = coordinator(
            repository = repository,
            events = events,
            parser = { throw failure },
        )

        coordinator.addPost(PostType.TYPE_TX, "Sent", "packet")

        assertEquals(
            listOf(
                "store:123:4:Sent:packet",
                "parseFailure:packet:${failure}",
                "update:4:packet",
            ),
            events,
        )
    }

    @Test
    fun parsedPostExtractsCallSignForDirectIndexing() = kotlinx.coroutines.test.runTest {
        val events = mutableListOf<String>()
        val repository = RecordingRepository(events)
        val failure = IllegalStateException("parse")
        val coordinator = coordinator(
            repository = repository,
            events = events,
            parser = { throw failure },
        )

        coordinator.addPost(PostType.TYPE_INCMG, "recv", "BH7HPW-1>APRS4G,TCPIP*:/test")

        assertEquals(
            listOf(
                "store:123:3:recv:BH7HPW-1>APRS4G,TCPIP*:/test:call=BH7HPW-1",
                "parseFailure:BH7HPW-1>APRS4G,TCPIP*:/test:java.lang.IllegalStateException: parse",
                "update:3:BH7HPW-1>APRS4G,TCPIP*:/test:call=BH7HPW-1",
            ),
            events,
        )
    }

    @Test fun burstCommitsRawLogsBeforeCallbacksAndKeepsOrder() = kotlinx.coroutines.test.runTest {
        val events = mutableListOf<String>()
        val coordinator = coordinator(RecordingRepository(events), events) { error("bad packet") }
        coordinator.addPosts(listOf(
            ServicePost(PostType.TYPE_INCMG, null, "bad") { events += "ack" },
            ServicePost(PostType.TYPE_INFO, null, "next") { events += "done" },
        ))
        assertEquals(listOf(
            "store:123:3::bad", "store:123:1::next",
            "parseFailure:bad:java.lang.IllegalStateException: bad packet", "update:3:bad", "ack",
            "log:null:next", "update:1:next", "done",
        ), events)
    }

    private fun coordinator(
        repository: PacketPostRepository,
        events: MutableList<String>,
        parser: (String) -> APRSPacket,
    ) = PacketPersistenceCoordinator(
        repository = repository,
        callSsid = { "N0CALL" },
        onOwnDigipeat = { digi, info -> events += "digipeat:$digi:$info" },
        onMessage = { _, _, _ -> events += "message" },
        onPositionPersisted = { _, _, _, _, _ -> events += "position" },
        onPostUpdated = { type, message, call -> events += "update:$type:$message" + if (call != null) ":call=$call" else "" },
        onLogOnly = { status, message -> events += "log:$status:$message" },
        onDebug = { message -> events += "debug:$message" },
        onParseFailure = { message, error -> events += "parseFailure:$message:$error" },
        packetParser = parser,
        clock = { 123L },
    )

    private class RecordingRepository(
        private val events: MutableList<String>,
    ) : PacketPostRepository {
        override suspend fun addPost(ts: Long, postType: Int, status: String, message: String, call: String?) {
            events += "store:$ts:$postType:$status:$message" + if (call != null) ":call=$call" else ""
        }

        override suspend fun addPosition(
            ts: Long,
            packet: APRSPacket,
            position: AprsPosition,
            courseAndSpeed: CourseAndSpeedExtension?,
            objectName: String?,
        ) {
            events += "position-store"
        }
    }
}
