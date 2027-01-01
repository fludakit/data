package io.github.fludakit.data.it.recordvo;

import io.github.fludakit.data.it.DataSourceProducer;

import jakarta.inject.Inject;
import org.jboss.weld.junit5.auto.AddBeanClasses;
import org.jboss.weld.junit5.auto.AddPackages;
import org.jboss.weld.junit5.auto.EnableAutoWeld;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Round-trips a plain {@code record} embedded in an aggregate through the generated flattened
 * columns (issue #4), analogous to {@code profile.EmbeddedRoundTripTest} for a class-based VO. The
 * record has no setters and no no-arg constructor, so only a real read-into-locals-then-construct
 * row mapper and a real bare-accessor write path can make this round trip at all — a compile-clean
 * getter chain is not enough to prove the generated SHAPE is the one the design calls for.
 */
@EnableAutoWeld
@AddPackages(Waypoint.class)
@AddBeanClasses({DataSourceProducer.class,
                 io.github.fludakit.jdbc.cdi.JdbcClientProducer.class,
                 io.github.fludakit.jdbc.cdi.ConverterRegistryProducer.class})
class RecordValueObjectRoundTripTest {

    @Inject WaypointRepository waypoints;

    @Test
    void embeddedRecordRoundTrips() {
        Waypoint w = new Waypoint();
        w.setName("Basecamp");
        w.setCoordinates(new GeoCoordinates(39.8, -83.9));

        Waypoint saved = waypoints.save(w);
        Waypoint found = waypoints.findById(saved.getId()).orElseThrow();
        assertThat(found.getName()).isEqualTo("Basecamp");
        assertThat(found.getCoordinates().lat()).isEqualTo(39.8);
        assertThat(found.getCoordinates().lng()).isEqualTo(-83.9);
    }

    @Test
    void nullEmbeddedRecordStaysNull() {
        Waypoint w = new Waypoint();
        w.setName("Unplotted");

        Waypoint saved = waypoints.save(w);
        Waypoint found = waypoints.findById(saved.getId()).orElseThrow();
        assertThat(found.getCoordinates()).isNull();
    }

    @Test
    void embeddedRecordUpdatesOnSave() {
        Waypoint w = new Waypoint();
        w.setName("Basecamp");
        w.setCoordinates(new GeoCoordinates(39.8, -83.9));
        Waypoint saved = waypoints.save(w);

        saved.setCoordinates(new GeoCoordinates(40.1, -82.5));
        waypoints.save(saved);

        Waypoint updated = waypoints.findById(saved.getId()).orElseThrow();
        assertThat(updated.getCoordinates().lat()).isEqualTo(40.1);
        assertThat(updated.getCoordinates().lng()).isEqualTo(-82.5);
    }
}
