package app.aemu.core

import org.junit.Assert.*
import org.junit.Test

class GpsGeoTest {
    private fun assertPair(lat: Double, lon: Double, p: Pair<Double, Double>?) {
        assertNotNull(p)
        assertEquals(lat, p!!.first, 1e-4)
        assertEquals(lon, p.second, 1e-4)
    }

    @Test fun parsesDecimalPairs() {
        assertPair(37.4220, -122.0841, GpsGeo.parse("37.4220, -122.0841"))
        assertPair(37.4220, -122.0841, GpsGeo.parse("37.4220 -122.0841"))
        assertPair(-33.8688, 151.2093, GpsGeo.parse("(-33.8688; 151.2093)"))
        assertPair(51.5, -0.12, GpsGeo.parse("  51.5°, -0.12°  "))
    }

    @Test fun parsesDegreesMinutesSecondsAndHemispheres() {
        assertPair(37.422, -122.0841, GpsGeo.parse("37°25'19.2\"N 122°05'02.76\"W"))
        assertPair(-33.8688, 151.2093, GpsGeo.parse("33.8688 S, 151.2093 E"))
        assertPair(37.4220, -122.0841, GpsGeo.parse("N 37 25.32 W 122 5.046"))
    }

    @Test fun parsesLinks() {
        assertPair(37.42, -122.08, GpsGeo.parse("geo:37.42,-122.08"))
        assertPair(48.8584, 2.2945, GpsGeo.parse("https://www.google.com/maps/place/Eiffel/@48.8584,2.2945,17z/data=x"))
        assertPair(40.7484, -73.9857, GpsGeo.parse("https://www.google.com/maps?q=40.7484%2C-73.9857"))
        assertPair(51.5, -0.12, GpsGeo.parse("https://www.openstreetmap.org/#map=15/51.5/-0.12"))
        assertPair(35.6, 139.7, GpsGeo.parse("https://www.openstreetmap.org/?mlat=35.6&mlon=139.7#map=12/35.6/139.7"))
    }

    @Test fun rejectsWhatIsNotACoordinate() {
        assertNull(GpsGeo.parse(""))
        assertNull(GpsGeo.parse("hello"))
        assertNull(GpsGeo.parse("91, 10"))
        assertNull(GpsGeo.parse("10, 181"))
        assertNull(GpsGeo.parse("37 25 99 N 122 W"))
        assertNull(GpsGeo.parse("https://example.com/page"))
        assertNull(GpsGeo.parse("12"))
    }

    @Test fun formatsDegreesMinutesSeconds() {
        assertEquals("37°25'19.20\"N 122°05'02.76\"W", GpsGeo.dms(37.422, -122.0841))
        assertEquals("0°00'00.00\"N 0°00'00.00\"E", GpsGeo.dms(0.0, 0.0))
        assertEquals("33°52'07.68\"S 151°12'33.48\"E", GpsGeo.dms(-33.8688, 151.2093))
    }

    @Test fun longitudeWrapsIntoRange() {
        assertEquals(-170.0, GpsGeo.normalizeLon(190.0), 1e-9)
        assertEquals(170.0, GpsGeo.normalizeLon(-190.0), 1e-9)
        assertEquals(180.0, GpsGeo.normalizeLon(180.0), 1e-9)
        assertEquals(0.0, GpsGeo.normalizeLon(720.0), 1e-9)
    }

    @Test fun destinationAndDistanceAgree() {
        val (la, lo) = GpsGeo.destination(10.0, 20.0, 90.0, 1000.0)
        assertEquals(1000.0, GpsGeo.distance(10.0, 20.0, la, lo), 0.01)
        assertEquals(90.0, GpsGeo.bearing(10.0, 20.0, la, lo), 0.01)
        val (nla, _) = GpsGeo.destination(0.0, 0.0, 0.0, 111_195.0)
        assertEquals(1.0, nla, 0.001)                          // one degree of latitude is about 111.2 km
        val (_, wlo) = GpsGeo.destination(0.0, 179.9999, 90.0, 100.0)
        assertTrue("crosses the antimeridian", wlo < 0)
    }

    @Test fun movementAtWalkingPaceCoversTheDistance() {
        var lat = 37.0; var lon = -122.0
        repeat(60) { val p = GpsGeo.destination(lat, lon, 45.0, 1.4); lat = p.first; lon = p.second }
        assertEquals(84.0, GpsGeo.distance(37.0, -122.0, lat, lon), 0.1)
    }

    @Test fun mercatorRoundTrips() {
        for ((la, lo) in listOf(0.0 to 0.0, 37.42 to -122.08, -33.87 to 151.21, 84.0 to 179.0)) {
            assertEquals(la, GpsGeo.latOfY(GpsGeo.mercY(la)), 1e-9)
            assertEquals(lo, GpsGeo.lonOfX(GpsGeo.mercX(lo)), 1e-9)
        }
        assertEquals(0.5, GpsGeo.mercX(0.0), 1e-12)
        assertEquals(0.5, GpsGeo.mercY(0.0), 1e-12)
        assertEquals(0.0, GpsGeo.mercY(90.0), 1e-6)            // clamped to the Web Mercator edge
    }

    @Test fun fixStorageRoundTrips() {
        val f = GpsFix(37.4220123, -122.0841, 12.5, 7f)
        val back = GpsFix.decode(f.encode())!!
        assertEquals(f.lat, back.lat, 1e-7); assertEquals(f.lon, back.lon, 1e-7)
        assertEquals(12.5, back.alt, 1e-9); assertEquals(7f, back.accuracy, 0f)
        assertTrue(GpsFix.decode(GpsFix(1.0, 2.0).encode())!!.alt.isNaN())
        assertNull(GpsFix.decode(""))
        assertNull(GpsFix.decode("abc,def"))
        assertNull(GpsFix.decode("95,10"))
        assertEquals(GpsFix.DEFAULT.lat, GpsFix.decode(GpsFix.DEFAULT.encode())!!.lat, 1e-7)
    }

    @Test fun invalidFixesAreRejected() {
        assertFalse(GpsFix(91.0, 0.0).valid)
        assertFalse(GpsFix(0.0, 181.0).valid)
        assertFalse(GpsFix(Double.NaN, 0.0).valid)
        assertFalse(GpsFix(0.0, 0.0, accuracy = -1f).valid)
        assertTrue(GpsFix(-90.0, -180.0).valid)
    }

    @Test fun placesAreAllValid() {
        assertTrue(GpsPlaces.ALL.size > 20)
        for (p in GpsPlaces.ALL) assertTrue(p.name, GpsFix(p.lat, p.lon).valid)
    }
}
