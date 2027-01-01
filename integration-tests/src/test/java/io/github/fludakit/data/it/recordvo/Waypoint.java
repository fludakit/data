package io.github.fludakit.data.it.recordvo;

import io.github.fludakit.data.annotation.AggregateRoot;
import io.github.fludakit.data.annotation.Identity;

/**
 * An aggregate whose embedded property ({@code coordinates}) is a plain record rather than a
 * {@code @ValueObject}-annotated class (issue #4). The flattened columns are
 * {@code coordinates_lat} / {@code coordinates_lng}, exactly as they would be for a class-based VO
 * with the same field name and shape.
 */
@AggregateRoot
public class Waypoint {
    @Identity Long id;
    String name;
    GeoCoordinates coordinates;

    public Waypoint() {}

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public GeoCoordinates getCoordinates() { return coordinates; }
    public void setCoordinates(GeoCoordinates coordinates) { this.coordinates = coordinates; }
}
