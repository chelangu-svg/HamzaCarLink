package dev.caraalink.carlife

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModuleStatusTest {
    private fun status(vararg modules: Pair<Int, Int>) = ProtoWriter().varint(1, modules.size).also { w ->
        modules.forEach { (id, on) -> w.bytes(2, ProtoWriter().varint(1, id).varint(2, on).build()) }
    }.build()

    private fun matched() = Handshake(HeadUnitIdentity(), VideoRequest(1920, 720, 30)).apply {
        receive(Msg.VERSION_MATCH_STATUS, ProtoWriter().varint(1, 1).build())
    }

    private fun opened(vararg modules: Pair<Int, Int>): List<Pair<Int?, Int?>> {
        val reply = matched().receive(Msg.MODULE_STATUS, status(*modules)).single()
        assertEquals(Msg.MODULE_CONTROL, reply.type)
        return ProtoReader.parse(reply.body).messages(2).map { it.int(1) to it.int(2) }
    }

    @Test fun `closed navigation and media modules are opened`() =
        assertEquals(listOf(1 to 1, 2 to 1, 7 to 1), opened(1 to 1, 2 to 0, 7 to 0))

    @Test fun `paused music and unused voice stay closed`() {
        assertEquals(listOf(2 to 1), opened(2 to 0, 3 to 0, 4 to 0, 6 to 0))
        assertEquals(listOf(3 to 1, 4 to 1), opened(3 to 1, 4 to 1))
    }

    @Test fun `nothing is sent for an empty report or before the version is agreed`() {
        assertTrue(matched().receive(Msg.MODULE_STATUS, Wire.EMPTY).isEmpty())
        assertTrue(Handshake(HeadUnitIdentity(), VideoRequest(1920, 720, 30)).receive(Msg.MODULE_STATUS, status(2 to 0)).isEmpty())
    }
}
