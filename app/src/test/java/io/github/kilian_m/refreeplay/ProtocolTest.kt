package io.github.kilian_m.refreeplay

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamProtocolTest {
    private val meta = StreamMeta(1920, 1080, 60, 12_000_000, 90, front = true)

    /** What follows the type byte of a packet. */
    private fun body(packet: ByteArray) = DataInputStream(ByteArrayInputStream(packet, 1, packet.size - 1))

    @Test
    fun streamInfoSurvivesTheTrip() {
        val packet = StreamProtocol.metaPacket(meta)
        assertEquals(StreamProtocol.MSG_META, packet[0].toInt())
        assertEquals(meta, StreamProtocol.readMeta(body(packet)))
    }

    @Test
    fun fieldsOfANewerVersionAreSkipped() {
        val old = StreamProtocol.metaPacket(meta)
        // The same message with four more bytes at its end, and the next message behind it.
        val longer = ByteBuffer.allocate(old.size + 4 + 1)
            .put(old[0]).putInt(21 + 4).put(old, 5, 21).putInt(7).put(StreamProtocol.MSG_PING.toByte()).array()
        val inp = body(longer)
        assertEquals(meta, StreamProtocol.readMeta(inp))
        assertEquals(StreamProtocol.MSG_PING, inp.read())
    }

    @Test
    fun streamInfoOfAWrongLengthIsRefused() {
        for (length in listOf(-1, 0, 20, 4097, Int.MAX_VALUE)) {
            val inp = DataInputStream(ByteArrayInputStream(ByteBuffer.allocate(64).putInt(length).array()))
            assertThrows(IOException::class.java) { StreamProtocol.readMeta(inp) }
        }
    }

    @Test
    fun textSurvivesTheTrip() {
        val text = """{"label":"Rück ½× ⚙"}"""
        val packet = StreamProtocol.textPacket(StreamProtocol.MSG_CAPS, text)
        assertEquals(StreamProtocol.MSG_CAPS, packet[0].toInt())
        assertEquals(text, StreamProtocol.readText(body(packet)))
    }

    @Test
    fun textOfAnImpossibleLengthIsRefused() {
        for (length in listOf(-1, (1 shl 18) + 1, Int.MAX_VALUE)) {
            val inp = DataInputStream(ByteArrayInputStream(ByteBuffer.allocate(8).putInt(length).array()))
            assertThrows(IOException::class.java) { StreamProtocol.readText(inp) }
        }
    }

    @Test
    fun theSameVideoMayBeHeldDifferently() {
        assertTrue(meta.sameVideo(meta.copy(rotation = 0)))
        assertFalse(meta.sameVideo(meta.copy(fps = 30)))
        assertFalse(meta.sameVideo(meta.copy(width = 1280, height = 720)))
        assertFalse(meta.sameVideo(meta.copy(bitrate = 1)))
        assertFalse(meta.sameVideo(meta.copy(front = false)))
    }
}

class PairingInfoTest {
    private val info = PairingInfo(
        ssid = "AndroidShare_1234",
        passphrase = "p&ss w=rd+%#ä",
        security = PairingInfo.WPA3,
        hosts = listOf("192.168.49.1", "10.0.0.7"),
        port = 40123,
        token = "0123456789abcdef",
    )

    @Test
    fun pairingSurvivesTheTrip() {
        assertEquals(info, PairingInfo.parse(info.toText()))
    }

    @Test
    fun theTextIsWhatEarlierVersionsWrote() {
        // As android.net.Uri built it: spaces as %20, never as "+".
        assertEquals(
            "refreeplay://pair?v=1&s=My%20Phone&p=a%2Bb&t=WPA2&h=192.168.1.2&port=5000&k=ab",
            PairingInfo("My Phone", "a+b", PairingInfo.WPA2, listOf("192.168.1.2"), 5000, "ab").toText(),
        )
    }

    @Test
    fun otherQrCodesAreNotPairings() {
        assertNull(PairingInfo.parse("https://example.org/?s=x&port=1&k=y"))
        assertNull(PairingInfo.parse("refreeplay://other?s=x&port=1&k=y"))
        assertNull(PairingInfo.parse("WIFI:S:name;T:WPA;P:secret;;"))
        assertNull(PairingInfo.parse(""))
    }

    @Test
    fun incompletePairingsAreRefused() {
        assertNotNull(PairingInfo.parse("refreeplay://pair?s=x&port=1&k=y"))
        assertNull(PairingInfo.parse("refreeplay://pair?port=1&k=y"))
        assertNull(PairingInfo.parse("refreeplay://pair?s=x&k=y"))
        assertNull(PairingInfo.parse("refreeplay://pair?s=x&port=1"))
        assertNull(PairingInfo.parse("refreeplay://pair?s=x&port=0&k=y"))
        assertNull(PairingInfo.parse("refreeplay://pair?s=x&port=65536&k=y"))
        assertNull(PairingInfo.parse("refreeplay://pair?s=x&port=abc&k=y"))
    }

    @Test
    fun whatIsLeftOutGetsADefault() {
        val p = PairingInfo.parse("refreeplay://pair?s=x&port=1&k=y")!!
        assertEquals("", p.passphrase)
        assertEquals(PairingInfo.WPA2, p.security)
        assertEquals(emptyList<String>(), p.hosts)
    }

