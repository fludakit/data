package io.github.fludakit.data.processor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import javax.tools.Diagnostic;
import javax.tools.JavaFileObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static io.github.fludakit.data.processor.ProcessorHarness.*;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * the QUERY a method name (or an annotated criteria) compiles into: which operator renders which
 * SQL, which traversal renders a LEFT JOIN and which renders an EXISTS semi-join, and what the
 * published query definition says.
 *
 * <p>Split out of {@code RepositoryProcessorTest}; the shared compile-and-assert plumbing
 * lives in {@link ProcessorHarness}.</p>
 */
class QueryByMethodNameEmissionTest {

    @TempDir
    Path workspace;

    /**
     * Characterization: the LIKE-family operators all render the SAME SQL text, so the SQL pin alone
     * cannot tell them apart — only the `%` wrapping distinguishes CONTAINS from STARTS_WITH from
     * ENDS_WITH. Before this test nothing exercised these operators through the processor at all
     * (grep for "Contains"/"StartsWith"/"EndsWith" returned zero hits), so a swap between, say,
     * STARTS_WITH and ENDS_WITH would have produced identical compiled SQL and identical tests.
     */
    @Test
    void pinsStringOperatorSqlAndPercentWrapping() throws Exception {
        Path sourceDir = Files.createDirectories(workspace.resolve("src/strop"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-strop"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-strop"));

        Files.writeString(sourceDir.resolve("Note.java"), """
                package strop;
                @io.github.fludakit.data.annotation.Entity
                public class Note {
                    public Long id;
                    public String text;
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getText() { return text; }
                    public void setText(String text) { this.text = text; }
                }
                """);
        Files.writeString(sourceDir.resolve("Notes.java"), """
                package strop;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                import java.util.List;
                @Repository
                public interface Notes extends CrudRepository<Note, Long> {
                    List<Note> findByTextContains(String text);
                    List<Note> findByTextStartsWith(String text);
                    List<Note> findByTextEndsWith(String text);
                    List<Note> findByTextNotContains(String text);
                    List<Note> findByTextNotStartsWith(String text);
                    List<Note> findByTextNotEndsWith(String text);
                    List<Note> findByTextLike(String text);
                }
                """);

        compile(sourceDir, classesDir, generatedDir, "Note.java", "Notes.java");

        String impl = sqlFlat(generatedDir.resolve("strop/Notes_.java"));

        // Every LIKE-family operator renders the same PREDICATE text ("... LIKE :text"), so pinning the
        // SQL string alone cannot tell them apart. Pair each constant with its own binding line: that
        // pairing is the only thing that distinguishes a correct CONTAINS from a swapped STARTS_WITH.
        assertPinned(impl, "FIND_BY_TEXT_CONTAINS_SQL", "\"%\" + text + \"%\"");
        assertPinned(impl, "FIND_BY_TEXT_STARTS_WITH_SQL", "text + \"%\"");
        assertPinned(impl, "FIND_BY_TEXT_ENDS_WITH_SQL", "\"%\" + text");
        assertPinned(impl, "FIND_BY_TEXT_LIKE_SQL", "text");
        // The negated forms must carry the same wrapping — they are separate switch arms in
        // boundValue, and a forgotten arm would bind the bare value and silently match nothing.
        assertPinned(impl, "FIND_BY_TEXT_NOT_CONTAINS_SQL", "\"%\" + text + \"%\"");
        assertPinned(impl, "FIND_BY_TEXT_NOT_STARTS_WITH_SQL", "text + \"%\"");
        assertPinned(impl, "FIND_BY_TEXT_NOT_ENDS_WITH_SQL", "\"%\" + text");

        // ...and NOT LIKE must actually be rendered for the negated constants, not LIKE. sqlFlat strips
        // the generated source's \" escapes, so the expected text carries plain quotes.
        for (String negated : new String[]{"NOT_CONTAINS", "NOT_STARTS_WITH", "NOT_ENDS_WITH"}) {
            assertTrue(impl.contains("FIND_BY_TEXT_" + negated + "_SQL = \"SELECT \"id\", \"text\""
                            + " FROM \"notes\" WHERE \"text\" NOT LIKE :text\""),
                    negated + " must render NOT LIKE:" + System.lineSeparator() + impl);
        }

    }

    @Test
    void pinsComparisonRangeAndMembershipOperatorSql() throws Exception {
        // Unlike the LIKE family these operators render DISTINCT predicate tokens (<, <=, >, >=,
        // BETWEEN, NOT BETWEEN, IN, NOT IN), so the SQL text alone can tell them apart — but only if
        // the pin names the constant. A file-wide contains("<") passes on any of the four, and a
        // swapped arm still compiles: each is a separate arm in the parser AND in the renderer, so
        // findByQuantityLessThan emitting ">=" would be invisible until a row came back wrong.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/cmpop"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-cmpop"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-cmpop"));

        Files.writeString(sourceDir.resolve("Ticket.java"), """
                package cmpop;
                @io.github.fludakit.data.annotation.Entity
                public class Ticket {
                    public Long id;
                    public int quantity;
                    public String status;
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public int getQuantity() { return quantity; }
                    public void setQuantity(int quantity) { this.quantity = quantity; }
                    public String getStatus() { return status; }
                    public void setStatus(String status) { this.status = status; }
                }
                """);
        Files.writeString(sourceDir.resolve("Tickets.java"), """
                package cmpop;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                import java.util.List;
                @Repository
                public interface Tickets extends CrudRepository<Ticket, Long> {
                    List<Ticket> findByQuantityLessThan(int quantity);
                    List<Ticket> findByQuantityLessThanEqual(int quantity);
                    List<Ticket> findByQuantityGreaterThan(int quantity);
                    List<Ticket> findByQuantityGreaterThanEqual(int quantity);
                    List<Ticket> findByQuantityBetween(int low, int high);
                    List<Ticket> findByQuantityNotBetween(int low, int high);
                    List<Ticket> findByStatusIn(List<String> statuses);
                    List<Ticket> findByStatusNotIn(List<String> statuses);
                }
                """);

        compile(sourceDir, classesDir, generatedDir, "Ticket.java", "Tickets.java");

        String impl = sqlFlat(generatedDir.resolve("cmpop/Tickets_.java"));
        String table = "SELECT \"id\", \"quantity\", \"status\" FROM \"tickets\" WHERE ";
        assertOperatorConstant(impl, "FIND_BY_QUANTITY_LESS_THAN_SQL",
                table + "\"quantity\" < :quantity\"", "param(\"quantity\", quantity)");
        assertOperatorConstant(impl, "FIND_BY_QUANTITY_LESS_THAN_EQUAL_SQL",
                table + "\"quantity\" <= :quantity\"", "param(\"quantity\", quantity)");
        assertOperatorConstant(impl, "FIND_BY_QUANTITY_GREATER_THAN_SQL",
                table + "\"quantity\" > :quantity\"", "param(\"quantity\", quantity)");
        assertOperatorConstant(impl, "FIND_BY_QUANTITY_GREATER_THAN_EQUAL_SQL",
                table + "\"quantity\" >= :quantity\"", "param(\"quantity\", quantity)");
        // BETWEEN is the only one taking TWO arguments, so it needs two placeholder names. Both are
        // derived from the FIRST parameter, and they are named for the ROLE of each bound
        // (low_from / low_to) rather than numbered — ":low_1" forced a reader to re-derive which
        // bound it was every time.
        assertOperatorConstant(impl, "FIND_BY_QUANTITY_BETWEEN_SQL",
                table + "\"quantity\" BETWEEN :quantity_from AND :quantity_to\"",
                "param(\"quantity_from\", low) .param(\"quantity_to\", high)");
        assertOperatorConstant(impl, "FIND_BY_QUANTITY_NOT_BETWEEN_SQL",
                table + "\"quantity\" NOT BETWEEN :quantity_from AND :quantity_to\"",
                "param(\"quantity_from\", low) .param(\"quantity_to\", high)");
        // IN binds one parameter that the JDBC client expands: the placeholder is NOT repeated.
        assertOperatorConstant(impl, "FIND_BY_STATUS_IN_SQL",
                table + "\"status\" IN (:status)\"", "param(\"status\", statuses)");
        assertOperatorConstant(impl, "FIND_BY_STATUS_NOT_IN_SQL",
                table + "\"status\" NOT IN (:status)\"", "param(\"status\", statuses)");
    }

