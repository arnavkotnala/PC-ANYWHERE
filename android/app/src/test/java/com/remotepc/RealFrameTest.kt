package com.remotepc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Decodes a frame captured by the real agent and checks it tiles the screen.
 *
 * `ProtoTest` pins the crypto and the header layout. This pins the part that
 * decides whether anything appears on the phone at all: that the byte offsets
 * recorded while parsing point at genuine JPEG data whose declared dimensions
 * match the tile header, and that the tiles cover every pixel of the frame
 * exactly once.
 *
 * It reads the JPEG's own SOF header rather than running a decoder, because
 * Android unit tests compile against android.jar and have no ImageIO. The
 * pixel content of agent-encoded tiles was separately verified by reassembling
 * them to a PNG with the Python test client.
 *
 * Fixture: `real_frame.bin` -- a synthetic 1280x720 desktop-like image put
 * through the agent's real tiling and JPEG encoder (agent/capture.py),
 * encrypted under the dummy key from ProtoTest.
 */
class RealFrameTest {

    private val testKey = "AAAABBBBCCCCDDDDEEEEFFFFGGGGHHHH"

    private fun fixture(name: String): ByteArray =
        javaClass.classLoader!!.getResourceAsStream(name)!!.readBytes()

    /** Returns (width, height) from the first SOF marker of a baseline JPEG. */
    private fun jpegSize(b: ByteArray): Pair<Int, Int> {
        assertEquals("missing SOI marker", 0xFFD8,
            ((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF))
        var i = 2
        while (i + 9 < b.size) {
            if ((b[i].toInt() and 0xFF) != 0xFF) { i++; continue }
            val marker = b[i + 1].toInt() and 0xFF
            if (marker == 0xD8 || marker == 0x01 || (marker in 0xD0..0xD7)) { i += 2; continue }
            val len = ((b[i + 2].toInt() and 0xFF) shl 8) or (b[i + 3].toInt() and 0xFF)
            // SOF0/1/2 carry the frame dimensions; DHT/DQT/SOS do not.
            if (marker == 0xC0 || marker == 0xC1 || marker == 0xC2) {
                val h = ((b[i + 5].toInt() and 0xFF) shl 8) or (b[i + 6].toInt() and 0xFF)
                val w = ((b[i + 7].toInt() and 0xFF) shl 8) or (b[i + 8].toInt() and 0xFF)
                return Pair(w, h)
            }
            i += 2 + len
        }
        throw AssertionError("no SOF marker found - not a JPEG")
    }

    private fun realFrame(): Proto.Frame {
        val plain = Proto.Crypto(Proto.keyFromString(testKey)).decrypt(fixture("real_frame.bin"))
        val f = Proto.decode(plain) as? Proto.Frame
        assertNotNull("frame failed to parse", f)
        return f!!
    }

    @Test
    fun tilesOfARealCaptureParseAndCoverTheScreen() {
        val f = realFrame()
        assertTrue(f.keyframe)
        assertEquals(1280, f.w)
        assertEquals(720, f.h)
        assertEquals(60, f.tiles.size)      // 1280x720 in 128px tiles = 10 x 6

        val covered = Array(f.h) { BooleanArray(f.w) }

        for (t in f.tiles) {
            assertTrue("tile length out of bounds at ${t.x},${t.y}",
                t.off >= 0 && t.off + t.len <= t.jpeg.size)
            val bytes = t.jpeg.copyOfRange(t.off, t.off + t.len)
            // If the offset arithmetic slipped by even one byte, this fails.
            val (w, h) = jpegSize(bytes)
            assertEquals("tile width mismatch at ${t.x},${t.y}", t.w, w)
            assertEquals("tile height mismatch at ${t.x},${t.y}", t.h, h)

            for (y in t.y until t.y + t.h) for (x in t.x until t.x + t.w) {
                assertTrue("tiles overlap at $x,$y", !covered[y][x])
                covered[y][x] = true
            }
        }

        for (y in 0 until f.h) for (x in 0 until f.w) {
            assertTrue("keyframe left a gap at $x,$y", covered[y][x])
        }
    }

    @Test
    fun tilesCarryRealImageData() {
        // A pipeline that emitted 60 valid but empty tiles would pass every
        // structural check above and still show a blank screen on the phone.
        val f = realFrame()
        var total = 0
        for (t in f.tiles) {
            assertTrue("suspiciously small tile at ${t.x},${t.y}: ${t.len} bytes", t.len > 200)
            total += t.len
        }
        assertTrue("whole keyframe is only $total bytes", total > 40_000)
    }
}
