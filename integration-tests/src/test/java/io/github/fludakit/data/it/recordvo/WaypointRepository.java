package io.github.fludakit.data.it.recordvo;

import jakarta.data.repository.CrudRepository;
import jakarta.data.repository.Repository;

@Repository
public interface WaypointRepository extends CrudRepository<Waypoint, Long> {
}