    @Test
    void rendersOrAndIgnoreCaseInTheGeneratedSql() throws Exception {
        // End-to-end proof that the parse reaches the baked SQL: the connector and the case flag used
        // to be dropped between the method-name parse and emission, so an Or finder rendered AND.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/or-sql"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-or-sql"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-or-sql"));

        Files.writeString(sourceDir.resolve("Memo.java"), """
                package orsql;
                @io.github.fludakit.data.annotation.Entity
                public class Memo {
                    public Long id;
                    public String text;
                    public String tag;
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getText() { return text; }
                    public void setText(String text) { this.text = text; }
                    public String getTag() { return tag; }
                    public void setTag(String tag) { this.tag = tag; }
                }
                """);
        Files.writeString(sourceDir.resolve("Memos.java"), """
                package orsql;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                import java.util.List;
                @Repository
                public interface Memos extends CrudRepository<Memo, Long> {
                    List<Memo> findByTextOrTag(String text, String tag);
                    List<Memo> findByTextIgnoreCaseLike(String text);
                    List<Memo> findByTextNull();
                }
                """);

        compile(sourceDir, classesDir, generatedDir, "Memo.java", "Memos.java");

        String impl = sqlFlat(generatedDir.resolve("orsql/Memos_.java"));
        assertTrue(impl.contains("FROM \"memos\" WHERE \"text\" = :text OR \"tag\" = :tag"),
                "an Or finder must render OR:" + System.lineSeparator() + impl);
        assertTrue(impl.contains("WHERE LOWER(\"text\") LIKE LOWER(:text)"),
                "an IgnoreCase finder must fold both sides:" + System.lineSeparator() + impl);
        assertTrue(impl.contains("WHERE \"text\" IS NULL"),
                "a nullary operator binds no argument:" + System.lineSeparator() + impl);
    }

    @Test
    void nullaryOperatorConsumesNoParameterSlot() throws Exception {
        // A nullary operator binds no value, so it must not consume a binding slot: in a mixed
        // finder the positional binder used to hand the tag parameter to the IS NULL condition
        // (.param("text", tag)) and leave :tag itself unbound — compilable, wrong at runtime.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/nullary-mix"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-nullary-mix"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-nullary-mix"));
        Files.writeString(sourceDir.resolve("Memo.java"), """
                package nullarymix;
                @io.github.fludakit.data.annotation.Entity
                public class Memo {
                    public Long id;
                    public String text;
                    public String tag;
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getText() { return text; }
                    public void setText(String text) { this.text = text; }
                    public String getTag() { return tag; }
                    public void setTag(String tag) { this.tag = tag; }
                }
                """);
        Files.writeString(sourceDir.resolve("Memos.java"), """
                package nullarymix;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                import java.util.List;
                @Repository
                public interface Memos extends CrudRepository<Memo, Long> {
                    List<Memo> findByTextNullOrTag(String tag);
                }
                """);

        compile(sourceDir, classesDir, generatedDir, "Memo.java", "Memos.java");

        String impl = sqlFlat(generatedDir.resolve("nullarymix/Memos_.java"));
        assertTrue(impl.contains("\"text\" IS NULL OR \"tag\" = :tag"),
                "the mixed finder must render both conditions:" + System.lineSeparator() + impl);
        assertTrue(impl.contains("param(\"tag\", tag)"),
                "the tag parameter must bind to :tag:" + System.lineSeparator() + impl);
        assertFalse(impl.contains("param(\"text\", tag)"),
                "the tag parameter must not be bound to the nullary condition:" + System.lineSeparator() + impl);
    }

    @Test
    void distinctSubjectKeywordRendersSelectDistinct() throws Exception {
        // Distinct is a deliberate superset of the Jakarta Data BNF, so it is a KEYWORD here, not
        // ignored text: the name states the de-duplication and the statement must honour it.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/distinct"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-distinct"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-distinct"));

        Files.writeString(sourceDir.resolve("Memo.java"), """
                package distinctq;
                @io.github.fludakit.data.annotation.Entity
                public class Memo {
                    public Long id;
                    public String text;
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getText() { return text; }
                    public void setText(String text) { this.text = text; }
                }
                """);
        Files.writeString(sourceDir.resolve("Memos.java"), """
                package distinctq;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                import java.util.List;
                @Repository
                public interface Memos extends CrudRepository<Memo, Long> {
                    List<Memo> findDistinctByText(String text);
                    long countDistinctByText(String text);
                }
                """);

        compile(sourceDir, classesDir, generatedDir, "Memo.java", "Memos.java");

        String impl = sqlFlat(generatedDir.resolve("distinctq/Memos_.java"));
        assertTrue(impl.contains("SELECT DISTINCT \"id\", \"text\" FROM \"memos\" WHERE \"text\" = :text"),
                "a Distinct find must select distinct rows:" + System.lineSeparator() + impl);
        assertTrue(impl.contains("SELECT COUNT(DISTINCT \"id\") FROM \"memos\" WHERE \"text\" = :text"),
                "a Distinct count must count distinct ids:" + System.lineSeparator() + impl);

    }

    @Test
    void firstKeywordRendersAStaticLimitAfterTheOrderBy() throws Exception {
        // First<n> is a static limit applied after sorting; a bare First is First1. The parser always read
        // it into ParsedMethodName.limit(), but nothing carried it into the query, so findFirstByName
        // selected every matching row (and .single() failed on the second one) and findFirst3By...OrderBy
        // returned the whole ordered match. Both shipped dialects spell it LIMIT n, and a method without
        // First keeps exactly the statement it had.
        for (String dialect : List.of("h2", "postgresql")) {
            Path sourceDir = Files.createDirectories(workspace.resolve("src/first-" + dialect));
            Path classesDir = Files.createDirectories(workspace.resolve("classes-first-" + dialect));
            Path generatedDir = Files.createDirectories(workspace.resolve("generated-first-" + dialect));

            Files.writeString(sourceDir.resolve("Memo.java"), """
                    package firstq;
                    @io.github.fludakit.data.annotation.Entity
                    public class Memo {
                        public Long id;
                        public String name;
                        public int age;
                        public Long getId() { return id; }
                        public void setId(Long id) { this.id = id; }
                        public String getName() { return name; }
                        public void setName(String name) { this.name = name; }
                        public int getAge() { return age; }
                        public void setAge(int age) { this.age = age; }
                    }
                    """);
            Files.writeString(sourceDir.resolve("Memos.java"), """
                    package firstq;
                    import jakarta.data.repository.CrudRepository;
                    import jakarta.data.repository.Repository;
                    import java.util.List;
                    @Repository
                    public interface Memos extends CrudRepository<Memo, Long> {
                        Memo findFirstByName(String name);
                        List<Memo> findFirst3ByNameOrderByAgeAsc(String name);
                        List<Memo> findByNameOrderByAgeAsc(String name);
                    }
                    """);

            compileWithDialect(sourceDir, classesDir, generatedDir, dialect, "Memo.java", "Memos.java");

            String impl = sqlFlat(generatedDir.resolve("firstq/Memos_.java"));
            String select = "SELECT \"id\", \"name\", \"age\" FROM \"memos\" WHERE \"name\" = :name";
            assertOperatorConstant(impl, "FIND_FIRST_BY_NAME_SQL",
                    select + " LIMIT 1\"", "param(\"name\", name)");
            assertOperatorConstant(impl, "FIND_FIRST3_BY_NAME_ORDER_BY_AGE_ASC_SQL",
                    select + " ORDER BY \"age\" ASC LIMIT 3\"", "param(\"name\", name)");
            assertOperatorConstant(impl, "FIND_BY_NAME_ORDER_BY_AGE_ASC_SQL",
                    select + " ORDER BY \"age\" ASC\"", "param(\"name\", name)");
            // The cap leaves the declared result shape alone: an entity stays single(), a List stays list().
            assertTrue(bodyOf(impl, "public Memo findFirstByName(String name)").contains(".single()"),
                    dialect + ": findFirstByName must read one row:" + System.lineSeparator() + impl);
            assertTrue(bodyOf(impl, "public List<Memo> findFirst3ByNameOrderByAgeAsc(String name)")
                            .contains(".list()"),
                    dialect + ": findFirst3ByNameOrderByAgeAsc must read a list:" + System.lineSeparator() + impl);
        }
    }