    @Test
    fun onlyPlainAddressesAreKept() {
        val p = PairingInfo.parse("refreeplay://pair?s=x&port=1&k=y&h=192.168.1.5,evil.example.org,fe80::1,10.0.0.1")!!
        assertEquals(listOf("192.168.1.5", "10.0.0.1"), p.hosts)
    }
}

class CameraRemoteTest {
    private val choice = CameraRemote.Choice("0:2", 1920, 1080, 60, 2)

    @Test
    fun aChoiceSurvivesTheTrip() {
        assertEquals(choice, CameraRemote.parseChoice(CameraRemote.choiceText(choice)))
    }

    @Test
    fun capabilitiesAreRead() {
        val json = """{"cameras":[{"key":"0","label":"Back camera 0","modes":[
            {"w":1920,"h":1080,"fps":[{"fps":60,"label":"60 fps"},{"fps":30,"label":"30 fps"}]},
            {"w":1280,"h":720,"fps":[{"fps":30,"label":"30 fps"}]}]}],
            "current":${CameraRemote.choiceText(choice)}}"""
        val caps = CameraRemote.parseCapabilities(json)!!
        assertEquals(choice, caps.current)
        val cam = caps.cameras.single()
        assertEquals("0", cam.key)
        assertEquals("Back camera 0", cam.label)
        assertEquals(listOf(1920 to 1080, 1280 to 720), cam.modes.map { it.width to it.height })
        assertEquals(listOf(60, 30), cam.modes[0].fps.map { it.fps })
        assertEquals("30 fps", cam.modes[1].fps.single().label)
    }

    @Test
    fun brokenTextIsRefused() {
        assertNull(CameraRemote.parseChoice("not json"))
        assertNull(CameraRemote.parseChoice("""{"camera":"0","w":1920}"""))
        assertNull(CameraRemote.parseCapabilities("""{"cameras":[]}"""))
        assertNull(CameraRemote.parseCapabilities(""))
    }
}

class AvcTest {
    /** Two NAL units, the first behind a 4-byte start code, the second behind a 3-byte one. */
    private val annexB = byteArrayOf(0, 0, 0, 1, 0x67, 1, 2, 0, 0, 1, 0x68, 3)

    @Test
    fun startCodesBecomeLengths() {
        assertEquals(4 + 3 + 4 + 2, Avc.avccSize(annexB, annexB.size))
        val out = ByteArray(Avc.avccSize(annexB, annexB.size))
        Avc.toAvcc(annexB, annexB.size, out)
        assertArrayEquals(byteArrayOf(0, 0, 0, 3, 0x67, 1, 2, 0, 0, 0, 2, 0x68, 3), out)
    }

    @Test
    fun dataWithoutAStartCodeIsOneUnit() {
        val raw = byteArrayOf(0x65, 9, 9)
        assertEquals(4 + 3, Avc.avccSize(raw, raw.size))
    }

    @Test
    fun onlyTheGivenSizeIsLookedAt() {
        assertEquals(4 + 3, Avc.avccSize(annexB, 7))
    }

    @Test
    fun theFirstUnitOfTheCodecDataIsFound() {
        assertArrayEquals(byteArrayOf(0x67, 1, 2), Avc.firstNal(ByteBuffer.wrap(annexB)))
    }
}

class BufferSizingTest {
    @Test
    fun theBufferCoversTheReplayAndTheDelay() {
        assertEquals(20f, BufferSizing.bufferSeconds(20f, 0f))
        assertEquals(20f, BufferSizing.bufferSeconds(20f, 5f))
        assertEquals(20f + BufferSizing.DELAY_MARGIN_S, BufferSizing.bufferSeconds(20f, 20f))
    }

    @Test
    fun memoryGrowsWithLengthAndBitrate() {
        // 8 Mbit/s are 1 MB a second: 100 s with 20 % headroom and 3 s more.
        assertEquals(123_000_000L, BufferSizing.bytesFor(8_000_000, 100f))
        assertEquals(2 * 123_000_000L, BufferSizing.bytesFor(16_000_000, 100f))
        // Never less than 16 MB.
        assertEquals(16L shl 20, BufferSizing.bytesFor(2_000_000, 1f))
    }

    @Test
    fun theLongestBufferIsTheReverseOfTheMemoryNeeded() {
        for (bitrate in listOf(4_000_000, 12_000_000, 60_000_000)) {
            for (seconds in listOf(30f, 120f, 600f)) {
                val fitting = BufferSizing.secondsFitting(BufferSizing.bytesFor(bitrate, seconds), bitrate)
                assertEquals(seconds, fitting, 0.01f)
            }
        }
        assertEquals(0f, BufferSizing.secondsFitting(1000, 60_000_000))
    }

    @Test
    fun theBitrateFollowsSizeRateAndQuality() {
        val standard = estimateBitrate(1920, 1080, 30, 0)
        val high = estimateBitrate(1920, 1080, 30, 1)
        val maximum = estimateBitrate(1920, 1080, 30, 2)
        assertTrue(standard < high && high < maximum)
        assertEquals(1920 * 1080 * 30 * 0.2, high.toDouble(), 1.0)
        // Twice the frame rate needs more, but less than twice.
        val at60 = estimateBitrate(1920, 1080, 60, 1)
        assertTrue(at60 > high && at60 < 2 * high)
        // Kept between 2 and 60 Mbit/s.
        assertEquals(2_000_000, estimateBitrate(320, 240, 30, 0))
        assertEquals(60_000_000, estimateBitrate(3840, 2160, 60, 2))
    }
}
