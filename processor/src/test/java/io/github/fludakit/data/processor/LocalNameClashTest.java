package io.github.fludakit.data.processor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static io.github.fludakit.data.processor.ProcessorHarness.bodyOf;
import static io.github.fludakit.data.processor.ProcessorHarness.compile;
import static io.github.fludakit.data.processor.ProcessorHarness.compileWithDialect;
import static io.github.fludakit.data.processor.ProcessorHarness.sqlFlat;
import static io.github.fludakit.data.processor.ProcessorHarness.writeLinesFixture;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The names a generated method body declares itself (locals, loop variables, lambda and catch parameters) against
 * the parameters of the repository method it implements. Java lets none of them redeclare a parameter, so a
 * parameter of the same name made the generated source fail to compile; each such name now steps aside with a
 * {@code _} prefix, and a method without such a parameter keeps the body it had.
 */
class LocalNameClashTest {

    @TempDir
    Path workspace;

    @Test
    void offsetPagedFinderLocalsStepAsideForParametersOfTheSameName() throws Exception {
        // findByAge(int offset, ...) binds its criterion as :age, so the page keeps its :offset bind, but the body
        // declared "long offset" and redeclared the parameter. The Java locals no longer follow the bind names:
        // offset, content and total step aside for a parameter, and so do sql and sort, which the body declares to
        // apply an Order parameter; the SQL and its bind names stay as they were.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/offset-locals"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-offset-locals"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-offset-locals"));
        writeMemos(sourceDir, """
                package clash;
                import jakarta.data.Order;
                import jakarta.data.page.Page;
                import jakarta.data.page.PageRequest;
                import jakarta.data.repository.By;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Find;
                import jakarta.data.repository.Repository;
                @Repository
                public interface Memos extends CrudRepository<Memo, Long> {
                    Page<Memo> findByAge(int offset, PageRequest pageRequest);
                    Page<Memo> findByName(String content, PageRequest total);
                    @Find
                    Page<Memo> sorted(@By("name") String sql, PageRequest pageRequest, Order<Memo> sort);
                    Page<Memo> findByNameAndAge(String name, int age, PageRequest pageRequest);
                }
                """);

        compileWithDialect(sourceDir, classesDir, generatedDir, "h2", "Memo.java", "Memos.java");

        String impl = sqlFlat(generatedDir.resolve("clash/Memos_.java"));
        String byAge = "public Page<Memo> findByAge(int offset, PageRequest pageRequest) {";
        assertBody(impl, byAge, "long _offset = (pageRequest.page() - 1) * pageRequest.size();");
        assertBody(impl, byAge, ".sql(FIND_BY_AGE_SQL + \" LIMIT :limit OFFSET :offset\")"
                + " .param(\"limit\", pageRequest.size()) .param(\"offset\", _offset) .param(\"age\", offset)");
        String byName = "public Page<Memo> findByName(String content, PageRequest total) {";
        assertBody(impl, byName, "long offset = (total.page() - 1) * total.size(); List<Memo> _content;"
                + " boolean hasNext; if (total.requestTotal()) {"
                + " _content = jdbcClient .sql(FIND_BY_NAME_SQL");
        assertBody(impl, byName, "} else { _content = jdbcClient .sql(FIND_BY_NAME_SQL"
                + " + \" LIMIT :limit OFFSET :offset\") .param(\"limit\", total.size() + 1)");
        assertBody(impl, byName, "hasNext = _content.size() > total.size(); if (hasNext) {"
                + " _content = _content.subList(0, total.size()); } }");
        assertBody(impl, byName, "long _total = total.requestTotal() ? jdbcClient .sql(COUNT_FIND_BY_NAME_SQL)"
                + " .param(\"name\", content) .query(Long.class).single() : 0;"
                + " return new SimplePage<>(total, _content, hasNext, _total);");
        String sorted = "public Page<Memo> sorted(";
        assertBody(impl, sorted, "String _sql = SORTED_SQL; if (sort != null) {"
                + " java.util.List<String> orderClauses = new java.util.ArrayList<>();"
                + " for (jakarta.data.Sort<?> _sort : sort.sorts()) { String prop = _sort.property();");
        assertBody(impl, sorted, "(_sort.isAscending() ? \" ASC\" : \" DESC\")");
        assertBody(impl, sorted, "_sql += \" ORDER BY \" + String.join(\", \", orderClauses);");
        assertBody(impl, sorted, "List<Memo> content; boolean hasNext; if (pageRequest.requestTotal()) {"
                + " content = jdbcClient .sql(_sql + \" LIMIT :limit OFFSET :offset\")"
                + " .param(\"limit\", pageRequest.size())");
        assertBody(impl, sorted, "} else { content = jdbcClient .sql(_sql + \" LIMIT :limit OFFSET :offset\")"
                + " .param(\"limit\", pageRequest.size() + 1)");
        assertBody(impl, sorted, ".param(\"sql\", sql)");
        // Without a clash the body is unchanged
        assertBody(impl, "public Page<Memo> findAll(PageRequest pageRequest, Order<Memo> sortBy) {",
                "String sql = FIND_ALL_SQL; if (sortBy != null) {"
                        + " java.util.List<String> orderClauses = new java.util.ArrayList<>();"
                        + " for (jakarta.data.Sort<?> sort : sortBy.sorts()) { String prop = sort.property();"
                        + " String orderTerm = switch (prop) {");
        String byNameAndAge = "public Page<Memo> findByNameAndAge(String name, int age, PageRequest pageRequest) {";
        assertBody(impl, byNameAndAge, "long offset = (pageRequest.page() - 1) * pageRequest.size();"
                + " List<Memo> content; boolean hasNext; if (pageRequest.requestTotal()) {"
                + " content = jdbcClient .sql(FIND_BY_NAME_AND_AGE_SQL + \" LIMIT :limit OFFSET :offset\")"
                + " .param(\"limit\", pageRequest.size()) .param(\"offset\", offset) .param(\"name\", name)"
                + " .param(\"age\", age)");
        assertBody(impl, byNameAndAge, "} else { content = jdbcClient"
                + " .sql(FIND_BY_NAME_AND_AGE_SQL + \" LIMIT :limit OFFSET :offset\")"
                + " .param(\"limit\", pageRequest.size() + 1) .param(\"offset\", offset) .param(\"name\", name)"
                + " .param(\"age\", age)");
        assertBody(impl, byNameAndAge, "hasNext = content.size() > pageRequest.size(); if (hasNext) {"
                + " content = content.subList(0, pageRequest.size()); } }");
        assertBody(impl, byNameAndAge, "long total = pageRequest.requestTotal() ? jdbcClient"
                + " .sql(COUNT_FIND_BY_NAME_AND_AGE_SQL) .param(\"name\", name) .param(\"age\", age)"
                + " .query(Long.class).single() : 0;"
                + " return new SimplePage<>(pageRequest, content, hasNext, total);"
                + " } catch (RuntimeException e) { throw DataExceptions.translate(e); }");
    }