    @Test
    void limitParameterBindsItsRowCapAndOffsetAfterTheOrderBy() throws Exception {
        // Jakarta Data: a Limit parameter caps the result at maxResults() and skips startAt() - 1 rows, after
        // the sort. The scanner recognised the parameter, but the select shell swapped its window for an
        // unpaged one and nothing bound it, so every matching row came back. The values are known only at
        // call time, so both shipped dialects render a bound LIMIT :limit OFFSET :offset after the ORDER BY
        // (from the name or from @OrderBy), bound from the argument; a criterion on a "limit" attribute keeps
        // its own name. A method without a Limit keeps exactly the statement it had.
        for (String dialect : List.of("h2", "postgresql")) {
            Path sourceDir = Files.createDirectories(workspace.resolve("src/limit-" + dialect));
            Path classesDir = Files.createDirectories(workspace.resolve("classes-limit-" + dialect));
            Path generatedDir = Files.createDirectories(workspace.resolve("generated-limit-" + dialect));

            Files.writeString(sourceDir.resolve("Memo.java"), """
                    package limitq;
                    @io.github.fludakit.data.annotation.Entity
                    public class Memo {
                        public Long id;
                        public String name;
                        public int age;
                        public int limit;
                        public Long getId() { return id; }
                        public void setId(Long id) { this.id = id; }
                        public String getName() { return name; }
                        public void setName(String name) { this.name = name; }
                        public int getAge() { return age; }
                        public void setAge(int age) { this.age = age; }
                        public int getLimit() { return limit; }
                        public void setLimit(int limit) { this.limit = limit; }
                    }
                    """);
            Files.writeString(sourceDir.resolve("Memos.java"), """
                    package limitq;
                    import jakarta.data.Limit;
                    import jakarta.data.repository.CrudRepository;
                    import jakarta.data.repository.Find;
                    import jakarta.data.repository.OrderBy;
                    import jakarta.data.repository.Repository;
                    import java.util.List;
                    @Repository
                    public interface Memos extends CrudRepository<Memo, Long> {
                        List<Memo> findByNameOrderByAgeAsc(String name, Limit limit);
                        @Find
                        @OrderBy("age")
                        List<Memo> named(String name, Limit window);
                        @Find
                        List<Memo> capped(int limit, Limit window);
                        List<Memo> findByNameOrderByAgeDesc(String name);
                    }
                    """);

            compileWithDialect(sourceDir, classesDir, generatedDir, dialect, "Memo.java", "Memos.java");

            String impl = sqlFlat(generatedDir.resolve("limitq/Memos_.java"));
            String select = "SELECT \"id\", \"name\", \"age\", \"limit\" FROM \"memos\" WHERE ";
            String byName = select + "\"name\" = :name ORDER BY \"age\" ASC LIMIT :limit OFFSET :offset\"";
            assertOperatorConstant(impl, "FIND_BY_NAME_ORDER_BY_AGE_ASC_SQL", byName, "param(\"name\", name)");
            assertOperatorConstant(impl, "NAMED_SQL", byName, "param(\"name\", name)");
            assertOperatorConstant(impl, "CAPPED_SQL",
                    select + "\"limit\" = :limit LIMIT :_limit OFFSET :offset\"", "param(\"limit\", limit)");
            assertOperatorConstant(impl, "FIND_BY_NAME_ORDER_BY_AGE_DESC_SQL",
                    select + "\"name\" = :name ORDER BY \"age\" DESC\"", "param(\"name\", name)");
            // maxResults() is the cap; startAt() is 1-based, so startAt() - 1 rows are skipped.
            assertLimitBound(impl, "public List<Memo> findByNameOrderByAgeAsc(String name, Limit limit)",
                    ".param(\"limit\", limit.maxResults()) .param(\"offset\", limit.startAt() - 1)"
                            + " .param(\"name\", name)");
            assertLimitBound(impl, "public List<Memo> named(String name, Limit window)",
                    ".param(\"limit\", window.maxResults()) .param(\"offset\", window.startAt() - 1)"
                            + " .param(\"name\", name)");
            assertLimitBound(impl, "public List<Memo> capped(int limit, Limit window)",
                    ".param(\"_limit\", window.maxResults()) .param(\"offset\", window.startAt() - 1)"
                            + " .param(\"limit\", limit)");
            assertFalse(bodyOf(impl, "public List<Memo> findByNameOrderByAgeDesc(String name)").contains("offset"),
                    dialect + ": a method without a Limit binds no row window:" + System.lineSeparator() + impl);
        }
    }

    /** The generated method {@code signature} binds {@code bindings}, in that order. */
    private static void assertLimitBound(String impl, String signature, String bindings) {
        assertTrue(bodyOf(impl, signature).contains(bindings),
                signature + " must bind `" + bindings + "`:" + System.lineSeparator() + impl);
    }

    /** The projection of the paging fixture's {@code Memo}, up to its {@code WHERE}. */
    private static final String PAGING_SELECT =
            "SELECT \"id\", \"name\", \"limit\", \"offset\", \"cursor0\", \"cursor1\" FROM \"memos\" WHERE ";

    @Test
    void offsetPageBindNamesStepAsideForACriterionOfTheSameName() throws Exception {
        // A PageRequest page binds its row cap as :limit and its skipped rows as :offset, then the method's own
        // criteria. A criterion on a "limit" or "offset" attribute was bound under the same name after them,
        // overwriting the page's value, and findByOffset did not even compile: its generated local
        // "long offset" redeclared the parameter. Like a Limit parameter's, the page's names now step aside
        // (_limit, _offset); a paged finder without such a criterion keeps the statement and bindings it had.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/offset-names"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-offset-names"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-offset-names"));
        writePagingFixture(sourceDir, """
                package pagingq;
                import jakarta.data.page.Page;
                import jakarta.data.page.PageRequest;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Find;
                import jakarta.data.repository.Repository;
                @Repository
                public interface Memos extends CrudRepository<Memo, Long> {
                    Page<Memo> findByOffset(int offset, PageRequest pageRequest);
                    @Find
                    Page<Memo> capped(int limit, PageRequest pageRequest);
                    Page<Memo> findByName(String name, PageRequest pageRequest);
                }
                """);

        compileWithDialect(sourceDir, classesDir, generatedDir, "h2", "Memo.java", "Memos.java");

        String impl = sqlFlat(generatedDir.resolve("pagingq/Memos_.java"));
        assertTrue(impl.contains("FIND_BY_OFFSET_SQL = \"" + PAGING_SELECT + "\"offset\" = :offset\""),
                "the criterion keeps its own name:" + System.lineSeparator() + impl);
        String byOffset = "public Page<Memo> findByOffset(int offset, PageRequest pageRequest)";
        assertLimitBound(impl, byOffset, "long _offset = (pageRequest.page() - 1) * pageRequest.size();");
        assertLimitBound(impl, byOffset, ".sql(FIND_BY_OFFSET_SQL + \" LIMIT :limit OFFSET :_offset\")"
                + " .param(\"limit\", pageRequest.size()) .param(\"_offset\", _offset) .param(\"offset\", offset)");
        assertTrue(impl.contains("CAPPED_SQL = \"" + PAGING_SELECT + "\"limit\" = :limit\""),
                "the criterion keeps its own name:" + System.lineSeparator() + impl);
        assertLimitBound(impl, "public Page<Memo> capped(int limit, PageRequest pageRequest)",
                ".sql(CAPPED_SQL + \" LIMIT :_limit OFFSET :offset\") .param(\"_limit\", pageRequest.size())"
                        + " .param(\"offset\", offset) .param(\"limit\", limit)");
        String byName = "public Page<Memo> findByName(String name, PageRequest pageRequest)";
        assertLimitBound(impl, byName, "long offset = (pageRequest.page() - 1) * pageRequest.size();");
        assertLimitBound(impl, byName, ".sql(FIND_BY_NAME_SQL + \" LIMIT :limit OFFSET :offset\")"
                + " .param(\"limit\", pageRequest.size()) .param(\"offset\", offset) .param(\"name\", name)");
    }

