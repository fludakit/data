package io.github.fludakit.data.processor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;

import static io.github.fludakit.data.processor.ProcessorHarness.bodyOf;
import static io.github.fludakit.data.processor.ProcessorHarness.compile;
import static io.github.fludakit.data.processor.ProcessorHarness.sqlFlat;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Characterization pins for the generated OFFSET-mode ({@code Page}) finder's two
 * {@code requestTotal()} branches.
 *
 * <p>{@code requestTotal() == true} has the real COUNT total, so it must stay exactly what it has
 * always been: {@code LIMIT == pageRequest.size()}, with {@code hasNext()} derived from that total at
 * the {@code SimplePage} level. {@code requestTotal() == false} has no COUNT to fall back on, so the
 * content query must overfetch one extra row (LIMIT size + 1), trim it off, and store the result as
 * {@code SimplePage}'s own {@code hasNext} flag — never recompute
 * {@code content.size() == pageRequest.size()} after the trim, which wrongly reports
 * {@code hasNext() == true} whenever the true last page happens to be exactly full.</p>
 */
class OffsetPageOverfetchEmissionTest {

    @TempDir
    Path workspace;

    @Test
    void offsetFinderBranchesOnRequestTotalForTheLimitValueAndTheHasNextSource() throws Exception {
        Path sourceDir = Files.createDirectories(workspace.resolve("src/ovfoff"));
        Path classesDir = Files.createDirectories(workspace.resolve("classes-ovfoff"));
        Path generatedDir = Files.createDirectories(workspace.resolve("generated-ovfoff"));

        Files.writeString(sourceDir.resolve("Widget.java"), """
                package ovfoff;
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
                package ovfoff;
                import jakarta.data.page.Page;
                import jakarta.data.page.PageRequest;
                import jakarta.data.repository.CrudRepository;
                import jakarta.data.repository.Repository;
                @Repository
                public interface Widgets extends CrudRepository<Widget, Long> {
                    Page<Widget> findByName(String name, PageRequest pageRequest);
                }
                """);

        compile(sourceDir, classesDir, generatedDir, "Widget.java", "Widgets.java");

        String impl = sqlFlat(generatedDir.resolve("ovfoff/Widgets_.java"));
        String body = bodyOf(impl, "public Page<Widget> findByName(String name, PageRequest pageRequest) {");

        assertTrue(body.contains("if (pageRequest.requestTotal()) {"),
                "the content fetch must branch on requestTotal(), the same runtime read the total already used:"
                        + System.lineSeparator() + body);
        assertTrue(body.contains("content = jdbcClient .sql(FIND_BY_NAME_SQL + \" LIMIT :limit OFFSET :offset\")"
                        + " .param(\"limit\", pageRequest.size()) .param(\"offset\", offset)"
                        + " .param(\"name\", name)"),
                "the requestTotal()==true branch must keep the unchanged LIMIT == pageRequest.size():"
                        + System.lineSeparator() + body);
        assertTrue(body.contains("content = jdbcClient .sql(FIND_BY_NAME_SQL + \" LIMIT :limit OFFSET :offset\")"
                        + " .param(\"limit\", pageRequest.size() + 1) .param(\"offset\", offset)"
                        + " .param(\"name\", name)"),
                "the requestTotal()==false branch must overfetch by one row:"
                        + System.lineSeparator() + body);
        assertTrue(body.contains("hasNext = content.size() > pageRequest.size();"),
                "the false branch must derive hasNext from the overfetched row count, not from the COUNT total:"
                        + System.lineSeparator() + body);
        assertTrue(body.contains("if (hasNext) { content = content.subList(0, pageRequest.size()); }"),
                "the extra row must be trimmed off before the page is built:"
                        + System.lineSeparator() + body);
        assertTrue(body.contains("return new SimplePage<>(pageRequest, content, hasNext, total);"),
                "the stored hasNext, not a recomputed content.size() == pageRequest.size(), must reach the page:"
                        + System.lineSeparator() + body);
    }
}
