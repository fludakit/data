package io.github.fludakit.data.processor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import javax.tools.Diagnostic;
import javax.tools.JavaFileObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;

import static io.github.fludakit.data.processor.ProcessorHarness.compileWithDiagnostics;
import static io.github.fludakit.data.processor.ProcessorHarness.runTask;
import static io.github.fludakit.data.processor.ProcessorHarness.sqlFlat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code -Afluda.sqlFormat} processor option: unset or {@code compact} must render the exact
 * single-line SQL the processor always emitted (no regression), {@code pretty} must turn on
 * {@link io.github.fludakit.data.sql.SqlFormatter}'s clause-per-line layout for every generated SQL
 * constant, and an unrecognized value must be a located build-time error rather than a silent
 * fallback.
 */
class SqlFormatOptionTest {

    @TempDir
    Path workspace;

    /** The compact-mode UPSERT pin shared by every scenario below (H2's MERGE ... KEY form). */
    private static final String UPSERT_PIN =
            "MERGE INTO \"items\" (\"id\", \"name\") KEY (\"id\") VALUES (:id, :name)";

    /**
     * The compact-mode CURSOR_FIND_BY_SQL pin for a local-sort cursor finder, sharing the fixture
     * {@code CursorSeekEmissionTest#cursorFinderOverLocalSortSeeksOverTheRenderedShell} already pins
     * for H2. This is the exact constant the prior wire-up left unformatted under pretty: unlike every
     * other constant in this class, {@code SqlBuilder#pagedSeekStatement} used to render it via direct
     * {@code SqlFragment.render(dialect)} calls, bypassing the SqlBuilder's own format field entirely.
     */
    private static final String CURSOR_FIND_BY_PIN =
            "CURSOR_FIND_BY_SQL = \"SELECT \"id\", \"name\" FROM \"widgets\" WHERE (:cursor0 IS NULL OR"
                    + " ((\"name\" > :cursor0))) ORDER BY \"name\" ASC\"";

    private void writeItemFixture(Path sourceDir, String pkg) throws Exception {
        Files.writeString(sourceDir.resolve("Item.java"), """
                package %s;
                import io.github.fludakit.data.annotation.Entity;
                import io.github.fludakit.data.annotation.Identity;
                @Entity
                public class Item {
                    @Identity Long id;
                    String name;
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getName() { return name; }
                    public void setName(String name) { this.name = name; }
                }
                """.formatted(pkg));
        Files.writeString(sourceDir.resolve("Items.java"), """
                package %s;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                @Repository
                public interface Items extends CrudRepository<Item, Long> { }
                """.formatted(pkg));
    }

    /**
     * A CursoredPage finder sorted by a local column, the exact fixture
     * {@code CursorSeekEmissionTest#cursorFinderOverLocalSortSeeksOverTheRenderedShell} pins in compact
     * mode: this is the scenario the prior wire-up's tests never exercised, since every test there used
     * a plain {@code CrudRepository} with no cursor-paged finder.
     */
    private void writeCursorFixture(Path sourceDir, String pkg) throws Exception {
        Files.writeString(sourceDir.resolve("Widget.java"), """
                package %s;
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
                """.formatted(pkg));
        Files.writeString(sourceDir.resolve("Widgets.java"), """
                package %s;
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
                """.formatted(pkg));
    }

    @Test
    void prettyOptionProducesClausePerLineSqlConstant() throws Exception {
        // Opt-in only: unrecognized/unset stays compact (single line); "pretty" must turn on
        // SqlFormatter's clause-per-line layout, confirmed here on the UPSERT constant, whose
        // clause keywords (MERGE INTO ... KEY (...) / VALUES (...)) span two lines once formatted.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/pretty"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-pretty"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-pretty"));
        writeItemFixture(sourceDir, "sfmtpretty");

        List<Diagnostic<? extends JavaFileObject>> diags = compileWithDiagnosticsOption(
                sourceDir, classesDir, generatedDir, "pretty", "Item.java", "Items.java");
        assertTrue(errorsOf(diags).isEmpty(), "pretty must compile without errors: " + errorsOf(diags));

        Path generatedFile = generatedDir.resolve("sfmtpretty/Items_.java");
        String raw = Files.readString(generatedFile);

        // The SQL is unchanged (sqlFlat folds whitespace back to the single-line logical value);
        // only its LAYOUT in the generated source changed.
        // sqlFlat does not join separate, +-concatenated string literals into one logical value, so
        // a clause-per-line initializer (multiple literals) is compared via upsertInitializerOf instead,
        // joining its literal pieces and normalizing whitespace the same way UPSERT_PIN is written.
        String joinedUpsertSql = joinConcatenatedLiterals(upsertInitializerOf(raw));
        assertTrue(joinedUpsertSql.contains(UPSERT_PIN),
                "pretty must render the SAME sql as compact, only reformatted:" + System.lineSeparator() + raw);

        // The UPSERT constant's own initializer must now span more than one physical line: the
        // VALUES clause — which compact renders on the same line as "KEY (...)" — opens its own line.
        String upsertInitializer = upsertInitializerOf(raw);
        assertTrue(upsertInitializer.contains("\n"),
                "pretty's UPSERT initializer must be multi-line (clause-per-line):"
                        + System.lineSeparator() + upsertInitializer);
        assertTrue(hasNewlineBetweenKeyAndValues(upsertInitializer),
                "VALUES must open its own line after KEY (...) in pretty mode:"
                        + System.lineSeparator() + upsertInitializer);
    }