    @Test
    void cursorPagedFinderLocalsStepAsideForParametersOfTheSameName() throws Exception {
        // A cursored page declares sql, content, cursors, sortPaths, sortDirs, access and row, and its lambdas
        // take c (the cursor) and path, entity (the value reader). Each clashed with a parameter of its name.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/cursor-locals"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-cursor-locals"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-cursor-locals"));
        writeMemos(sourceDir, """
                package clash;
                import jakarta.data.page.CursoredPage;
                import jakarta.data.page.PageRequest;
                import jakarta.data.repository.By;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Find;
                import jakarta.data.repository.OrderBy;
                import jakarta.data.repository.Repository;
                @Repository
                public interface Memos extends CrudRepository<Memo, Long> {
                    @Find
                    @OrderBy("name")
                    CursoredPage<Memo> after(@By("name") String c, PageRequest cursors);
                    @Find
                    @OrderBy("name")
                    CursoredPage<Memo> since(@By("age") int content, PageRequest entity);
                    @Find
                    @OrderBy("name")
                    CursoredPage<Memo> upTo(@By("age") int sql, PageRequest row);
                    @Find
                    @OrderBy("name")
                    CursoredPage<Memo> ordered(PageRequest pageRequest);
                }
                """);

        compileWithDialect(sourceDir, classesDir, generatedDir, "h2", "Memo.java", "Memos.java");

        String impl = sqlFlat(generatedDir.resolve("clash/Memos_.java"));
        String after = "public CursoredPage<Memo> after(";
        assertBody(impl, after, ".param(\"cursor0\", cursors.cursor().map(_c -> _c.get(0)).orElse(null))"
                + " .param(\"c\", c)");
        assertBody(impl, after, " _cursors = new ArrayList<>();");
        assertBody(impl, after, "_cursors.add(CursorKeys.forEntity(sortPaths, sortDirs, access, row));");
        assertBody(impl, after, ".param(\"limit\", cursors.size() + 1)");
        assertBody(impl, after, "boolean hasNext = content.size() > cursors.size(); if (hasNext) {"
                + " content = content.subList(0, cursors.size()); }");
        assertBody(impl, after, "return new SimpleCursoredPage<>(cursors, content, _cursors, hasNext, total);");
        String since = "public CursoredPage<Memo> since(";
        assertBody(impl, since, "var _content = jdbcClient .sql(sql) .param(\"limit\", entity.size() + 1)");
        assertBody(impl, since, "boolean hasNext = _content.size() > entity.size(); if (hasNext) {"
                + " _content = _content.subList(0, entity.size()); }");
        assertBody(impl, since, "ValueReader<Memo> access = (path, _entity) -> { return switch (path) {"
                + " case \"name\" -> _entity.getName();");
        assertBody(impl, since, "for (Memo row : _content) {");
        assertBody(impl, since, "return new SimpleCursoredPage<>(entity, _content, cursors, hasNext, total);");
        String upTo = "public CursoredPage<Memo> upTo(";
        assertBody(impl, upTo, "String _sql = CURSOR_UP_TO_SQL + \" LIMIT :limit\"; var content = jdbcClient"
                + " .sql(_sql) .param(\"limit\", row.size() + 1)");
        assertBody(impl, upTo, "boolean hasNext = content.size() > row.size(); if (hasNext) {"
                + " content = content.subList(0, row.size()); }");
        assertBody(impl, upTo, "for (Memo _row : content) {"
                + " cursors.add(CursorKeys.forEntity(sortPaths, sortDirs, access, _row));");
        // Without a clash the body is unchanged
        String ordered = "public CursoredPage<Memo> ordered(PageRequest pageRequest) {";
        assertBody(impl, ordered, "String sql = CURSOR_ORDERED_SQL + \" LIMIT :limit\"; var content = jdbcClient"
                + " .sql(sql) .param(\"limit\", pageRequest.size() + 1)"
                + " .param(\"cursor0\", pageRequest.cursor().map(c -> c.get(0)).orElse(null))");
        assertBody(impl, ordered, "boolean hasNext = content.size() > pageRequest.size(); if (hasNext) {"
                + " content = content.subList(0, pageRequest.size()); }");
        assertBody(impl, ordered, " cursors = new ArrayList<>(); List<String> sortPaths = Arrays.asList(\"name\");"
                + " List<Boolean> sortDirs = Arrays.asList(true); ValueReader<Memo> access = (path, entity) -> {"
                + " return switch (path) { case \"name\" -> entity.getName();"
                + " default -> throw new IllegalArgumentException(\"Unknown path: \" + path); };");
        assertBody(impl, ordered, "for (Memo row : content) {"
                + " cursors.add(CursorKeys.forEntity(sortPaths, sortDirs, access, row));");
        assertBody(impl, ordered, "long total = pageRequest.requestTotal() ? jdbcClient.sql(COUNT_CURSOR_ORDERED_SQL)"
                + ".query(Long.class).single() : 0;"
                + " return new SimpleCursoredPage<>(pageRequest, content, cursors, hasNext, total);"
                + " } catch (RuntimeException e) { throw DataExceptions.translate(e); }");
    }

