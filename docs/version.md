# Optimistic Locking with @Version

`@Version` marks the field holding an entity's optimistic-locking version. The generated `UPDATE` both increments it and guards the statement with a `WHERE ... AND version = :version` predicate, so a save or update that no longer matches the row's current version affects zero rows and raises `jakarta.data.exceptions.OptimisticLockingFailureException` instead of silently overwriting it. A versioned entity's `save` always takes this checked update path, never a dialect's one-statement upsert — there is no opt-out.

Track progress and remaining scope in the [issue tracker](https://github.com/fludakit/data/issues).
