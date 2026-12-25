package com.tomato.common;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

/** A location. Latitude is limited to the range Redis GEO can index. */
public record Point(
        @JsonAlias("latitude") @NotNull @DecimalMin("-85") @DecimalMax("85") Double lat,
        @JsonAlias({"lon", "long", "longitude"}) @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {

    /** Great-circle (haversine) distance in metres. */
    public double metersTo(Point other) {
        double dLat = Math.toRadians(other.lat - lat);
        double dLng = Math.toRadians(other.lng - lng);
        double a = Math.pow(Math.sin(dLat / 2), 2)
                + Math.cos(Math.toRadians(lat)) * Math.cos(Math.toRadians(other.lat)) * Math.pow(Math.sin(dLng / 2), 2);
        return 2 * 6_371_000 * Math.asin(Math.sqrt(a));
    }
}
