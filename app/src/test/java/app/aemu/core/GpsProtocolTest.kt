package app.aemu.core

import java.io.ByteArrayInputStream
import org.junit.Assert.*
import org.junit.Test

class GpsProtocolTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test fun fixPayloadMatchesTheGuestsReferenceVector() {
        // the same bytes native/gnsshal/tests/hal_test.c feeds the guest's receiver (gnss_core.h reads them back as 1, 2, 3, 4, 5, 6)
        assertEquals("000000000000f03f00000000000000400000000000000840000080400000a0400000c040",
            hex(GpsProtocol.encodeFix(GpsFix(1.0, 2.0, 3.0, 4f, 5f, 6f))))
    }

    @Test fun fixRoundTrips() {
        val f = GpsFix(-33.8688, 151.2093, Double.NaN, 4.5f, 1.25f, 270f)
        val b = GpsProtocol.decodeFix(GpsProtocol.encodeFix(f))
        assertEquals(f.lat, b.lat, 0.0); assertEquals(f.lon, b.lon, 0.0)
        assertTrue(b.alt.isNaN()); assertEquals(4.5f, b.accuracy, 0f); assertEquals(1.25f, b.speed, 0f); assertEquals(270f, b.bearing, 0f)
    }

    @Test fun truncatedFixIsRejected() {
        try { GpsProtocol.decodeFix(ByteArray(10)); fail() } catch (_: BluetoothProtocol.FormatException) { }
    }

    @Test fun helloAndEventFramesUseTheBridgeFraming() {
        val hello = BluetoothProtocol.encode(BluetoothProtocol.Frame(GpsProtocol.OP_HELLO, 7,
            BtWriter().bytes(GpsProtocol.MAGIC).u8(GpsProtocol.VERSION).u8(33).build()))
        assertEquals("0b000000" + "01" + "07000000" + "47505331" + "01" + "21", hex(hello))
        val f = BluetoothProtocol.read(ByteArrayInputStream(hello))!!
        assertEquals(GpsProtocol.OP_HELLO, f.op); assertEquals(7, f.id)
        assertArrayEquals(GpsProtocol.MAGIC, f.payload.copyOfRange(0, 4))

        val ev = BluetoothProtocol.encode(BluetoothProtocol.Frame(GpsProtocol.EV_FIX, 0, GpsProtocol.encodeFix(GpsFix.DEFAULT)))
        assertEquals(4 + 5 + 36, ev.size)
        assertEquals(0x80, ev[4].toInt() and 255)
    }

    @Test fun statusPayloadParses() {
        val p = BtWriter().u8(GpsProtocol.ST_ERROR).string("refused: SecurityException").build()
        val r = BtReader(p)
        assertEquals(GpsProtocol.ST_ERROR, r.u8())
        assertEquals("refused: SecurityException", r.string())
    }
}