    @Test
    void hydratedFinderAndToManyCursorLocalsStepAsideForParametersOfTheSameName() throws Exception {
        // A finder over an aggregate keeps its rows in result to hydrate them; a cursor over a to-many sort reads
        // each key through v0, values and an item lambda named after the collection (linesi).
        Path sourceDir = Files.createDirectories(workspace.resolve("src/hydrated-locals"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-hydrated-locals"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-hydrated-locals"));
        writeLinesFixture(sourceDir);
        Files.writeString(sourceDir.resolve("Orders.java"), """
                package exa;
                import jakarta.data.page.CursoredPage;
                import jakarta.data.page.PageRequest;
                import jakarta.data.repository.By;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Find;
                import jakarta.data.repository.OrderBy;
                import jakarta.data.repository.Repository;
                import java.util.List;
                @Repository
                public interface Orders extends CrudRepository<Order, Long> {
                    @Find
                    List<Order> byStatus(@By("status") String result);
                    @Find
                    @OrderBy("lines.product")
                    CursoredPage<Order> page(@By("status") String values, PageRequest v0);
                    @Find
                    @OrderBy("lines.product")
                    CursoredPage<Order> pageOf(@By("status") String linesi, PageRequest path);
                }
                """);

        compile(sourceDir, classesDir, generatedDir, "Line.java", "Order.java", "LineRepository.java", "Orders.java");

        String impl = sqlFlat(generatedDir.resolve("exa/Orders_.java"));
        String byStatus = "public List<Order> byStatus(";
        assertBody(impl, byStatus, "var _result = jdbcClient .sql(BY_STATUS_SQL) .param(\"result\", result)");
        assertBody(impl, byStatus, "hydrateList(_result); return _result;");
        String page = "public CursoredPage<Order> page(";
        assertBody(impl, page, ".param(\"limit\", v0.size() + 1) .param(\"cursor0\", v0.cursor().map(c -> c.get(0))");
        assertBody(impl, page, "boolean hasNext = content.size() > v0.size(); if (hasNext) {"
                + " content = content.subList(0, v0.size()); }");
        assertBody(impl, page, "var _v0 = entity.getLines(); if (_v0 instanceof List) {"
                + " yield ((List<?>) _v0).stream().map(linesi -> ((exa.Line) linesi).getProduct())"
                + ".toList(); } else { yield null; }");
        String pageOf = "public CursoredPage<Order> pageOf(";
        assertBody(impl, pageOf, "ValueReader<Order> access = (_path, entity) -> { return switch (_path) {");
        assertBody(impl, pageOf, ".map(_linesi -> ((exa.Line) _linesi).getProduct())");
        assertBody(impl, pageOf, "default -> throw new IllegalArgumentException(\"Unknown path: \" + _path);");
        assertBody(impl, pageOf, ".param(\"limit\", path.size() + 1)");
    }