    @Test
    void compactOptionAndUnsetOptionAreByteIdenticalToToday() throws Exception {
        // Unset (today's default, no -A flag at all) and the explicit "compact" value must render
        // the IDENTICAL single-line SQL that shipped before this option existed — strictly opt-in,
        // strictly additive. Both are compared against the same pin an existing test
        // (WriteEmissionTest#saveUpsertsInOneStatementWhenTheDialectHasAForm) already carries for H2.
        // Both compiles use the SAME package: sqlFlat's output embeds the package line, and the two
        // fixtures never share a classpath, so there is no collision risk from reusing it.
        Path unsetSourceDir = Files.createDirectories(workspace.resolve("src/unset"));
        Path unsetClassesDir = Files.createDirectories(workspace.resolve("classes-unset"));
        Path unsetGeneratedDir = Files.createDirectories(workspace.resolve("generated-unset"));
        writeItemFixture(unsetSourceDir, "sfmtsame");
        List<Diagnostic<? extends JavaFileObject>> unsetDiags = compileWithDiagnostics(
                unsetSourceDir, unsetClassesDir, unsetGeneratedDir, "Item.java", "Items.java");
        assertTrue(errorsOf(unsetDiags).isEmpty(), "unset must compile without errors: " + errorsOf(unsetDiags));
        Path unsetGeneratedFile = unsetGeneratedDir.resolve("sfmtsame/Items_.java");
        String unsetImpl = sqlFlat(unsetGeneratedFile);
        assertTrue(unsetImpl.contains("UPSERT = \"" + UPSERT_PIN + "\""),
                "unset must be byte-identical to today's compact pin:" + System.lineSeparator() + unsetImpl);
        assertFalse(hasNewlineBetweenKeyAndValues(upsertInitializerOf(Files.readString(unsetGeneratedFile))),
                "unset must stay single-line — no clause-per-line layout");

        Path compactSourceDir = Files.createDirectories(workspace.resolve("src/compact"));
        Path compactClassesDir = Files.createDirectories(workspace.resolve("classes-compact"));
        Path compactGeneratedDir = Files.createDirectories(workspace.resolve("generated-compact"));
        writeItemFixture(compactSourceDir, "sfmtsame");
        List<Diagnostic<? extends JavaFileObject>> compactDiags = compileWithDiagnosticsOption(
                compactSourceDir, compactClassesDir, compactGeneratedDir, "compact", "Item.java", "Items.java");
        assertTrue(errorsOf(compactDiags).isEmpty(), "compact must compile without errors: " + errorsOf(compactDiags));
        Path compactGeneratedFile = compactGeneratedDir.resolve("sfmtsame/Items_.java");
        String compactImpl = sqlFlat(compactGeneratedFile);
        assertEquals(unsetImpl, compactImpl, "explicit \"compact\" must match the unset default exactly");
        assertFalse(hasNewlineBetweenKeyAndValues(upsertInitializerOf(Files.readString(compactGeneratedFile))),
                "explicit compact must stay single-line — no clause-per-line layout");
    }

