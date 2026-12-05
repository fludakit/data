package io.github.fludakit.data.processor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;

import static io.github.fludakit.data.processor.ProcessorHarness.bodyOf;
import static io.github.fludakit.data.processor.ProcessorHarness.compile;
import static io.github.fludakit.data.processor.ProcessorHarness.sqlFlat;
import static io.github.fludakit.data.processor.ProcessorHarness.writeLinesFixture;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Characterization pins for the generated CURSOR-mode paged finders: the seek SQL constant the
 * emitter registers, and the statement shape the generated body builds from it.
 *
 * <p>These predate the #16 refactor — {@code emitCursorPagedFinder} assembles the seek statement
 * inline, including post-hoc {@code String.replace} surgery on the already-rendered seek predicate
 * for to-many sorts — so the strings below are the BEHAVIOUR we must not change while we move the
 * assembly into core-owned rendering ({@code SqlBuilder#pagedSeekStatement}).
 */
class CursorSeekEmissionTest {

    @TempDir
    Path workspace;

    @Test
    void cursorFinderOverLocalSortSeeksOverTheRenderedShell() throws Exception {
        Path sourceDir = Files.createDirectories(workspace.resolve("src/curs"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-curs"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-curs"));

        Files.writeString(sourceDir.resolve("Widget.java"), """
                package curs;
                import io.github.fludakit.data.annotation.Entity;
                import io.github.fludakit.data.annotation.Identity;
                @Entity
                public class Widget {
                    @Identity Long id;
                    String name;
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getName() { return name; }
                    public void setName(String name) { this.name = name; }
                }
                """);
        Files.writeString(sourceDir.resolve("Widgets.java"), """
                package curs;
                import jakarta.data.page.CursoredPage;
                import jakarta.data.page.PageRequest;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Find;
                import jakarta.data.repository.OrderBy;
                import jakarta.data.repository.Repository;
                @Repository
                public interface Widgets extends CrudRepository<Widget, Long> {
                    @Find
                    @OrderBy("name")
                    CursoredPage<Widget> findBy(PageRequest pageRequest);
                }
                """);

        compile(sourceDir, classesDir, generatedDir, "Widget.java", "Widgets.java");

        String impl = sqlFlat(generatedDir.resolve("curs/Widgets_.java"));
        assertTrue(impl.contains("CURSOR_FIND_BY_SQL = \"SELECT \"id\", \"name\" FROM \"widgets\" WHERE (:cursor0 IS NULL OR ((\"name\" > :cursor0))) ORDER BY \"name\" ASC\""),
                "the local-sort cursor seek must splice keyset seek + declared order over the shell:"
                        + System.lineSeparator() + impl);
        assertTrue(impl.contains("COUNT_CURSOR_FIND_BY_SQL = \"SELECT COUNT(*) FROM \"widgets\"\""),
                "the cursor finder must register the total count constant:"
                        + System.lineSeparator() + impl);
        assertTrue(impl.contains("String sql = CURSOR_FIND_BY_SQL + \" LIMIT :limit\";"),
                "the generated body must fetch one extra row through the seek constant:"
                        + System.lineSeparator() + impl);
        assertTrue(impl.contains(".param(\"cursor0\", pageRequest.cursor().map(c -> c.get(0)).orElse(null))"),
                "the generated body must bind the cursor key:"
                        + System.lineSeparator() + impl);
    }

    @Test
    void cursorFinderOverToManySortSeeksOverTheWrappedSubquery() throws Exception {
        Path sourceDir = Files.createDirectories(workspace.resolve("src/ordcurs"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-ordcurs"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-ordcurs"));

        Files.writeString(sourceDir.resolve("Line.java"), """
                package ordcurs;
                import io.github.fludakit.data.annotation.Entity;
                import io.github.fludakit.data.annotation.Identity;
                import io.github.fludakit.data.annotation.AggregateRoot;
                import io.github.fludakit.data.annotation.Association;
                import java.util.ArrayList;
                import java.util.List;
                @Entity
                public class Line {
                    @Identity Long id;
                    String product;
                    @Association Order order;
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getProduct() { return product; }
                    public void setProduct(String product) { this.product = product; }
                    public Order getOrder() { return order; }
                    public void setOrder(Order order) { this.order = order; }
                }
                """);
        Files.writeString(sourceDir.resolve("Order.java"), """
                package ordcurs;
                import io.github.fludakit.data.annotation.AggregateRoot;
                import io.github.fludakit.data.annotation.Identity;
                import java.util.ArrayList;
                import java.util.List;
                @AggregateRoot
                public class Order {
                    @Identity Long id;
                    String status;
                    List<Line> lines = new ArrayList<>();
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getStatus() { return status; }
                    public void setStatus(String status) { this.status = status; }
                    public List<Line> getLines() { return lines; }
                    public void setLines(List<Line> lines) { this.lines = lines; }
                }
                """);
        Files.writeString(sourceDir.resolve("Orders.java"), """
                package ordcurs;
                import jakarta.data.page.CursoredPage;
                import jakarta.data.page.PageRequest;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Find;
                import jakarta.data.repository.OrderBy;
                import jakarta.data.repository.Repository;
                @Repository
                public interface Orders extends CrudRepository<Order, Long> {
                    @Find
                    @OrderBy("lines.product")
                    CursoredPage<Order> findBy(PageRequest pageRequest);
                }
                """);

        compile(sourceDir, classesDir, generatedDir, "Line.java", "Order.java", "Orders.java");

        String impl = sqlFlat(generatedDir.resolve("ordcurs/Orders_.java"));
        assertTrue(impl.contains("CURSOR_FIND_BY_SQL = \"SELECT inner_.* FROM (SELECT \"orders\".\"id\", \"orders\".\"status\", MIN(\"lines_\".\"product\") AS \"agg_0\" FROM \"orders\" LEFT JOIN \"lines\" AS \"lines_\" ON \"orders\".\"id\" = \"lines_\".\"order_id\" GROUP BY \"orders\".\"id\", \"orders\".\"status\") AS inner_ WHERE (:cursor0 IS NULL OR ((inner_.\"agg_0\" > :cursor0) OR ((inner_.\"agg_0\" = :cursor0 OR (inner_.\"agg_0\" IS NULL AND :cursor0 IS NULL)) AND inner_.\"id\" > :cursor1))) ORDER BY inner_.\"agg_0\" ASC, inner_.\"id\" ASC\""),
                "the to-many cursor seek must wrap the aggregate subquery and seek on the inner alias:"
                        + System.lineSeparator() + impl);
        assertTrue(impl.contains(".param(\"cursor1\", pageRequest.cursor().map(c -> c.get(1)).orElse(null))"),
                "the two-key cursor must bind both keys:"
                        + System.lineSeparator() + impl);
        assertTrue(impl.contains("hydrateList(content);"),
                "a to-many cursor read must hydrate the joined collection:"
                        + System.lineSeparator() + impl);
    }

    @Test
    void cursorFinderOverToManySortWithACriterionFiltersInsideTheWrappedSubquery() throws Exception {
        // The criterion filters the orders inside the grouped shell, ahead of its GROUP BY, and the seek on the
        // aggregate alias opens the derived table's own WHERE. The shell used to drop the criterion, and the seek
        // was joined with AND right after the derived-table alias, which no database parses.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/ordcrit"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-ordcrit"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-ordcrit"));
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
                @Repository
                public interface Orders extends CrudRepository<Order, Long> {
                    @Find
                    @OrderBy("lines.product")
                    CursoredPage<Order> byStatus(@By("status") String status, PageRequest pageRequest);
                }
                """);

        compile(sourceDir, classesDir, generatedDir, "Line.java", "Order.java", "LineRepository.java", "Orders.java");

        String impl = sqlFlat(generatedDir.resolve("exa/Orders_.java"));
        assertTrue(impl.contains("CURSOR_BY_STATUS_SQL = \"SELECT inner_.* FROM (SELECT \"orders\".\"id\", \"orders\".\"status\", MIN(\"lines_\".\"product\") AS \"agg_0\" FROM \"orders\" LEFT JOIN \"lines\" AS \"lines_\" ON \"orders\".\"id\" = \"lines_\".\"order_id\" WHERE \"orders\".\"status\" = :status GROUP BY \"orders\".\"id\", \"orders\".\"status\") AS inner_ WHERE (:cursor0 IS NULL OR ((inner_.\"agg_0\" > :cursor0) OR ((inner_.\"agg_0\" = :cursor0 OR (inner_.\"agg_0\" IS NULL AND :cursor0 IS NULL)) AND inner_.\"id\" > :cursor1))) ORDER BY inner_.\"agg_0\" ASC, inner_.\"id\" ASC\""),
                "the criterion must filter inside the grouped shell and the seek must open the outer WHERE:"
                        + System.lineSeparator() + impl);
        assertTrue(impl.contains("COUNT_CURSOR_BY_STATUS_SQL = \"SELECT COUNT(*) FROM \"orders\""
                        + " WHERE \"status\" = :status\""),
                "the total must count the same criterion:"
                        + System.lineSeparator() + impl);
        assertTrue(impl.contains(".param(\"cursor1\", pageRequest.cursor().map(c -> c.get(1)).orElse(null))"
                        + " .param(\"status\", status)"),
                "the body must bind both cursor keys and the criterion:"
                        + System.lineSeparator() + impl);
    }

    @Test
    void cursorFinderGroupsOrCriteriaBeforeAndingTheSeek() throws Exception {
        // AND binds tighter than OR: the seek used to be appended as "a OR b AND (seek)", so it narrowed the last
        // disjunct only and from page two on every row matching the first came back again. The OR-joined criteria
        // are grouped as one conjunct ahead of the seek; the total, which ANDs nothing onto them, and an AND-only
        // finder keep the statements they had.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/orcurs"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-orcurs"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-orcurs"));

        Files.writeString(sourceDir.resolve("Widget.java"), """
                package orcurs;
                import io.github.fludakit.data.annotation.Entity;
                import io.github.fludakit.data.annotation.Identity;
                @Entity
                public class Widget {
                    @Identity Long id;
                    String name;
                    String tag;
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getName() { return name; }
                    public void setName(String name) { this.name = name; }
                    public String getTag() { return tag; }
                    public void setTag(String tag) { this.tag = tag; }
                }
                """);
        Files.writeString(sourceDir.resolve("Widgets.java"), """
                package orcurs;
                import jakarta.data.page.CursoredPage;
                import jakarta.data.page.PageRequest;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                @Repository
                public interface Widgets extends CrudRepository<Widget, Long> {
                    CursoredPage<Widget> findByNameOrTagOrderByIdAsc(String name, String tag, PageRequest pageRequest);
                    CursoredPage<Widget> findByNameAndTagOrderByIdAsc(String name, String tag, PageRequest pageRequest);
                }
                """);

        compile(sourceDir, classesDir, generatedDir, "Widget.java", "Widgets.java");

        String impl = sqlFlat(generatedDir.resolve("orcurs/Widgets_.java"));
        String select = "SELECT \"id\", \"name\", \"tag\" FROM \"widgets\" WHERE ";
        String seek = " AND (:cursor0 IS NULL OR ((\"id\" > :cursor0))) ORDER BY \"id\" ASC\"";
        assertTrue(impl.contains("CURSOR_FIND_BY_NAME_OR_TAG_ORDER_BY_ID_ASC_SQL = \"" + select
                        + "(\"name\" = :name OR \"tag\" = :tag)" + seek),
                "the seek must narrow the whole Or, not its last condition:" + System.lineSeparator() + impl);
        assertTrue(impl.contains("COUNT_CURSOR_FIND_BY_NAME_OR_TAG_ORDER_BY_ID_ASC_SQL = \"SELECT COUNT(*)"
                        + " FROM \"widgets\" WHERE \"name\" = :name OR \"tag\" = :tag\""),
                "the total ANDs nothing onto the Or, so it stays ungrouped:" + System.lineSeparator() + impl);
        assertTrue(impl.contains("CURSOR_FIND_BY_NAME_AND_TAG_ORDER_BY_ID_ASC_SQL = \"" + select
                        + "\"name\" = :name AND \"tag\" = :tag" + seek),
                "an And finder keeps its ungrouped statement:" + System.lineSeparator() + impl);
        assertTrue(bodyOf(impl, "public CursoredPage<Widget> findByNameOrTagOrderByIdAsc(String name, String tag,")
                        .contains(".param(\"cursor0\", pageRequest.cursor().map(c -> c.get(0)).orElse(null))"
                                + " .param(\"name\", name) .param(\"tag\", tag)"),
                "the body must bind the cursor key and both criteria:" + System.lineSeparator() + impl);
    }

    @Test
    void cursorFinderOverTwoToManySortsComputesBothInsideTheWrappedSubquery() throws Exception {
        // Sorted by the tags element collection and then by the hydrated lines: both are aggregate columns of the
        // grouped shell, the tags as a subquery correlated with the grouped order, so the derived table's seek and
        // ORDER BY name inner_ aliases only. The tags subquery used to be spliced into the outer seek and ORDER BY,
        // where only inner_ is in scope and "orders"."id" does not resolve. The cursor reads the same MAX/MIN.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/twomany"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-twomany"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-twomany"));

        Files.writeString(sourceDir.resolve("Line.java"), """
                package twomany;
                import io.github.fludakit.data.annotation.Entity;
                import io.github.fludakit.data.annotation.Identity;
                @Entity
                public class Line {
                    @Identity Long id;
                    String product;
                    Order order;
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getProduct() { return product; }
                    public void setProduct(String product) { this.product = product; }
                    public Order getOrder() { return order; }
                    public void setOrder(Order order) { this.order = order; }
                }
                """);
        Files.writeString(sourceDir.resolve("LineRepository.java"), """
                package twomany;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                @Repository
                public interface LineRepository extends CrudRepository<Line, Long> { }
                """);
        Files.writeString(sourceDir.resolve("Tag.java"), """
                package twomany;
                import io.github.fludakit.data.annotation.ValueObject;
                @ValueObject
                public class Tag {
                    String label;
                    public String getLabel() { return label; }
                    public void setLabel(String label) { this.label = label; }
                }
                """);
        Files.writeString(sourceDir.resolve("Order.java"), """
                package twomany;
                import io.github.fludakit.data.annotation.AggregateRoot;
                import io.github.fludakit.data.annotation.Identity;
                import java.util.ArrayList;
                import java.util.List;
                @AggregateRoot
                public class Order {
                    @Identity Long id;
                    String status;
                    List<Line> lines = new ArrayList<>();
                    List<Tag> tags = new ArrayList<>();
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getStatus() { return status; }
                    public void setStatus(String status) { this.status = status; }
                    public List<Line> getLines() { return lines; }
                    public void setLines(List<Line> lines) { this.lines = lines; }
                    public List<Tag> getTags() { return tags; }
                    public void setTags(List<Tag> tags) { this.tags = tags; }
                }
                """);
        Files.writeString(sourceDir.resolve("Orders.java"), """
                package twomany;
                import jakarta.data.page.CursoredPage;
                import jakarta.data.page.PageRequest;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Find;
                import jakarta.data.repository.OrderBy;
                import jakarta.data.repository.Repository;
                @Repository
                public interface Orders extends CrudRepository<Order, Long> {
                    @Find
                    @OrderBy("tags.label DESC")
                    @OrderBy("lines.product")
                    CursoredPage<Order> byTagThenLine(PageRequest pageRequest);
                }
                """);

        compile(sourceDir, classesDir, generatedDir, "Line.java", "LineRepository.java", "Tag.java", "Order.java",
                "Orders.java");

        String impl = sqlFlat(generatedDir.resolve("twomany/Orders_.java"));
        String tags = "(SELECT MAX(\"tags\".\"label\") FROM \"tags\" WHERE \"tags\".\"order_id\" = \"orders\".\"id\")";
        String shell = "SELECT \"orders\".\"id\", \"orders\".\"status\", " + tags + " AS \"agg_0\","
                + " MIN(\"lines_\".\"product\") AS \"agg_1\" FROM \"orders\""
                + " LEFT JOIN \"lines\" AS \"lines_\" ON \"orders\".\"id\" = \"lines_\".\"order_id\""
                + " GROUP BY \"orders\".\"id\", \"orders\".\"status\"";
        assertTrue(impl.contains("CURSOR_BY_TAG_THEN_LINE_SQL = \"SELECT inner_.* FROM (" + shell + ") AS inner_"
                        + " WHERE (:cursor0 IS NULL OR ((inner_.\"agg_0\" < :cursor0)"
                        + " OR ((inner_.\"agg_0\" = :cursor0 OR (inner_.\"agg_0\" IS NULL AND :cursor0 IS NULL))"
                        + " AND inner_.\"agg_1\" > :cursor1)"
                        + " OR ((inner_.\"agg_0\" = :cursor0 OR (inner_.\"agg_0\" IS NULL AND :cursor0 IS NULL))"
                        + " AND (inner_.\"agg_1\" = :cursor1 OR (inner_.\"agg_1\" IS NULL AND :cursor1 IS NULL))"
                        + " AND inner_.\"id\" > :cursor2)))"
                        + " ORDER BY inner_.\"agg_0\" DESC, inner_.\"agg_1\" ASC, inner_.\"id\" ASC\""),
                "both to-many sorts must be aggregate columns of the grouped shell, seeked by alias:"
                        + System.lineSeparator() + impl);
        String body = bodyOf(impl, "public CursoredPage<Order> byTagThenLine(PageRequest pageRequest) {");
        assertTrue(body.contains(".param(\"cursor2\", pageRequest.cursor().map(c -> c.get(2)).orElse(null))"),
                "the three-key cursor must bind every key:" + System.lineSeparator() + body);
        assertTrue(body.contains("hydrateList(content);"),
                "the cursor values are read from the hydrated collections:" + System.lineSeparator() + body);
        assertTrue(body.contains("List<String> sortPaths = Arrays.asList(\"tags.label\", \"lines.product\", \"id\");"
                        + " List<Boolean> sortDirs = Arrays.asList(false, true, true);"),
                "the cursor keys must follow the sort order:" + System.lineSeparator() + body);
        assertTrue(body.contains("yield ((List<?>) v0).stream().map(tagsi -> ((twomany.Tag) tagsi).getLabel())"
                        + ".toList();"),
                "the tags key must be the raw per-row list that CursorKeys.edgeOf (not the generated code)"
                        + " reduces to the MAX for the descending sort:" + System.lineSeparator() + body);
    }

    @Test
    void cursorFinderOverCamelCaseToManySortsSeeksTheMappedColumns() throws Exception {
        // A to-many cursor key reads the column its property is mapped to, as every other sort does: productName is
        // product_name, cityName is city_name and stops.slot.startsAt is the flattened slot_starts_at, alone or
        // next to a second to-many sort. The key used to be the path text after the collection, so these finders
        // compared "productName", "cityName" and "slot_startsAt", which no child table has. The cursor values are
        // still read through the Java getters.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/camelcol"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-camelcol"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-camelcol"));

        Files.writeString(sourceDir.resolve("Line.java"), """
                package camelcol;
                import io.github.fludakit.data.annotation.Entity;
                import io.github.fludakit.data.annotation.Identity;
                @Entity
                public class Line {
                    @Identity Long id;
                    String productName;
                    Order order;
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getProductName() { return productName; }
                    public void setProductName(String productName) { this.productName = productName; }
                    public Order getOrder() { return order; }
                    public void setOrder(Order order) { this.order = order; }
                }
                """);
        Files.writeString(sourceDir.resolve("LineRepository.java"), """
                package camelcol;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                @Repository
                public interface LineRepository extends CrudRepository<Line, Long> { }
                """);
        Files.writeString(sourceDir.resolve("Slot.java"), """
                package camelcol;
                import io.github.fludakit.data.annotation.ValueObject;
                @ValueObject
                public class Slot {
                    String startsAt;
                    public String getStartsAt() { return startsAt; }
                    public void setStartsAt(String startsAt) { this.startsAt = startsAt; }
                }
                """);
        Files.writeString(sourceDir.resolve("Stop.java"), """
                package camelcol;
                import io.github.fludakit.data.annotation.ValueObject;
                @ValueObject
                public class Stop {
                    String cityName;
                    Slot slot;
                    public String getCityName() { return cityName; }
                    public void setCityName(String cityName) { this.cityName = cityName; }
                    public Slot getSlot() { return slot; }
                    public void setSlot(Slot slot) { this.slot = slot; }
                }
                """);
        Files.writeString(sourceDir.resolve("Order.java"), """
                package camelcol;
                import io.github.fludakit.data.annotation.AggregateRoot;
                import io.github.fludakit.data.annotation.Identity;
                import java.util.ArrayList;
                import java.util.List;
                @AggregateRoot
                public class Order {
                    @Identity Long id;
                    String status;
                    List<Line> lines = new ArrayList<>();
                    List<Stop> stops = new ArrayList<>();
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getStatus() { return status; }
                    public void setStatus(String status) { this.status = status; }
                    public List<Line> getLines() { return lines; }
                    public void setLines(List<Line> lines) { this.lines = lines; }
                    public List<Stop> getStops() { return stops; }
                    public void setStops(List<Stop> stops) { this.stops = stops; }
                }
                """);
        Files.writeString(sourceDir.resolve("Orders.java"), """
                package camelcol;
                import jakarta.data.page.CursoredPage;
                import jakarta.data.page.PageRequest;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Find;
                import jakarta.data.repository.OrderBy;
                import jakarta.data.repository.Repository;
                @Repository
                public interface Orders extends CrudRepository<Order, Long> {
                    @Find
                    @OrderBy("lines.productName")
                    CursoredPage<Order> byLineProduct(PageRequest pageRequest);
                    @Find
                    @OrderBy("stops.cityName DESC")
                    CursoredPage<Order> byStopCity(PageRequest pageRequest);
                    @Find
                    @OrderBy("stops.slot.startsAt")
                    @OrderBy("lines.productName DESC")
                    CursoredPage<Order> bySlotThenLine(PageRequest pageRequest);
                }
                """);

        compile(sourceDir, classesDir, generatedDir, "Line.java", "LineRepository.java", "Slot.java", "Stop.java",
                "Order.java", "Orders.java");

        String impl = sqlFlat(generatedDir.resolve("camelcol/Orders_.java"));
        String root = "SELECT \"orders\".\"id\", \"orders\".\"status\", ";
        String grouped = " FROM \"orders\" LEFT JOIN \"lines\" AS \"lines_\""
                + " ON \"orders\".\"id\" = \"lines_\".\"order_id\" GROUP BY \"orders\".\"id\", \"orders\".\"status\"";
        assertTrue(impl.contains("CURSOR_BY_LINE_PRODUCT_SQL = \"SELECT inner_.* FROM (" + root
                        + "MIN(\"lines_\".\"product_name\") AS \"agg_0\"" + grouped + ") AS inner_"
                        + " WHERE (:cursor0 IS NULL OR ((inner_.\"agg_0\" > :cursor0)"
                        + " OR ((inner_.\"agg_0\" = :cursor0 OR (inner_.\"agg_0\" IS NULL AND :cursor0 IS NULL))"
                        + " AND inner_.\"id\" > :cursor1)))"
                        + " ORDER BY inner_.\"agg_0\" ASC, inner_.\"id\" ASC\""),
                "the hydrated lines must be aggregated over product_name:" + System.lineSeparator() + impl);

        String city = "(SELECT MAX(\"stops\".\"city_name\") FROM \"stops\""
                + " WHERE \"stops\".\"order_id\" = \"orders\".\"id\")";
        assertTrue(impl.contains("CURSOR_BY_STOP_CITY_SQL = \"SELECT \"id\", \"status\" FROM \"orders\""
                        + " WHERE (:cursor0 IS NULL OR ((" + city + " < :cursor0)"
                        + " OR ((" + city + " = :cursor0 OR (" + city + " IS NULL AND :cursor0 IS NULL))"
                        + " AND \"orders\".\"id\" > :cursor1)))"
                        + " ORDER BY " + city + " DESC, \"orders\".\"id\" ASC\""),
                "the stops subquery must aggregate city_name:" + System.lineSeparator() + impl);

        String slot = "(SELECT MIN(\"stops\".\"slot_starts_at\") FROM \"stops\""
                + " WHERE \"stops\".\"order_id\" = \"orders\".\"id\")";
        assertTrue(impl.contains("CURSOR_BY_SLOT_THEN_LINE_SQL = \"SELECT inner_.* FROM (" + root + slot
                        + " AS \"agg_0\", MAX(\"lines_\".\"product_name\") AS \"agg_1\"" + grouped + ") AS inner_"
                        + " WHERE (:cursor0 IS NULL OR ((inner_.\"agg_0\" > :cursor0)"
                        + " OR ((inner_.\"agg_0\" = :cursor0 OR (inner_.\"agg_0\" IS NULL AND :cursor0 IS NULL))"
                        + " AND inner_.\"agg_1\" < :cursor1)"
                        + " OR ((inner_.\"agg_0\" = :cursor0 OR (inner_.\"agg_0\" IS NULL AND :cursor0 IS NULL))"
                        + " AND (inner_.\"agg_1\" = :cursor1 OR (inner_.\"agg_1\" IS NULL AND :cursor1 IS NULL))"
                        + " AND inner_.\"id\" > :cursor2)))"
                        + " ORDER BY inner_.\"agg_0\" ASC, inner_.\"agg_1\" DESC, inner_.\"id\" ASC\""),
                "the embedded leaf of the stops must be its flattened slot_starts_at column:"
                        + System.lineSeparator() + impl);
        String body = bodyOf(impl, "public CursoredPage<Order> bySlotThenLine(PageRequest pageRequest) {");
        assertTrue(body.contains("List<String> sortPaths = Arrays.asList(\"stops.slot.startsAt\","
                        + " \"lines.productName\", \"id\");"),
                "the cursor keys keep the declared property paths:" + System.lineSeparator() + body);
        assertTrue(body.contains("yield ((List<?>) v0).stream().map(stopsi -> ((camelcol.Stop) stopsi).getSlot()"
                        + ".getStartsAt()).toList();"),
                "the stops key must be read through the Java getters, as the raw list CursorKeys.edgeOf"
                        + " reduces:" + System.lineSeparator() + body);
        assertTrue(body.contains("yield ((List<?>) v0).stream().map(linesi -> ((camelcol.Line) linesi)"
                        + ".getProductName()).toList();"),
                "the lines key must be read through the Java getter, as the raw list CursorKeys.edgeOf"
                        + " reduces:" + System.lineSeparator() + body);
    }

    @Test
    void cursorFinderOverCamelCaseLocalAndEmbeddedSortsSeeksTheMappedColumns() throws Exception {
        // A local or embedded cursor key reads the column its property is mapped to, as every other sort does:
        // fullName is full_name and address.zipCode is the embedded leaf's flattened address_zip_code. The key
        // used to be the raw property path with dots flattened to underscores, so these finders compared
        // "fullName" and "address_zipCode", which the table has no column for.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/localcol"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-localcol"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-localcol"));

        Files.writeString(sourceDir.resolve("Address.java"), """
                package localcol;
                import io.github.fludakit.data.annotation.ValueObject;
                @ValueObject
                public class Address {
                    String zipCode;
                    public String getZipCode() { return zipCode; }
                    public void setZipCode(String zipCode) { this.zipCode = zipCode; }
                }
                """);
        Files.writeString(sourceDir.resolve("Widget.java"), """
                package localcol;
                import io.github.fludakit.data.annotation.Entity;
                import io.github.fludakit.data.annotation.Identity;
                @Entity
                public class Widget {
                    @Identity Long id;
                    String fullName;
                    Address address;
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getFullName() { return fullName; }
                    public void setFullName(String fullName) { this.fullName = fullName; }
                    public Address getAddress() { return address; }
                    public void setAddress(Address address) { this.address = address; }
                }
                """);
        Files.writeString(sourceDir.resolve("Widgets.java"), """
                package localcol;
                import jakarta.data.page.CursoredPage;
                import jakarta.data.page.PageRequest;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Find;
                import jakarta.data.repository.OrderBy;
                import jakarta.data.repository.Repository;
                @Repository
                public interface Widgets extends CrudRepository<Widget, Long> {
                    @Find
                    @OrderBy("fullName")
                    CursoredPage<Widget> byFullName(PageRequest pageRequest);
                    @Find
                    @OrderBy("address.zipCode")
                    CursoredPage<Widget> byZipCode(PageRequest pageRequest);
                }
                """);

        compile(sourceDir, classesDir, generatedDir, "Address.java", "Widget.java", "Widgets.java");

        String impl = sqlFlat(generatedDir.resolve("localcol/Widgets_.java"));
        String shell = "SELECT \"id\", \"full_name\", \"address_zip_code\" FROM \"widgets\"";
        assertTrue(impl.contains("CURSOR_BY_FULL_NAME_SQL = \"" + shell
                        + " WHERE (:cursor0 IS NULL OR ((\"full_name\" > :cursor0))) ORDER BY \"full_name\" ASC\""),
                "the local camelCase sort must seek the mapped full_name column, not the raw property path:"
                        + System.lineSeparator() + impl);
        assertTrue(impl.contains("CURSOR_BY_ZIP_CODE_SQL = \"" + shell
                        + " WHERE (:cursor0 IS NULL OR ((\"address_zip_code\" > :cursor0)))"
                        + " ORDER BY \"address_zip_code\" ASC\""),
                "the embedded camelCase leaf must seek its flattened address_zip_code column:"
                        + System.lineSeparator() + impl);
        assertTrue(impl.contains(".param(\"cursor0\", pageRequest.cursor().map(c -> c.get(0)).orElse(null))"),
                "the generated body must bind the single cursor key:" + System.lineSeparator() + impl);
    }

    @Test
    void cursorFinderOverElementCollectionOnlySortHydratesBeforeCursorExtraction() throws Exception {
        // Sorted ONLY on an element collection (no entity-collection sort in the same method): the SQL seeks a
        // correlated MIN subquery, same as any other to-many key without a LEFT JOIN projection, but the cursor key
        // is still read back from the Java collection below. Before the fix, nothing populated that collection (the
        // emitter only called hydrateList when an ENTITY collection drove the sort), so every row's "tags.label" key
        // read back an empty list and the key was always null — corrupting keyset paging (page two restarted
        // from the top, since ":cursor0 IS NULL" doubles as "first page").
        Path sourceDir = Files.createDirectories(workspace.resolve("src/elemonly"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-elemonly"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-elemonly"));

        Files.writeString(sourceDir.resolve("Tag.java"), """
                package elemonly;
                import io.github.fludakit.data.annotation.ValueObject;
                @ValueObject
                public class Tag {
                    String label;
                    public String getLabel() { return label; }
                    public void setLabel(String label) { this.label = label; }
                }
                """);
        Files.writeString(sourceDir.resolve("Order.java"), """
                package elemonly;
                import io.github.fludakit.data.annotation.AggregateRoot;
                import io.github.fludakit.data.annotation.Identity;
                import java.util.ArrayList;
                import java.util.List;
                @AggregateRoot
                public class Order {
                    @Identity Long id;
                    String status;
                    List<Tag> tags = new ArrayList<>();
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getStatus() { return status; }
                    public void setStatus(String status) { this.status = status; }
                    public List<Tag> getTags() { return tags; }
                    public void setTags(List<Tag> tags) { this.tags = tags; }
                }
                """);
        Files.writeString(sourceDir.resolve("Orders.java"), """
                package elemonly;
                import jakarta.data.page.CursoredPage;
                import jakarta.data.page.PageRequest;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Find;
                import jakarta.data.repository.OrderBy;
                import jakarta.data.repository.Repository;
                @Repository
                public interface Orders extends CrudRepository<Order, Long> {
                    @Find
                    @OrderBy("tags.label")
                    CursoredPage<Order> byTagLabel(PageRequest pageRequest);
                }
                """);

        compile(sourceDir, classesDir, generatedDir, "Tag.java", "Order.java", "Orders.java");

        String impl = sqlFlat(generatedDir.resolve("elemonly/Orders_.java"));
        String tagMin = "(SELECT MIN(\"tags\".\"label\") FROM \"tags\" WHERE \"tags\".\"order_id\" = \"orders\".\"id\")";
        assertTrue(impl.contains("CURSOR_BY_TAG_LABEL_SQL = \"SELECT \"id\", \"status\" FROM \"orders\""
                        + " WHERE (:cursor0 IS NULL OR ((" + tagMin + " > :cursor0)"
                        + " OR ((" + tagMin + " = :cursor0 OR (" + tagMin + " IS NULL AND :cursor0 IS NULL))"
                        + " AND \"orders\".\"id\" > :cursor1)))"
                        + " ORDER BY " + tagMin + " ASC, \"orders\".\"id\" ASC\""),
                "an element-collection-only sort still seeks a correlated subquery, unchanged by the fix:"
                        + System.lineSeparator() + impl);

        String body = bodyOf(impl, "public CursoredPage<Order> byTagLabel(PageRequest pageRequest) {");
        int hydrateCalls = body.split("hydrateList\\(content\\);", -1).length - 1;
        assertTrue(hydrateCalls == 1,
                "the fix must add exactly one hydrateList(content) call so tags.label reads real values, not zero:"
                        + System.lineSeparator() + body);
        assertTrue(body.indexOf("hydrateList(content);") < body.indexOf("List<String> sortPaths"),
                "the collection must be hydrated before the cursor keys are read back from it:"
                        + System.lineSeparator() + body);
        assertTrue(body.contains("yield ((List<?>) v0).stream().map(tagsi -> ((elemonly.Tag) tagsi).getLabel())"
                        + ".toList();"),
                "the tags key must still be read through the Java getter, now against a hydrated list,"
                        + " as the raw list CursorKeys.edgeOf reduces:" + System.lineSeparator() + body);
    }

    @Test
    void cursorFinderOverEntityCollectionSortKeepsExactlyOneHydrateListCall() throws Exception {
        // The broadened hydrateList trigger (any to-many sort, not only an EntityCollection one) must not double the
        // call an entity-collection-sorted finder already had.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/onehyd"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-onehyd"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-onehyd"));

        Files.writeString(sourceDir.resolve("Line.java"), """
                package onehyd;
                import io.github.fludakit.data.annotation.Entity;
                import io.github.fludakit.data.annotation.Identity;
                @Entity
                public class Line {
                    @Identity Long id;
                    String product;
                    Order order;
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getProduct() { return product; }
                    public void setProduct(String product) { this.product = product; }
                    public Order getOrder() { return order; }
                    public void setOrder(Order order) { this.order = order; }
                }
                """);
        Files.writeString(sourceDir.resolve("Order.java"), """
                package onehyd;
                import io.github.fludakit.data.annotation.AggregateRoot;
                import io.github.fludakit.data.annotation.Identity;
                import java.util.ArrayList;
                import java.util.List;
                @AggregateRoot
                public class Order {
                    @Identity Long id;
                    String status;
                    List<Line> lines = new ArrayList<>();
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getStatus() { return status; }
                    public void setStatus(String status) { this.status = status; }
                    public List<Line> getLines() { return lines; }
                    public void setLines(List<Line> lines) { this.lines = lines; }
                }
                """);
        Files.writeString(sourceDir.resolve("Orders.java"), """
                package onehyd;
                import jakarta.data.page.CursoredPage;
                import jakarta.data.page.PageRequest;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Find;
                import jakarta.data.repository.OrderBy;
                import jakarta.data.repository.Repository;
                @Repository
                public interface Orders extends CrudRepository<Order, Long> {
                    @Find
                    @OrderBy("lines.product")
                    CursoredPage<Order> findBy(PageRequest pageRequest);
                }
                """);

        compile(sourceDir, classesDir, generatedDir, "Line.java", "Order.java", "Orders.java");

        String impl = sqlFlat(generatedDir.resolve("onehyd/Orders_.java"));
        String body = bodyOf(impl, "public CursoredPage<Order> findBy(PageRequest pageRequest) {");
        int hydrateCalls = body.split("hydrateList\\(content\\);", -1).length - 1;
        assertTrue(hydrateCalls == 1,
                "an entity-collection sort already hydrated once and must still hydrate exactly once, not twice:"
                        + System.lineSeparator() + body);
    }

    @Test
    void cursorFinderOverfetchesByOneRowAndDerivesHasNextFromTheTrim() throws Exception {
        // hasNext() must come from an overfetched extra row, not from recomputing
        // "content.size() == pageRequest.size()" after the trim — that heuristic wrongly reports
        // hasNext() == true whenever the true last page happens to be exactly full. The generated body
        // requests size + 1, trims the extra row off before the cursor keys are read, and stores the
        // trim's own boolean rather than recomputing it from the (already trimmed) content.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/overfetch"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-overfetch"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-overfetch"));

        Files.writeString(sourceDir.resolve("Widget.java"), """
                package ovf;
                import io.github.fludakit.data.annotation.Entity;
                import io.github.fludakit.data.annotation.Identity;
                @Entity
                public class Widget {
                    @Identity Long id;
                    String name;
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getName() { return name; }
                    public void setName(String name) { this.name = name; }
                }
                """);
        Files.writeString(sourceDir.resolve("Widgets.java"), """
                package ovf;
                import jakarta.data.page.CursoredPage;
                import jakarta.data.page.PageRequest;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Find;
                import jakarta.data.repository.OrderBy;
                import jakarta.data.repository.Repository;
                @Repository
                public interface Widgets extends CrudRepository<Widget, Long> {
                    @Find
                    @OrderBy("name")
                    CursoredPage<Widget> findBy(PageRequest pageRequest);
                }
                """);

        compile(sourceDir, classesDir, generatedDir, "Widget.java", "Widgets.java");

        String impl = sqlFlat(generatedDir.resolve("ovf/Widgets_.java"));
        String body = bodyOf(impl, "public CursoredPage<Widget> findBy(PageRequest pageRequest) {");
        assertTrue(body.contains(".param(\"limit\", pageRequest.size() + 1)"),
                "the content query must fetch one extra row beyond the requested size:"
                        + System.lineSeparator() + body);
        assertTrue(body.contains("boolean hasNext = content.size() > pageRequest.size();"),
                "hasNext must come from comparing the overfetched row count to the requested size:"
                        + System.lineSeparator() + body);
        assertTrue(body.contains("if (hasNext) { content = content.subList(0, pageRequest.size()); }"),
                "the extra row must be trimmed off before the cursor keys are read:"
                        + System.lineSeparator() + body);
        assertTrue(body.indexOf("boolean hasNext") < body.indexOf("List<String> sortPaths"),
                "hasNext must be derived before the cursor keys are extracted from the (trimmed) content:"
                        + System.lineSeparator() + body);
        assertTrue(body.contains(
                        "return new SimpleCursoredPage<>(pageRequest, content, cursors, hasNext, total);"),
                "the stored hasNext, not a recomputed content.size() == pageRequest.size(), must reach the page:"
                        + System.lineSeparator() + body);
    }
}
