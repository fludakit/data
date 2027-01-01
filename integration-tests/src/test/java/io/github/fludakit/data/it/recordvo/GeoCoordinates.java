package io.github.fludakit.data.it.recordvo;

/**
 * A plain Java {@code record} used as an embedded field without the {@code @ValueObject}
 * annotation (issue #4): a record counts as an implicit value object wherever a
 * {@code @ValueObject} is usable as an embedded field. Mirrors {@code profile.GeoPoint}, but as a
 * record instead of a class, so the round trip proves the record-backed row-mapper and write-path
 * shapes against a real database, not just against generated source text.
 */
public record GeoCoordinates(double lat, double lng) {
}