    @Test
    void aParameterNamedJdbcClientOrEHidesNeitherTheFieldNorTheCatch() throws Exception {
        // A parameter named jdbcClient hid the field, so ".sql(...)" was called on the parameter; the body now
        // reaches the field through this. Every body catches RuntimeException e, which clashed with a parameter e.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/field-locals"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-field-locals"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-field-locals"));
        writeMemos(sourceDir, """
                package clash;
                import jakarta.data.repository.By;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Find;
                import jakarta.data.repository.Repository;
                import java.util.List;
                @Repository
                public interface Memos extends CrudRepository<Memo, Long> {
                    @Find
                    List<Memo> named(@By("name") String jdbcClient);
                    long countByName(String jdbcClient);
                    List<Memo> findByAgeGreaterThan(int e);
                    List<Memo> findByName(String name);
                }
                """);

        compile(sourceDir, classesDir, generatedDir, "Memo.java", "Memos.java");

        String impl = sqlFlat(generatedDir.resolve("clash/Memos_.java"));
        assertBody(impl, "public List<Memo> named(",
                "return this.jdbcClient .sql(NAMED_SQL) .param(\"jdbcClient\", jdbcClient)");
        assertBody(impl, "public long countByName(String jdbcClient) {",
                "return this.jdbcClient .sql(COUNT_BY_NAME_SQL) .param(\"name\", jdbcClient)");
        assertBody(impl, "public List<Memo> findByAgeGreaterThan(int e) {",
                "} catch (RuntimeException _e) { throw DataExceptions.translate(_e); }");
        // Without a clash the body is unchanged
        assertBody(impl, "public List<Memo> findByName(String name) {",
                "try { return jdbcClient .sql(FIND_BY_NAME_SQL) .param(\"name\", name) .query(new");
        assertBody(impl, "public List<Memo> findByName(String name) {",
                "} catch (RuntimeException e) { throw DataExceptions.translate(e); }");
    }