    @Test
    void unrecognizedSqlFormatValueIsALocatedBuildError() throws Exception {
        // AGENTS.md prefers a located diagnostic over silent wrong behaviour: an unrecognized value
        // (typo, wrong case, trailing space — anything that is not "pretty"/"compact"/unset) must
        // fail the build with a clear message, not silently fall back to compact.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/badformat"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-badformat"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-badformat"));
        writeItemFixture(sourceDir, "sfmtbad");

        ProcessorHarness.TaskResult result = runTask(sourceDir, classesDir, generatedDir,
                List.of("-Afluda.sqlFormat=xml"), "Item.java", "Items.java");

        assertFalse(result.success(), "an unrecognized fluda.sqlFormat value must fail the build");
        String messages = result.diagnostics().stream()
                .filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
                .map(d -> d.getMessage(null))
                .collect(Collectors.joining(System.lineSeparator()));
        assertTrue(messages.contains("fluda.sqlFormat must be"),
                "the error must name the bad option clearly:" + System.lineSeparator() + messages);
    }

    @Test
    void prettyOptionFormatsTheCursorConstantToo() throws Exception {
        // The exact gap the prior wire-up left open: SqlBuilder#pagedSeekStatement rendered via direct
        // SqlFragment.render(dialect) calls, bypassing the SqlBuilder's own format field entirely, so a
        // cursor-paged finder's CURSOR_... constant stayed compact even under pretty while every other
        // generated SQL constant (the UPSERT test above) already honoured the option.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/cursorpretty"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-cursorpretty"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-cursorpretty"));
        writeCursorFixture(sourceDir, "sfmtcursorpretty");

        List<Diagnostic<? extends JavaFileObject>> diags = compileWithDiagnosticsOption(
                sourceDir, classesDir, generatedDir, "pretty", "Widget.java", "Widgets.java");
        assertTrue(errorsOf(diags).isEmpty(), "pretty must compile without errors: " + errorsOf(diags));

        Path generatedFile = generatedDir.resolve("sfmtcursorpretty/Widgets_.java");
        String raw = Files.readString(generatedFile);

        // sqlFlat does not join separate, +-concatenated string literals into one logical value
        // (see compactOptionAndUnsetOptionAreByteIdenticalToToday's note); join this constant's own
        // literal pieces the same way the UPSERT check above does, then wrap it the same way
        // CURSOR_FIND_BY_PIN already is (it is written to match sqlFlat's single-literal compact
        // output, "FIELD = "<sql>"", which joinConcatenatedLiterals alone does not reproduce since it
        // only returns the sql text inside the quotes, not the surrounding "FIELD = \"...\"" wrapper).
        String joinedCursorSql = "CURSOR_FIND_BY_SQL = \""
                + joinConcatenatedLiterals(fieldInitializerOf(raw, "CURSOR_FIND_BY_SQL")) + "\"";
        assertTrue(joinedCursorSql.contains(CURSOR_FIND_BY_PIN),
                "pretty must render the SAME cursor seek SQL as compact, only reformatted:"
                        + System.lineSeparator() + raw);

        // Before the fix this initializer is the plain single-line literal JavaPoet renders for an
        // unformatted constant, so this assertion is exactly the one that fails today.
        String cursorInitializer = fieldInitializerOf(raw, "CURSOR_FIND_BY_SQL");
        assertTrue(cursorInitializer.contains("\n"),
                "pretty's CURSOR_FIND_BY_SQL initializer must be multi-line (clause-per-line):"
                        + System.lineSeparator() + cursorInitializer);
        assertTrue(hasNewlineBetweenWhereAndOrderBy(cursorInitializer),
                "ORDER BY must open its own line after WHERE in pretty mode:"
                        + System.lineSeparator() + cursorInitializer);
    }

    @Test
    void compactCursorConstantStaysSingleLine() throws Exception {
        // The baseline the fix must not disturb: unset keeps the exact single-line SQL
        // CursorSeekEmissionTest already pins for this fixture under H2.
        Path sourceDir = Files.createDirectories(workspace.resolve("src/cursorcompact"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-cursorcompact"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-cursorcompact"));
        writeCursorFixture(sourceDir, "sfmtcursorcompact");

        List<Diagnostic<? extends JavaFileObject>> diags = compileWithDiagnostics(
                sourceDir, classesDir, generatedDir, "Widget.java", "Widgets.java");
        assertTrue(errorsOf(diags).isEmpty(), "compact must compile without errors: " + errorsOf(diags));

        Path generatedFile = generatedDir.resolve("sfmtcursorcompact/Widgets_.java");
        String impl = sqlFlat(generatedFile);
        assertTrue(impl.contains(CURSOR_FIND_BY_PIN),
                "compact must stay byte-identical to today's pin:" + System.lineSeparator() + impl);
        assertFalse(fieldInitializerOf(Files.readString(generatedFile), "CURSOR_FIND_BY_SQL").contains("\n"),
                "compact must stay single-line — no clause-per-line layout");
    }

