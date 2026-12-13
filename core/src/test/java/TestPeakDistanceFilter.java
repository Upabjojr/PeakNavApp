import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.peaknav.geo.LatLong;
import com.peaknav.viewer.pois.PeakDistanceFilter;

import org.junit.jupiter.api.Test;

class TestPeakDistanceFilter {

    private static final LatLong KRAKOW = new LatLong(50.0647, 19.9450);
    private static final double RYSY_LATITUDE = 49.179;
    private static final double RYSY_LONGITUDE = 20.088;

    @Test
    void includesTatrasInTheKrakowExampleRange() {
        assertTrue(PeakDistanceFilter.includes(KRAKOW, RYSY_LATITUDE, RYSY_LONGITUDE,
                80_000, 120_000));
    }

    @Test
    void excludesPeaksOutsideEitherEndOfTheRange() {
        assertFalse(PeakDistanceFilter.includes(KRAKOW, RYSY_LATITUDE, RYSY_LONGITUDE,
                100_000, 120_000));
        assertFalse(PeakDistanceFilter.includes(KRAKOW, RYSY_LATITUDE, RYSY_LONGITUDE,
                80_000, 90_000));
    }

    @Test
    void includesBothDistanceBoundaries() {
        LatLong samePoint = new LatLong(KRAKOW.latitude, KRAKOW.longitude);
        assertTrue(PeakDistanceFilter.includes(KRAKOW, samePoint.latitude, samePoint.longitude,
                0, 0));
    }

    @Test
    void rejectsAnInvalidRange() {
        assertThrows(IllegalArgumentException.class,
                () -> PeakDistanceFilter.includes(KRAKOW, RYSY_LATITUDE, RYSY_LONGITUDE,
                        120_000, 80_000));
    }
}