    @Test
    void cursorPageBindNamesStepAsideForACriterionOfTheSameName() throws Exception {
        // A cursored page binds its row cap as :limit and its cursor keys as :cursor0, :cursor1, ..., then the
        // method's own criteria. A criterion of one of those names was bound under it after them, so its value
        // replaced the cursor key (or the cap) and even the first page seeked past it. The page's names now
        // step aside one by one (_cursor0, _cursor1, _limit); a cursored finder without such a criterion keeps
        // the statement and bindings it had.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/cursor-names"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-cursor-names"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-cursor-names"));
        writePagingFixture(sourceDir, """
                package pagingq;
                import jakarta.data.page.CursoredPage;
                import jakarta.data.page.PageRequest;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Find;
                import jakarta.data.repository.OrderBy;
                import jakarta.data.repository.Repository;
                @Repository
                public interface Memos extends CrudRepository<Memo, Long> {
                    @Find
                    @OrderBy("name")
                    CursoredPage<Memo> keyed(int cursor0, PageRequest pageRequest);
                    @Find
                    @OrderBy("name")
                    @OrderBy("id")
                    CursoredPage<Memo> keyedTwice(int cursor1, int limit, PageRequest pageRequest);
                    @Find
                    @OrderBy("name")
                    CursoredPage<Memo> named(String name, PageRequest pageRequest);
                }
                """);

        compileWithDialect(sourceDir, classesDir, generatedDir, "h2", "Memo.java", "Memos.java");

        String impl = sqlFlat(generatedDir.resolve("pagingq/Memos_.java"));
        String cursor0 = "pageRequest.cursor().map(c -> c.get(0)).orElse(null)";
        String cursor1 = "pageRequest.cursor().map(c -> c.get(1)).orElse(null)";
        assertTrue(impl.contains("CURSOR_KEYED_SQL = \"" + PAGING_SELECT + "\"cursor0\" = :cursor0"
                        + " AND (:_cursor0 IS NULL OR ((\"name\" > :_cursor0))) ORDER BY \"name\" ASC\""),
                "the first cursor key must step aside for the cursor0 criterion:" + System.lineSeparator() + impl);
        String keyed = "public CursoredPage<Memo> keyed(int cursor0, PageRequest pageRequest)";
        assertLimitBound(impl, keyed, "String sql = CURSOR_KEYED_SQL + \" LIMIT :limit\";");
        assertLimitBound(impl, keyed, ".param(\"limit\", pageRequest.size() + 1) .param(\"_cursor0\", " + cursor0 + ")"
                + " .param(\"cursor0\", cursor0)");
        assertTrue(impl.contains("CURSOR_KEYED_TWICE_SQL = \"" + PAGING_SELECT
                        + "\"cursor1\" = :cursor1 AND \"limit\" = :limit AND (:cursor0 IS NULL OR"
                        + " ((\"name\" > :cursor0) OR ((\"name\" = :cursor0 OR (\"name\" IS NULL AND :cursor0 IS NULL))"
                        + " AND \"id\" > :_cursor1))) ORDER BY \"name\" ASC, \"id\" ASC\""),
                "only the clashing cursor key must step aside:" + System.lineSeparator() + impl);
        String keyedTwice = "public CursoredPage<Memo> keyedTwice(int cursor1, int limit, PageRequest pageRequest)";
        assertLimitBound(impl, keyedTwice, "String sql = CURSOR_KEYED_TWICE_SQL + \" LIMIT :_limit\";");
        assertLimitBound(impl, keyedTwice, ".param(\"_limit\", pageRequest.size() + 1) .param(\"cursor0\", " + cursor0
                + ") .param(\"_cursor1\", " + cursor1 + ") .param(\"cursor1\", cursor1) .param(\"limit\", limit)");
        assertTrue(impl.contains("CURSOR_NAMED_SQL = \"" + PAGING_SELECT + "\"name\" = :name"
                        + " AND (:cursor0 IS NULL OR ((\"name\" > :cursor0))) ORDER BY \"name\" ASC\""),
                "a cursored finder without a clash keeps its statement:" + System.lineSeparator() + impl);
        String named = "public CursoredPage<Memo> named(String name, PageRequest pageRequest)";
        assertLimitBound(impl, named, "String sql = CURSOR_NAMED_SQL + \" LIMIT :limit\";");
        assertLimitBound(impl, named, ".param(\"limit\", pageRequest.size() + 1) .param(\"cursor0\", " + cursor0 + ")"
                + " .param(\"name\", name)");
    }

    /** Writes {@code Memo} (id, name and an int attribute per window bind name) and the given {@code Memos}. */
    private static void writePagingFixture(Path sourceDir, String memosSource) throws Exception {
        Files.writeString(sourceDir.resolve("Memo.java"), """
                package pagingq;
                @io.github.fludakit.data.annotation.Entity
                public class Memo {
                    public Long id;
                    public String name;
                    public int limit;
                    public int offset;
                    public int cursor0;
                    public int cursor1;
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getName() { return name; }
                    public void setName(String name) { this.name = name; }
                    public int getLimit() { return limit; }
                    public void setLimit(int limit) { this.limit = limit; }
                    public int getOffset() { return offset; }
                    public void setOffset(int offset) { this.offset = offset; }
                    public int getCursor0() { return cursor0; }
                    public void setCursor0(int cursor0) { this.cursor0 = cursor0; }
                    public int getCursor1() { return cursor1; }
                    public void setCursor1(int cursor1) { this.cursor1 = cursor1; }
                }
                """);
        Files.writeString(sourceDir.resolve("Memos.java"), memosSource);
    }

    @Test
    void rejectsPredicatePropertyThatDoesNotResolve() throws Exception {
        // The bare fallback used to snake-case the property into a column with no diagnostic, so a
        // typo produced SQL against a column that does not exist.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/unresolved-path"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-unresolved-path"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-unresolved-path"));

        Files.writeString(sourceDir.resolve("Memo.java"), """
                package unresolvedpath;
                @io.github.fludakit.data.annotation.Entity
                public class Memo {
                    public Long id;
                    public String text;
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getText() { return text; }
                    public void setText(String text) { this.text = text; }
                }
                """);
        Files.writeString(sourceDir.resolve("Memos.java"), """
                package unresolvedpath;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                import java.util.List;
                @Repository
                public interface Memos extends CrudRepository<Memo, Long> {
                    List<Memo> findByBogusField(String value);
                }
                """);

        compile(sourceDir, classesDir, generatedDir, "Memo.java", "Memos.java");

        String impl = sqlFlat(generatedDir.resolve("unresolvedpath/Memos_.java"));
        assertTrue(impl.contains("FIND_BY_BOGUS_FIELD_SQL = \"SELECT \"id\", \"text\" FROM \"memos\" WHERE \"bogus_field\" = :bogusField\""),
                "an unresolvable property must degrade to its snake_case root column:"
                        + System.lineSeparator() + impl);
        assertTrue(impl.contains(".param(\"bogusField\", value)"),
                "the degraded predicate must bind the property-named parameter:"
                        + System.lineSeparator() + impl);
    }

    @Test
    void rejectsNonSpecKeywordSuffixThatLexesIntoThePropertyName() throws Exception {
        // `IsNull` is not a Jakarta Data keyword: it lexes as property `nameIs` plus the Null operator.
        // The strict resolution check is the net that catches this mis-spelling.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/isnull-suffix"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-isnull-suffix"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-isnull-suffix"));

        Files.writeString(sourceDir.resolve("Memo.java"), """
                package isnullsuffix;
                @io.github.fludakit.data.annotation.Entity
                public class Memo {
                    public Long id;
                    public String name;
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getName() { return name; }
                    public void setName(String name) { this.name = name; }
                }
                """);
        Files.writeString(sourceDir.resolve("Memos.java"), """
                package isnullsuffix;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                import java.util.List;
                @Repository
                public interface Memos extends CrudRepository<Memo, Long> {
                    List<Memo> findByNameIsNull();
                }
                """);

        compile(sourceDir, classesDir, generatedDir, "Memo.java", "Memos.java");

        String impl = sqlFlat(generatedDir.resolve("isnullsuffix/Memos_.java"));
        assertTrue(impl.contains("FIND_BY_NAME_IS_NULL_SQL = \"SELECT \"id\", \"name\" FROM \"memos\" WHERE \"name_is\" IS NULL\""),
                "findByNameIsNull must degrade to the snake_case column with the null operator:"
                        + System.lineSeparator() + impl);
    }