    // ── helpers ─────────────────────────────────────────────────────────

    /**
     * The UPSERT field's own initializer text, from {@code UPSERT = } up to (excluding) its closing
     * {@code ;} — whether JavaPoet rendered it as a plain quoted literal (compact, single line) or a
     * text block (pretty, multi-line; a text block's embedded quotes are NOT backslash-escaped, so
     * callers must not depend on that escaping).
     */
    private static String upsertInitializerOf(String raw) {
        int upsertStart = raw.indexOf("UPSERT = ");
        assertTrue(upsertStart >= 0, "no UPSERT constant found:" + System.lineSeparator() + raw);
        int upsertEnd = raw.indexOf(";", upsertStart);
        return raw.substring(upsertStart, upsertEnd);
    }

    /** Whether the UPSERT initializer opens a new line between its {@code KEY (} and {@code VALUES} clauses. */
    private static boolean hasNewlineBetweenKeyAndValues(String upsertInitializer) {
        int keyIdx = upsertInitializer.indexOf("KEY (");
        int valuesIdx = upsertInitializer.indexOf("VALUES", keyIdx);
        assertTrue(keyIdx >= 0 && valuesIdx > keyIdx,
                "expected both KEY and VALUES in the UPSERT initializer:" + System.lineSeparator() + upsertInitializer);
        return upsertInitializer.substring(keyIdx, valuesIdx).contains("\n");
    }

    /**
     * A named field's own initializer text, from {@code <fieldName> = } up to (excluding) its closing
     * {@code ;} — the generic form of {@link #upsertInitializerOf} for a constant other than UPSERT.
     */
    private static String fieldInitializerOf(String raw, String fieldName) {
        int start = raw.indexOf(fieldName + " = ");
        assertTrue(start >= 0, "no " + fieldName + " constant found:" + System.lineSeparator() + raw);
        int end = raw.indexOf(";", start);
        return raw.substring(start, end);
    }

    /** Whether the initializer opens a new line between its {@code WHERE} and {@code ORDER BY} clauses. */
    private static boolean hasNewlineBetweenWhereAndOrderBy(String initializer) {
        int whereIdx = initializer.indexOf("WHERE");
        int orderByIdx = initializer.indexOf("ORDER", whereIdx);
        assertTrue(whereIdx >= 0 && orderByIdx > whereIdx,
                "expected both WHERE and ORDER BY in the initializer:" + System.lineSeparator() + initializer);
        return initializer.substring(whereIdx, orderByIdx).contains("\n");
    }

    private static List<Diagnostic<? extends JavaFileObject>> errorsOf(
            List<Diagnostic<? extends JavaFileObject>> diagnostics) {
        return diagnostics.stream().filter(d -> d.getKind() == Diagnostic.Kind.ERROR).collect(Collectors.toList());
    }

    private static List<Diagnostic<? extends JavaFileObject>> compileWithDiagnosticsOption(
            Path sourceDir, Path classesDir, Path generatedDir, String sqlFormat, String... fileNames)
            throws Exception {
        ProcessorHarness.TaskResult result = runTask(sourceDir, classesDir, generatedDir,
                List.of("-Afluda.sqlFormat=" + sqlFormat), fileNames);
        assertTrue(result.success(), "Annotation processing failed: " + errorsOf(result.diagnostics()));
        return result.diagnostics();
    }

    
    /**
     * Joins a field initializer's {@code +}-concatenated Java string literals (as returned by
     * {@link #upsertInitializerOf}/{@link #fieldInitializerOf}) into one logical SQL string,
     * unescaping {@code \"} and dropping the literal {@code \n} some literals end with for source
     * readability (it is not part of the rendered SQL), then folding whitespace to single spaces —
     * the same normalization {@code UPSERT_PIN} and its siblings are written against. Unlike
     * {@code sqlFlat}, which treats each {@code "..."} literal independently, this joins every
     * literal in the initializer first, so a clause-per-line (pretty) initializer compares equal
     * to its single-line (compact) counterpart.
     */
    private static String joinConcatenatedLiterals(String initializer) {
        StringBuilder sql = new StringBuilder();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(initializer);
        while (m.find()) {
            sql.append(m.group(1).replace("\\n", " ").replace("\\\"", "\""));
        }
        return sql.toString().replaceAll("\\s+", " ").trim();
    }
}