    @Test
    void writeLocalsStepAsideForAnEntityParameterOfTheSameName() throws Exception {
        // insert and save hold the generated key in keys; the batch forms collect into result while looping over
        // entity. An entity parameter of one of those names, or named jdbcClient or e, did not compile.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/write-locals"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-write-locals"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-write-locals"));
        writeMemos(sourceDir, """
                package clash;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Insert;
                import jakarta.data.repository.Repository;
                import jakarta.data.repository.Save;
                import jakarta.data.repository.Update;
                import java.util.List;
                @Repository
                public interface Memos extends CrudRepository<Memo, Long> {
                    @Insert Memo add(Memo keys);
                    @Save Memo keep(Memo e);
                    @Save Memo store(Memo jdbcClient);
                    @Insert List<Memo> addAll(List<Memo> result);
                    @Update List<Memo> reviseAll(List<Memo> entity);
                }
                """);

        compile(sourceDir, classesDir, generatedDir, "Memo.java", "Memos.java");

        String impl = sqlFlat(generatedDir.resolve("clash/Memos_.java"));
        String add = "public Memo add(Memo keys) {";
        assertBody(impl, add, "if (keys.getId() == null) { GeneratedKeyHolder _keys = new GeneratedKeyHolder();");
        assertBody(impl, add, ".param(\"name\", keys.getName()).param(\"age\", keys.getAge()).update(_keys);"
                + " if (_keys.getKey() != null) { keys.setId(((Number) _keys.getKey()).longValue()); }");
        String keep = "public Memo keep(Memo e) {";
        assertBody(impl, keep, "if (e.getId() == null) { GeneratedKeyHolder keys = new GeneratedKeyHolder();");
        assertBody(impl, keep, "} catch (RuntimeException _e) { throw DataExceptions.translate(_e); }");
        String store = "public Memo store(Memo jdbcClient) {";
        assertBody(impl, store, "if (jdbcClient.getId() == null) { GeneratedKeyHolder keys = new GeneratedKeyHolder();"
                + " this.jdbcClient.sql(");
        assertBody(impl, store, "} else { this.jdbcClient.sql(");
        assertBody(impl, "public List<Memo> addAll(List<Memo> result) {",
                "List _result = new ArrayList<Memo>(); for (Memo entity : result) { insert(entity);"
                        + " _result.add(entity); } return _result;");
        assertBody(impl, "public List<Memo> reviseAll(List<Memo> entity) {",
                "for (Memo _entity : entity) { update(_entity); result.add(_entity); } return result;");
        // Without a clash the body is unchanged
        String save = "S save(S entity) {";
        assertBody(impl, save, "if (entity.getId() == null) { GeneratedKeyHolder keys = new GeneratedKeyHolder();"
                + " jdbcClient.sql(");
        assertBody(impl, save, "} catch (RuntimeException e) { throw DataExceptions.translate(e); }");
        assertBody(impl, "List<S> saveAll(List<S> entities) {",
                "for (S entity : entities) { save(entity); result.add(entity); } return result;");
    }

    @Test
    void cascadeLocalsStepAsideForAnEntityParameterOfTheSameName() throws Exception {
        // The entity-collection sync loops over child_<collection> and deletes each orphanId; both clashed with an
        // aggregate parameter of that name.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/cascade-locals"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-cascade-locals"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-cascade-locals"));
        writeLinesFixture(sourceDir);
        Files.writeString(sourceDir.resolve("Orders.java"), """
                package exa;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                import jakarta.data.repository.Save;
                import jakarta.data.repository.Update;
                @Repository
                public interface Orders extends CrudRepository<Order, Long> {
                    @Save Order keep(Order child_lines);
                    @Update Order revise(Order orphanId);
                }
                """);

        compile(sourceDir, classesDir, generatedDir, "Line.java", "Order.java", "LineRepository.java", "Orders.java");

        String impl = sqlFlat(generatedDir.resolve("exa/Orders_.java"));
        assertBody(impl, "public Order keep(Order child_lines) {",
                "if (child_lines.getLines() != null) { for (var _child_lines : child_lines.getLines()) {"
                        + " if (_child_lines.getId() == null) {");
        assertBody(impl, "public Order revise(Order orphanId) {",
                "for (Long _orphanId : existingIds_lines) {");
        assertBody(impl, "public Order revise(Order orphanId) {",
                ".param(\"childId\", _orphanId).param(\"parentId\", orphanId.getId()).update();");
        // Without a clash the body is unchanged
        String save = "S save(S entity) {";
        assertBody(impl, save, "if (entity.getLines() != null) { for (var child_lines : entity.getLines()) {");
        assertBody(impl, save, "for (Long orphanId : existingIds_lines) {");
    }

    /** Asserts that the generated body of the method declared by {@code signature} contains {@code fragment}. */
    private static void assertBody(String impl, String signature, String fragment) {
        String body = bodyOf(impl, signature);
        assertTrue(body.contains(fragment),
                signature + " must contain `" + fragment + "`:" + System.lineSeparator() + body);
    }

    /** Writes {@code Memo} (id, name, age) and the given {@code Memos} into package {@code clash}. */
    private static void writeMemos(Path sourceDir, String memosSource) throws Exception {
        Files.writeString(sourceDir.resolve("Memo.java"), """
                package clash;
                import io.github.fludakit.data.annotation.Entity;
                import io.github.fludakit.data.annotation.Identity;
                @Entity
                public class Memo {
                    @Identity Long id;
                    String name;
                    int age;
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getName() { return name; }
                    public void setName(String name) { this.name = name; }
                    public int getAge() { return age; }
                    public void setAge(int age) { this.age = age; }
                }
                """);
        Files.writeString(sourceDir.resolve("Memos.java"), memosSource);
    }
}