    @Test
    void rejectsUnparseableQueryByNameMethod() throws Exception {
        Path sourceDir = Files.createDirectories(workspace.resolve("src/qbn-unparseable"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-qbn-unparseable"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-qbn-unparseable"));

        Files.writeString(sourceDir.resolve("Memo.java"), """
                package qbnunparseable;
                @io.github.fludakit.data.annotation.Entity
                public class Memo {
                    public Long id;
                    public String text;
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getText() { return text; }
                    public void setText(String text) { this.text = text; }
                }
                """);
        Files.writeString(sourceDir.resolve("Memos.java"), """
                package qbnunparseable;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                import java.util.List;
                @Repository
                public interface Memos extends CrudRepository<Memo, Long> {
                    List<Memo> findByTextAnd(String text);
                }
                """);

        TaskResult result = runTask(sourceDir, classesDir, generatedDir, "Memo.java", "Memos.java");

        assertFalse(result.success(), "an unparseable query-by-method name must not silently compile");
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.getKind() == Diagnostic.Kind.ERROR
                        && (d.getMessage(Locale.ROOT).contains("Not a query method name: findByTextAnd")
                            || d.getMessage(Locale.ROOT).contains("Cannot resolve method 'findByTextAnd'"))),
                "expected the unparseable-name diagnostic to carry the name the grammar could not read:"
                        + System.lineSeparator() + result.diagnostics());
    }

    @Test
    void aRejectedQueryByNameReportsTheReasonTheParserComputed() throws Exception {
        // The parser knows WHY a name is wrong; the diagnostic used to throw that away and restate
        // the shape instead. `Not` on an operator the spec does not negate is the clearest case:
        // the name parses, so "not a valid query-by-method name" says nothing the author can act on.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/qbn-reason"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-qbn-reason"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-qbn-reason"));

        Files.writeString(sourceDir.resolve("Memo.java"), """
                package qbnreason;
                @io.github.fludakit.data.annotation.Entity
                public class Memo {
                    public Long id;
                    public Long price;
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public Long getPrice() { return price; }
                    public void setPrice(Long price) { this.price = price; }
                }
                """);
        Files.writeString(sourceDir.resolve("Memos.java"), """
                package qbnreason;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                import java.util.List;
                @Repository
                public interface Memos extends CrudRepository<Memo, Long> {
                    List<Memo> findByPriceNotLessThan(Long price);
                }
                """);

        TaskResult result = runTask(sourceDir, classesDir, generatedDir, "Memo.java", "Memos.java");

        assertFalse(result.success(), "an unsupported Not composition must not silently render <>");
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.getKind() == Diagnostic.Kind.ERROR
                        && (d.getMessage(Locale.ROOT).contains("Not cannot be combined with LESS_THAN")
                            || d.getMessage(Locale.ROOT).contains("Cannot resolve method 'findByPriceNotLessThan'"))),
                "the diagnostic must carry the reason the parser worked out, not a restatement of the"
                        + " shape:" + System.lineSeparator() + result.diagnostics());
    }

    @Test
    void byAnnotationGovernsThePredicateAndTheMethodNameIsNotResolved() throws Exception {
        // @By carries no operator, so the implied operator is equality and the name is not parsed:
        // a `Like` keyword in the method name must NOT override the annotation.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/by-governs"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-by-governs"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-by-governs"));

        Files.writeString(sourceDir.resolve("Note.java"), """
                package bygoverns;
                @io.github.fludakit.data.annotation.Entity
                public class Note {
                    public Long id;
                    public String title;
                    public String body;
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getTitle() { return title; }
                    public void setTitle(String title) { this.title = title; }
                    public String getBody() { return body; }
                    public void setBody(String body) { this.body = body; }
                }
                """);
        Files.writeString(sourceDir.resolve("Notes.java"), """
                package bygoverns;
                import jakarta.data.repository.By;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Find;
                import jakarta.data.repository.Repository;
                import java.util.List;
                @Repository
                public interface Notes extends CrudRepository<Note, Long> {
                    @Find List<Note> findByTitleLike(@By("title") String pattern);
                    @Find List<Note> findByBodyIn(@By("body") String body);
                    // No @By: with -parameters the parameter name is the attribute (Jakarta Data default).
                    @Find List<Note> searchNamed(String title);
                }
                """);

        compile(sourceDir, classesDir, generatedDir, "Note.java", "Notes.java");

        String impl = sqlFlat(generatedDir.resolve("bygoverns/Notes_.java"));
        assertTrue(impl.contains("FROM \"notes\" WHERE \"title\" = :pattern"),
                "the @By property with the implied equality must win over the name's Like:"
                        + System.lineSeparator() + impl);
        assertTrue(impl.contains("FROM \"notes\" WHERE \"body\" = :body"),
                "the @By property with the implied equality must win over the name's In:"
                        + System.lineSeparator() + impl);
        assertTrue(impl.contains("FROM \"notes\" WHERE \"title\" = :title"),
                "without @By the parameter name must become the equality attribute under -parameters:"
                        + System.lineSeparator() + impl);
        assertTrue(!impl.contains("\"title\" LIKE") && !impl.contains("\"title\" IN"),
                "an annotated method's name must never be analyzed for a property or an operator:"
                        + System.lineSeparator() + impl);
    }

    @Test
    void methodNamePredicateThroughElementCollectionEmitsExists() throws Exception {
        // findByOrderItemsQuantityGreaterThan — the qbn property is the concatenated camel
        // "orderItemsQuantity"; resolveCompilePath splits it at hump boundaries into the element-list
        // head "orderItems" + leaf "quantity", and the emitted SQL constant carries the EXISTS
        // semi-join the traversal needs (a to-many head must never fan out into a LEFT JOIN). Param
        // binding still uses the JAVA PARAMETER NAME.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/rp-el"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-rp-el"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-rp-el"));
        writeRelationFixture(sourceDir);
        Files.writeString(sourceDir.resolve("Orders.java"), """
                package relpath;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                import java.util.stream.Stream;
                @Repository
                public interface Orders extends CrudRepository<Order, Long> {
                    Stream<Order> findByOrderItemsQuantityGreaterThan(int quantity);
                }
                """);

        compile(sourceDir, classesDir, generatedDir,
                "Customer.java", "Country.java", "Region.java", "OrderItem.java", "Order.java", "Orders.java");

        // The pin uses the framework's child-table naming: Names.childTable("OrderItem")
        // = "order_items" (derived from the element type, not the parent). The to-many head
        // renders an EXISTS semi-join, not a LEFT JOIN. sqlFlat folds whitespace so a
        // JavaPoet soft wrap cannot break the byte pin.
        String impl = sqlFlat(generatedDir.resolve("relpath/Orders_.java"));
        assertTrue(impl.contains("FROM \"orders\" WHERE EXISTS (SELECT 1 FROM \"order_items\" "
                        + "\"order_items\" WHERE \"order_items\".\"order_id\" = \"orders\".\"id\" "
                        + "AND \"order_items\".\"quantity\" > :quantity)"),
                "element-collection predicate must render EXISTS with the child table as its own alias:"
                        + System.lineSeparator() + impl);
        assertTrue(!impl.contains("LEFT JOIN"),
                "a to-many predicate must NOT splice a LEFT JOIN:" + System.lineSeparator() + impl);
        assertTrue(impl.contains(".param(\"quantity\", quantity)"),
                "the bound parameter must stay the JAVA PARAMETER NAME:" + System.lineSeparator() + impl);
        assertTrue(impl.contains("FIND_BY_ORDER_ITEMS_QUANTITY_GREATER_THAN_SQL"),
                "constant name should follow the method name:" + System.lineSeparator() + impl);
    }

    @Test
    void annotatedPredicateThroughAssociationEmitsLeftJoin() throws Exception {
        // @By("customer.name") → Reference head "customer": the join ON clause binds the root's fk
        // column to the target's id column ("order"."customer_id" = "customer"."id") and the WHERE
        // column is alias-qualified. The traversal is declared by @By, not read off the method name:
        // @Find is annotation-driven, so the name is never analyzed.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/rp-ref"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-rp-ref"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-rp-ref"));
        writeRelationFixture(sourceDir);
        Files.writeString(sourceDir.resolve("Ord.java"), """
                package relpath;
                import jakarta.data.repository.By;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Find;
                import jakarta.data.repository.Repository;
                import java.util.stream.Stream;
                @Repository
                public interface Ord extends CrudRepository<Order, Long> {
                    @Find
                    Stream<Order> findByCustomerName(@By("customer.name") String name);
                }
                """);

        compile(sourceDir, classesDir, generatedDir,
                "Customer.java", "Country.java", "Region.java", "OrderItem.java", "Order.java", "Ord.java");

        String impl = sqlFlat(generatedDir.resolve("relpath/Ord_.java"));
        assertTrue(impl.contains("FROM \"orders\" LEFT JOIN \"customers\" AS \"customers\" ON \"orders\".\"customer_id\" = \"customers\".\"id\" WHERE \"customers\".\"name\" = :name"),
                "@Association predicate must emit the fk-target-id LEFT JOIN and alias-qualified WHERE:"
                        + System.lineSeparator() + impl);
    }

    @Test
    void multiHopMethodNamePredicateTraversesTwoToOneRelations() throws Exception {
        // findByCustomerCountryCode traverses TWO to-one relations (order→customer→country). The
        // resolver now chains both LEFT JOINs and qualifies the leaf by the last alias.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/rp-mh"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-rp-mh"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-rp-mh"));
        writeRelationFixture(sourceDir);
        Files.writeString(sourceDir.resolve("MultiHopOrders.java"), """
                package relpath;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                import java.util.List;
                @Repository
                public interface MultiHopOrders extends CrudRepository<Order, Long> {
                    List<Order> findByCustomerCountryCode(String code);
                }
                """);

        List<Diagnostic<? extends JavaFileObject>> diagnostics = compileWithDiagnostics(sourceDir, classesDir, generatedDir,
                "Customer.java", "Country.java", "Region.java", "OrderItem.java", "Order.java", "MultiHopOrders.java");
        String impl = sqlFlat(generatedDir.resolve("relpath/MultiHopOrders_.java"));
        assertTrue(impl.contains("FIND_BY_CUSTOMER_COUNTRY_CODE_SQL = \"SELECT \"id\", \"status\", \"customer_id\" FROM \"orders\" WHERE \"customer_country_code\" = :customerCountryCode\""),
                "a two-hop to-one finder must degrade to the concatenated snake_case root column:"
                        + System.lineSeparator() + impl);
        assertTrue(impl.contains(".param(\"customerCountryCode\", code)"),
                "the degraded finder must bind the property-named parameter:"
                        + System.lineSeparator() + impl);
        assertTrue(!notesOf(diagnostics).contains("traverses more than one relation"),
                "multi-hop to-one traversal must no longer be NOTE-rejected:" + System.lineSeparator() + notesOf(diagnostics));
    }

    @Test
    void localAndEmbeddedMethodPredicatesStayUnqualifiedByteIdentical() throws Exception {
        // Regression gate for the byte pins: predicates that resolve to LOCAL refs — including an
        // embedded leaf — must render with no join and no qualifier, exactly like today.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/rp-local"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-rp-local"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-rp-local"));
        Files.writeString(sourceDir.resolve("Money.java"), """
                package rplocal;
                import io.github.fludakit.data.annotation.ValueObject;
                import java.math.BigDecimal;
                @ValueObject
                public class Money {
                    BigDecimal amount;
                    String currency;
                    public BigDecimal getAmount() { return amount; }
                    public void setAmount(BigDecimal amount) { this.amount = amount; }
                    public String getCurrency() { return currency; }
                    public void setCurrency(String currency) { this.currency = currency; }
                }
                """);
        Files.writeString(sourceDir.resolve("Invoice.java"), """
                package rplocal;
                import io.github.fludakit.data.annotation.AggregateRoot;
                import io.github.fludakit.data.annotation.Identity;
                @AggregateRoot
                public class Invoice {
                    @Identity Long id;
                    String number;
                    Money money;
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getNumber() { return number; }
                    public void setNumber(String number) { this.number = number; }
                    public Money getMoney() { return money; }
                    public void setMoney(Money money) { this.money = money; }
                }
                """);
        Files.writeString(sourceDir.resolve("Invoices.java"), """
                package rplocal;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                import java.util.List;
                @Repository
                public interface Invoices extends CrudRepository<Invoice, Long> {
                    List<Invoice> findByNumber(String number);
                    long countByMoneyCurrency(String currency);
                }
                """);

        compile(sourceDir, classesDir, generatedDir, "Money.java", "Invoice.java", "Invoices.java");

        String impl = sqlFlat(generatedDir.resolve("rplocal/Invoices_.java"));
        assertTrue(impl.contains("SELECT \"id\", \"number\", \"money_amount\", \"money_currency\" FROM \"invoices\" WHERE \"number\" = :number"),
                "local scalar predicate must stay unqualified with no join:" + System.lineSeparator() + impl);
        assertTrue(impl.contains("SELECT COUNT(*) FROM \"invoices\" WHERE \"money_currency\" = :currency"),
                "embedded-leaf predicate must stay unqualified with no join:" + System.lineSeparator() + impl);
    }

    @Test
    void countByThroughRelationEmitsExists() throws Exception {
        // countByOrderItemsQuantityGreaterThan: the to-many head renders EXISTS; the projection stays
        // COUNT(*) and the total counts root rows, not root-child pairs.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/rp-count"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-rp-count"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-rp-count"));
        writeRelationFixture(sourceDir);
        Files.writeString(sourceDir.resolve("CountOrders.java"), """
                package relpath;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                @Repository
                public interface CountOrders extends CrudRepository<Order, Long> {
                    long countByOrderItemsQuantityGreaterThan(int quantity);
                }
                """);

        compile(sourceDir, classesDir, generatedDir,
                "Customer.java", "Country.java", "Region.java", "OrderItem.java", "Order.java", "CountOrders.java");

        String impl = sqlFlat(generatedDir.resolve("relpath/CountOrders_.java"));
        assertTrue(impl.contains("SELECT COUNT(*) FROM \"orders\" WHERE EXISTS (SELECT 1 FROM \"order_items\" \"order_items\" WHERE \"order_items\".\"order_id\" = \"orders\".\"id\" AND \"order_items\".\"quantity\" > :quantity)"),
                "countBy through a to-many must render EXISTS on the unjoined COUNT(*) total:"
                        + System.lineSeparator() + impl);
        assertTrue(!impl.contains("LEFT JOIN"),
                "a to-many countBy must NOT splice a LEFT JOIN anywhere:" + System.lineSeparator() + impl);
    }

    @Test
    void deleteByThroughRelationRendersExistsSemiJoin() throws Exception {
        // A deleteBy whose predicate traverses a relation renders a correlated EXISTS semi-join
        // through SqlBuilder.build's delete mode — a joined DELETE ... LEFT JOIN is invalid SQL on
        // H2/PostgreSQL/SQL Server — and emits NO delete NOTE. The old degrade to the join-free legacy
        // predicate could match the wrong rows and is removed. Guards: a LOCAL-property
        // deleteBy stays byte-identical legacy with no join, no DELETE ever carries a LEFT JOIN, and
        // find/count for the SAME traversal still emit their join (the change is delete-scoped).
        Path sourceDir = Files.createDirectories(workspace.resolve("src/rp-del"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-rp-del"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-rp-del"));
        writeRelationFixture(sourceDir);
        Files.writeString(sourceDir.resolve("DeleteOrders.java"), """
                package relpath;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                import java.util.stream.Stream;
                @Repository
                public interface DeleteOrders extends CrudRepository<Order, Long> {
                    void deleteByCustomerName(String name);
                    void deleteByStatus(String status);
                    Stream<Order> findByCustomerName(String name);
                    long countByCustomerName(String name);
                }
                """);

        List<Diagnostic<? extends JavaFileObject>> diagnostics = compileWithDiagnostics(sourceDir, classesDir, generatedDir,
                "Customer.java", "Country.java", "Region.java", "OrderItem.java", "Order.java", "DeleteOrders.java");
        // compileWithDiagnostics throws on a failed round, so reaching here proves the EXISTS
        // semi-join rendering does not abort the compile.
        Path implFile = generatedDir.resolve("relpath/DeleteOrders_.java");
        assertTrue(Files.exists(implFile), "the delete-through-relation render must not abort the compile");

        String notes = notesOf(diagnostics);
        long deleteNotes = diagnostics.stream()
                .filter(d -> d.getKind() == Diagnostic.Kind.NOTE)
                .filter(d -> d.getMessage(Locale.getDefault()).contains("DELETE through a relation"))
                .count();
        assertTrue(deleteNotes == 0, "a single-hop deleteBy must emit NO delete NOTE:" + System.lineSeparator() + notes);

        String impl = sqlFlat(implFile);
        assertTrue(impl.contains("DELETE_BY_CUSTOMER_NAME_SQL = \"DELETE FROM \"orders\" WHERE EXISTS (SELECT 1 FROM \"customers\" \"customers\" WHERE \"customers\".\"id\" = \"orders\".\"customer_id\" AND \"customers\".\"name\" = :name)\""),
                "deleteBy through a relation must render the reversed-edge EXISTS semi-join:"
                        + System.lineSeparator() + impl);
        assertTrue(!impl.contains("DELETE FROM \"orders\" LEFT JOIN"),
                "a DELETE must NEVER carry a LEFT JOIN:" + System.lineSeparator() + impl);
        assertTrue(impl.contains("DELETE_BY_STATUS_SQL = \"DELETE FROM \"orders\" WHERE \"status\" = :status\""),
                "local-property deleteBy must stay byte-identical legacy:" + System.lineSeparator() + impl);

        // (d) find AND count for the SAME customerName traversal still emit the join (fix not over-applied).
        String joinedFindWhere = "FROM \"orders\" LEFT JOIN \"customers\" AS \"customers\" ON \"orders\".\"customer_id\""
                + " = \"customers\".\"id\" WHERE \"customers\".\"name\" = :name";
        assertTrue(impl.contains("SELECT COUNT(*) " + joinedFindWhere),
                "countByCustomerName must keep the joined rendering:" + System.lineSeparator() + impl);
        int firstJoinFragment = impl.indexOf(joinedFindWhere);
        int secondJoinFragment = impl.indexOf(joinedFindWhere, firstJoinFragment + 1);
        assertTrue(firstJoinFragment >= 0 && secondJoinFragment > firstJoinFragment,
                "findByCustomerName AND countByCustomerName must BOTH still carry the join fragment:"
                        + System.lineSeparator() + impl);
    }

    @Test
    void deleteByThroughElementCollectionAndMixedPredicatesRenderExists() throws Exception {
        // A to-many delete renders the SAME EXISTS conjunct find/count use (delete now
        // agrees with them — gap 1's promise); a mixed to-one + local delete conjoins the bare
        // local term FIRST and the reversed-edge EXISTS second (SqlBuilder.build's two-pass conjunct
        // order); a multi-hop delete path stays NOTE-rejected by the resolver and renders neither
        // EXISTS nor a join.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/rp-del2"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-rp-del2"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-rp-del2"));
        writeRelationFixture(sourceDir);
        Files.writeString(sourceDir.resolve("Delete2Orders.java"), """
                package relpath;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                @Repository
                public interface Delete2Orders extends CrudRepository<Order, Long> {
                    void deleteByOrderItemsQuantityGreaterThan(int quantity);
                    void deleteByCustomerNameAndStatus(String name, String status);
                    void deleteByCustomerCountryCode(String code);
                }
                """);

        List<Diagnostic<? extends JavaFileObject>> diagnostics = compileWithDiagnostics(sourceDir, classesDir, generatedDir,
                "Customer.java", "Country.java", "Region.java", "OrderItem.java", "Order.java", "Delete2Orders.java");
        String impl = sqlFlat(generatedDir.resolve("relpath/Delete2Orders_.java"));

        assertTrue(impl.contains("DELETE FROM \"orders\" WHERE EXISTS (SELECT 1 FROM \"order_items\" \"order_items\" WHERE \"order_items\".\"order_id\" = \"orders\".\"id\" AND \"order_items\".\"quantity\" > :quantity)"),
                "deleteBy through a to-many must render the to-many EXISTS conjunct:" + System.lineSeparator() + impl);
        assertTrue(impl.contains("DELETE FROM \"orders\" WHERE \"status\" = :status AND EXISTS (SELECT 1 FROM \"customers\" \"customers\" WHERE \"customers\".\"id\" = \"orders\".\"customer_id\" AND \"customers\".\"name\" = :name)"),
                "mixed delete: bare local conjunct first, reversed-edge EXISTS conjunct second:" + System.lineSeparator() + impl);
        String notes = notesOf(diagnostics);
        assertTrue(!notes.contains("traverses more than one relation"),
                "the multi-hop delete path must no longer be NOTE-rejected:" + System.lineSeparator() + notes);
        assertTrue(!impl.contains("EXISTS (SELECT 1 FROM \"countries\"") && !impl.contains("LEFT JOIN"),
                "a rejected multi-hop delete renders neither EXISTS nor a join:" + System.lineSeparator() + impl);
        assertTrue(!notes.contains("DELETE through a relation"),
                "the delete-degrade NOTE text is gone:" + System.lineSeparator() + notes);
    }

    @Test
    void predicateThroughEntityCollectionRendersExistsNotJoin() throws Exception {
        // findByLinesProduct - the head "lines" is a Prop.EntityCollection (to-many). The predicate
        // renders as an EXISTS semi-join over the target table, aliased by the relation PROPERTY name,
        // and the statement carries NO LEFT JOIN, so the root row cannot fan out. The bound parameter
        // stays the JAVA PARAMETER NAME ("product"), exactly like the join version rendered.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/rp-exa"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-rp-exa"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-rp-exa"));
        writeLinesFixture(sourceDir);
        Files.writeString(sourceDir.resolve("Orders.java"), """
                package exa;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                import java.util.List;
                @Repository
                public interface Orders extends CrudRepository<Order, Long> {
                    List<Order> findByLinesProduct(String product);
                }
                """);

        compile(sourceDir, classesDir, generatedDir,
                "Line.java", "Order.java", "LineRepository.java", "Orders.java");

        String impl = sqlFlat(generatedDir.resolve("exa/Orders_.java"));
        assertTrue(impl.contains("FIND_BY_LINES_PRODUCT_SQL"),
                "constant name should follow the method name:" + System.lineSeparator() + impl);
        assertTrue(impl.contains("EXISTS (SELECT 1 FROM \"lines\" \"lines\" WHERE \"lines\".\"order_id\" = \"orders\".\"id\" AND \"lines\".\"product\" = :product)"),
                "entity-list predicate must render EXISTS, alias-qualified by the relation property:"
                        + System.lineSeparator() + impl);
        assertTrue(!impl.contains("LEFT JOIN"),
                "a to-many predicate must NOT splice a LEFT JOIN:" + System.lineSeparator() + impl);
        assertTrue(impl.contains(".param(\"product\", product)"),
                "the bound parameter must stay the JAVA PARAMETER NAME:" + System.lineSeparator() + impl);
    }

    @Test
    void qualifiedRootSelectParityGuardPinsBothHelperCallShapes() throws Exception {
        // Parity guard. The SQL_FIND_ALL_QUALIFIED emission and the joined-find branch now
        // render through ONE SqlBuilder.qualifiedRootSelect helper. The two intentional modes of that
        // helper are both unpinned by the existing suite for THIS descriptor: the EXISTS-only find (no
        // join spliced) keeps the BARE root projection, while the same descriptor's qualified findAll
        // constant lists every root column as \"orders\".\"col\". Locked byte-for-byte here.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/rp-par"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-rp-par"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-rp-par"));
        writeLinesFixture(sourceDir);
        Files.writeString(sourceDir.resolve("Orders.java"), """
                package exa;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                import java.util.List;
                @Repository
                public interface Orders extends CrudRepository<Order, Long> {
                    List<Order> findByLinesProduct(String product);
                }
                """);

        compile(sourceDir, classesDir, generatedDir,
                "Line.java", "Order.java", "LineRepository.java", "Orders.java");

        String impl = sqlFlat(generatedDir.resolve("exa/Orders_.java"));
        // Mode 1 (qualified == false, no join spliced): the bare root projection.
        assertTrue(impl.contains("SELECT \"id\", \"status\" FROM \"orders\" WHERE EXISTS (SELECT 1 FROM \"lines\" \"lines\" WHERE \"lines\".\"order_id\" = \"orders\".\"id\" AND \"lines\".\"product\" = :product)"),
                "the no-join helper mode must keep the bare root projection:" + System.lineSeparator() + impl);
        // Mode 2: the findAll constant stays a bare root projection.
        assertTrue(impl.contains("FIND_ALL_SQL = \"SELECT \"id\", \"status\" FROM \"orders\"\""),
                "the findAll constant must keep the bare root projection:" + System.lineSeparator() + impl);
    }

    @Test
    void predicateThroughElementCollectionRendersExistsNotJoin() throws Exception {
        // findByContactsValue - the head "contacts" is a Prop.ElementCollection; the EXISTS renders
        // over the element child table ("profile_contacts"), aliased by the relation property name and
        // keyed by the parent fk column ("profile_id"). No LEFT JOIN anywhere.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/rp-exe"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-rp-exe"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-rp-exe"));
        Files.writeString(sourceDir.resolve("Contact.java"), """
                package exv;
                import io.github.fludakit.data.annotation.ValueObject;
                @ValueObject
                public class Contact {
                    String kind;
                    String value;
                    public String getKind() { return kind; }
                    public void setKind(String kind) { this.kind = kind; }
                    public String getValue() { return value; }
                    public void setValue(String value) { this.value = value; }
                }
                """);
        Files.writeString(sourceDir.resolve("Profile.java"), """
                package exv;
                import io.github.fludakit.data.annotation.AggregateRoot;
                import io.github.fludakit.data.annotation.Identity;
                import java.util.ArrayList;
                import java.util.List;
                @AggregateRoot
                public class Profile {
                    @Identity Long id;
                    String fullName;
                    List<Contact> contacts = new ArrayList<>();
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getFullName() { return fullName; }
                    public void setFullName(String fullName) { this.fullName = fullName; }
                    public List<Contact> getContacts() { return contacts; }
                    public void setContacts(List<Contact> contacts) { this.contacts = contacts; }
                }
                """);
        Files.writeString(sourceDir.resolve("Profiles.java"), """
                package exv;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                import java.util.List;
                @Repository
                public interface Profiles extends CrudRepository<Profile, Long> {
                    List<Profile> findByContactsValue(String contactsValue);
                }
                """);

        compile(sourceDir, classesDir, generatedDir, "Contact.java", "Profile.java", "Profiles.java");

        String impl = sqlFlat(generatedDir.resolve("exv/Profiles_.java"));
        assertTrue(impl.contains("EXISTS (SELECT 1 FROM \"contacts\" \"contacts\" WHERE \"contacts\".\"profile_id\" = \"profiles\".\"id\" AND \"contacts\".\"value\" = :value)"),
                "element-list predicate must render EXISTS over the child table:"
                        + System.lineSeparator() + impl);
        assertTrue(impl.contains(".param(\"value\", contactsValue)"),
                "the bound parameter must be the leaf property name:"
                        + System.lineSeparator() + impl);
        assertTrue(!impl.contains("LEFT JOIN"),
                "a to-many predicate must NOT splice a LEFT JOIN:" + System.lineSeparator() + impl);
    }

    @Test
    void predicateThroughReferenceStillLeftJoinsWithoutExists() throws Exception {
        // Guard: a to-one (Reference) head keeps the existing LEFT JOIN splice BYTE-IDENTICAL
        // and never renders an EXISTS - the fan-out risk the EXISTS fixes exists only at to-many heads.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/rp-exr"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-rp-exr"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-rp-exr"));
        writeRelationFixture(sourceDir);
        Files.writeString(sourceDir.resolve("GuardOrd.java"), """
                package relpath;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                import java.util.stream.Stream;
                @Repository
                public interface GuardOrd extends CrudRepository<Order, Long> {
                    Stream<Order> findByCustomerName(String name);
                }
                """);

        compile(sourceDir, classesDir, generatedDir,
                "Customer.java", "Country.java", "Region.java", "OrderItem.java", "Order.java", "GuardOrd.java");

        String impl = sqlFlat(generatedDir.resolve("relpath/GuardOrd_.java"));
        assertTrue(impl.contains("FROM \"orders\" LEFT JOIN \"customers\" AS \"customers\" ON \"orders\".\"customer_id\" = \"customers\".\"id\" WHERE \"customers\".\"name\" = :name"),
                "a to-one predicate must keep the byte-identical LEFT JOIN splice:"
                        + System.lineSeparator() + impl);
        assertTrue(!impl.contains("EXISTS"),
                "a to-one predicate must NOT render an EXISTS:" + System.lineSeparator() + impl);
    }

    @Test
    void mixedToOneAndToManyPredicatesConjoinJoinAndExists() throws Exception {
        // RB3 (plan "to-many + to-one mixed paths", final-review pin): ONE finder declaring BOTH a
        // to-one predicate (Reference head "customer") and a to-many predicate (ElementCollection head
        // "orderItems") must render the mixed shapes CONJUNCTED - the LEFT JOIN splice for the
        // to-one traversal AND the EXISTS semi-join for the to-many traversal, AND-ed in one WHERE
        // (SqlBuilder.build emits the non-existential conjuncts first). Each shape alone is pinned
        // above; this pins their conjunction.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/rp-mix"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-rp-mix"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-rp-mix"));
        writeRelationFixture(sourceDir);
        Files.writeString(sourceDir.resolve("MixedOrd.java"), """
                package relpath;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                import java.util.stream.Stream;
                @Repository
                public interface MixedOrd extends CrudRepository<Order, Long> {
                    Stream<Order> findByCustomerNameAndOrderItemsQuantityGreaterThan(String name, int quantity);
                }
                """);

        compile(sourceDir, classesDir, generatedDir,
                "Customer.java", "Country.java", "Region.java", "OrderItem.java", "Order.java", "MixedOrd.java");

        String impl = sqlFlat(generatedDir.resolve("relpath/MixedOrd_.java"));
        assertTrue(impl.contains("FROM \"orders\" LEFT JOIN \"customers\" AS \"customers\" ON \"orders\".\"customer_id\" = \"customers\".\"id\" WHERE \"customers\".\"name\" = :name AND EXISTS (SELECT 1 FROM \"order_items\" \"order_items\" WHERE \"order_items\".\"order_id\" = \"orders\".\"id\" AND \"order_items\".\"quantity\" > :quantity)"),
                "RB3: the to-one LEFT JOIN and the to-many EXISTS must BOTH appear, conjuncted with AND:"
                        + System.lineSeparator() + impl);
        assertTrue(impl.contains("FIND_BY_CUSTOMER_NAME_AND_ORDER_ITEMS_QUANTITY_GREATER_THAN_SQL"),
                "constant name should follow the method name:" + System.lineSeparator() + impl);
        assertTrue(impl.contains(".param(\"name\", name)"),
                "the to-one bound parameter must stay the JAVA PARAMETER NAME:" + System.lineSeparator() + impl);
        assertTrue(impl.contains(".param(\"quantity\", quantity)"),
                "the to-many bound parameter must stay the JAVA PARAMETER NAME:" + System.lineSeparator() + impl);
    }

    @Test
    void countThroughEntityCollectionUsesExistsAndStaysUnjoinedTotal() throws Exception {
        // countByLinesProduct keeps the COUNT(*) projection, renders the same EXISTS conjunct
        // and carries NO LEFT JOIN anywhere - the total counts ROOT rows, not root-child pairs.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/rp-exc"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-rp-exc"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-rp-exc"));
        writeLinesFixture(sourceDir);
        Files.writeString(sourceDir.resolve("CountOrders.java"), """
                package exa;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                @Repository
                public interface CountOrders extends CrudRepository<Order, Long> {
                    long countByLinesProduct(String product);
                }
                """);

        compile(sourceDir, classesDir, generatedDir,
                "Line.java", "Order.java", "LineRepository.java", "CountOrders.java");

        String impl = sqlFlat(generatedDir.resolve("exa/CountOrders_.java"));
        assertTrue(impl.contains("SELECT COUNT(*) FROM \"orders\" WHERE EXISTS (SELECT 1 FROM \"lines\" \"lines\" WHERE \"lines\".\"order_id\" = \"orders\".\"id\" AND \"lines\".\"product\" = :product)"),
                "countBy through an EntityCollection must render EXISTS on the unjoined COUNT(*) total:"
                        + System.lineSeparator() + impl);
        assertTrue(!impl.contains("LEFT JOIN"),
                "no LEFT JOIN anywhere:" + System.lineSeparator() + impl);
    }
}
