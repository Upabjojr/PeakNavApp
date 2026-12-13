package com.peaknav.viewer.pois;

import com.peaknav.geo.LatLong;

/** Distance range used to filter peak labels around the current observation location. */
public final class PeakDistanceFilter {

    public static final int MAX_DISTANCE_METERS = 500_000;
    public static final int DEFAULT_MIN_DISTANCE_METERS = 0;
    public static final int DEFAULT_MAX_DISTANCE_METERS = MAX_DISTANCE_METERS;

    private PeakDistanceFilter() {}

    public static boolean includes(LatLong observer, double peakLatitude, double peakLongitude,
                                   int minDistanceMeters, int maxDistanceMeters) {
        if (minDistanceMeters < 0 || maxDistanceMeters < minDistanceMeters
                || maxDistanceMeters > MAX_DISTANCE_METERS) {
            throw new IllegalArgumentException("Invalid peak distance range: "
                    + minDistanceMeters + "-" + maxDistanceMeters + " m");
        }
        LatLong peak = new LatLong(peakLatitude, peakLongitude);
        double distanceMeters = observer.sphericalDistance(peak);
        return distanceMeters >= minDistanceMeters && distanceMeters <= maxDistanceMeters;
    }
}
