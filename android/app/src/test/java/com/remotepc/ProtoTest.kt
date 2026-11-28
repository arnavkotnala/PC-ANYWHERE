package com.remotepc

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cross-language conformance tests.
 *
 * Every expected value below was produced by the Python agent (`protocol.py`)
 * from the dummy pairing key [TEST_KEY]. They exist because the client and the
 * agent are written in different languages, with different crypto libraries and
 * different default byte orders -- exactly the kind of mismatch that shows up
 * as a blank screen on the phone with no error logged anywhere. Running these
 * on the JVM catches it without needing a device.
 *
 * TEST_KEY is a fixed throwaway used only by this test. Real pairing keys are
 * generated randomly by the agent and never appear in source control.
 */
class ProtoTest {

    private val TEST_KEY = "AAAABBBBCCCCDDDDEEEEFFFFGGGGHHHH"

    private fun hex(s: String): ByteArray {
        val out = ByteArray(s.length / 2)
        for (i in out.indices) out[i] = s.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        return out
    }

    private fun toHex(b: ByteArray): String = b.joinToString("") { String.format("%02x", it) }

    @Test
    fun roomIdMatchesPython() {
        assertEquals("f1c485ad26460cef0f1423920eda6549", Proto.roomId(Proto.keyFromString(TEST_KEY)))
    }

    @Test
    fun aesKeyMatchesPython() {
        assertEquals(
            "c00946c18e7f20232223f91a6e122038f4422c01c86456acb7bdcabe86e00d47",
            toHex(Proto.aesKey(Proto.keyFromString(TEST_KEY)))
        )
    }

    @Test
    fun keyParsingToleratesHumanFormatting() {
        val canonical = Proto.keyFromString(TEST_KEY)
        assertArrayEquals(canonical, Proto.keyFromString("aaaa-bbbb-cccc-dddd-eeee-ffff-gggg-hhhh"))
        assertArrayEquals(canonical, Proto.keyFromString(" AAAA BBBB CCCC DDDD EEEE FFFF GGGG HHHH "))
    }

    @Test
    fun decryptsCiphertextProducedByPython() {
        val blob = hex(
            "000102030405060708090a0b38b16384c20cb4251226bd114c05821438183c84" +
            "995162d7dcc0d3e59a7cf9204e88b819af2b00f848f795048890534be77607bc" +
            "f4e9c7701414f07e"
        )
        val plain = Proto.Crypto(Proto.keyFromString(TEST_KEY)).decrypt(blob)
        assertEquals(
            "010000002a01050002d0006400c80001000000000008000800000010000102030405060708090a0b0c0d0e0f",
            toHex(plain)
        )
    }

    @Test
    fun decodesPythonFrame() {
        val plain = hex(
            "010000002a01050002d0006400c80001000000000008000800000010000102030405060708090a0b0c0d0e0f"
        )
        val f = Proto.decode(plain) as Proto.Frame
        assertEquals(42, f.seq)
        assertTrue(f.keyframe)
        assertEquals(1280, f.w)
        assertEquals(720, f.h)
        assertEquals(100, f.cursorX)
        assertEquals(200, f.cursorY)
        assertEquals(1, f.tiles.size)
        val t = f.tiles[0]
        assertEquals(0, t.x); assertEquals(0, t.y)
        assertEquals(8, t.w); assertEquals(8, t.h)
        assertEquals(16, t.len)
        assertEquals(
            "000102030405060708090a0b0c0d0e0f",
            toHex(t.jpeg.copyOfRange(t.off, t.off + t.len))
        )
    }

    @Test
    fun encryptRoundTripsThroughOurOwnLayout() {
        // Proves the Kotlin side writes a layout it can read back, which is the
        // same layout the Python side parses (pinned by the test above).
        val c = Proto.Crypto(Proto.keyFromString(TEST_KEY))
        val plain = "the quick brown fox".toByteArray()
        assertArrayEquals(plain, c.decrypt(c.encrypt(plain)))
    }

    @Test
    fun encodersMatchPythonBytes() {
        assertEquals("020000002a", toHex(Proto.ack(42)))
        assertEquals("04", toHex(Proto.refresh()))
        assertEquals("0301014000b4", toHex(Proto.move(320, 180)))
        assertEquals("030201014000b4", toHex(Proto.down(Proto.BTN_RIGHT, 320, 180)))
        assertEquals("0304fffd0000", toHex(Proto.scroll(-3, 0)))
        assertEquals("030501001b", toHex(Proto.key(true, 0x1B)))
        assertEquals("0306486920c3a9", toHex(Proto.text("Hi é")))
        assertEquals("03070200110043", toHex(Proto.combo(intArrayOf(0x11, 0x43))))
        assertEquals("06460f0500", toHex(Proto.quality(70, 15, 1280)))
    }

    @Test
    fun negativeCoordinatesSurviveTheWire() {
        // -1 means "cursor is not on the captured monitor". A signed/unsigned
        // slip here shows up as the pointer teleporting to a screen corner.
        assertEquals("0301ffffffff", toHex(Proto.move(-1, -1)))
    }
}
