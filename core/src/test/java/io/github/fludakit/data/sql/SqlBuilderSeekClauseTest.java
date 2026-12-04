package io.github.fludakit.data.sql;

import io.github.fludakit.data.metadata.TypeDefinition;
import io.github.fludakit.data.query.Connector;
import io.github.fludakit.data.query.LikePattern;
import io.github.fludakit.data.query.Operator;
import io.github.fludakit.data.query.Order;
import io.github.fludakit.data.query.ParamBinding;
import io.github.fludakit.data.query.Predicate;
import io.github.fludakit.data.query.QueryDefinition;
import io.github.fludakit.data.query.ResultKind;
import io.github.fludakit.data.query.Window;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Locks the keyset (cursor) seek expansion rendered by {@link SqlBuilder#pagedSeekStatement} — the
 * full statement a cursor-paged read assembles: the shell, the null-guarded seek predicate, the
 * shared ORDER BY, and (for a to-many sort) the derived-table wrap.
 */
class SqlBuilderSeekClauseTest {

    /** The seek assembly never reads the type model; any mapped entity will do. */
    private static final TypeDefinition WIDGET = new TypeDefinition.Entity(
            "demo.Widget", "widget",
            new TypeDefinition.Prop.Id("id", "Long", "id"),
            null, List.of(), List.of(), List.of(), List.of(), List.of());

    /** The window's bind names for a method without criteria: every default name is free. */
    private static final Window.ParameterNames FREE = Window.ParameterNames.of(List.of());

    /** An order with a status, the root of the to-many cursor shell; its lines live in {@code lines}. */
    private static final TypeDefinition ORDERS = new TypeDefinition.Entity(
            "demo.Order", "orders",
            new TypeDefinition.Prop.Id("id", "Long", "id"),
            null,
            List.of(new TypeDefinition.Prop.Scalar("status", "String", "status", true)),
            List.of(), List.of(), List.of(), List.of());

    /** The grouped to-many cursor shell over {@link #ORDERS} sorted by its lines' product, split at the WHERE. */
    private static final String ORDERS_SELECT = "SELECT \"orders\".\"id\", \"orders\".\"status\","
            + " MIN(\"lines_\".\"product\") AS \"agg_0\" FROM \"orders\""
            + " LEFT JOIN \"lines\" AS \"lines_\" ON \"orders\".\"id\" = \"lines_\".\"order_id\"";
    private static final String ORDERS_GROUP_BY = " GROUP BY \"orders\".\"id\", \"orders\".\"status\"";

    private static SqlBuilder builder() {
        return new SqlBuilder(WIDGET);
    }

    /** Same entity, but {@link SqlFormat#PRETTY}: pagedSeekStatement must apply the SAME shared format
     * helper every other SqlBuilder method already goes through, not stay compact regardless of it. */
    private static SqlBuilder prettyBuilder() {
        return new SqlBuilder(WIDGET).format(SqlFormat.PRETTY);
    }

    /** {@code SELECT projection FROM "widget"} with {@code where}, each conjunct joined by its own connector. */
    private static SqlFragment.Query widget(String projection, SqlFragment.Conjunct... where) {
        SqlFragment.Query.Builder shell = SqlFragment.Query.builder().table("widget").projection(projection);
        for (SqlFragment.Conjunct conjunct : where) {
            shell.where(conjunct);
        }
        return shell.build();
    }

    /** A conjunct joined to the one before it with AND. */
    private static SqlFragment.Conjunct and(String sql) {
        return new SqlFragment.Conjunct(sql, false);
    }

    /** A conjunct joined to the one before it with OR. */
    private static SqlFragment.Conjunct or(String sql) {
        return new SqlFragment.Conjunct(sql, true);
    }

    /** The forward seek statement over {@code shell} keyed and ordered by the id alone. */
    private static String byIdSeek(SqlFragment shell) {
        return builder().pagedSeekStatement(shell, List.of("\"id\""), List.of(true), true, List.of("\"id\""),
                null, null, FREE);
    }

    private static String seek(List<String> terms, List<Boolean> ascending, boolean forward) {
        return SeekClause.render(terms, ascending, forward, FREE);
    }

    /** The to-many cursor shell over {@link #ORDERS} for an unordered, unpaged read with {@code predicates}. */
    private static SqlBuilder.CursorProjection ordersByLineProduct(List<Predicate> predicates) {
        QueryDefinition.Read read = new QueryDefinition.Read(ResultKind.LIST, predicates, List.of(), false,
                Order.None.INSTANCE, Window.None.unpaged());
        return new SqlBuilder(ORDERS).cursorSortProjection(read, "lines", "order_id", "lines_",
                List.of(new SqlBuilder.ToManySort("lines", "order_id", "product", true)));
    }

    /** The seek statement over the aggregate of {@link #ordersByLineProduct} and the root-id tie-breaker. */
    private static String ordersSeek(SqlFragment shell) {
        String aggregate = "MIN(\"lines_\".\"product\")";
        return builder().pagedSeekStatement(shell, List.of(aggregate, "\"orders\".\"id\""),
                List.of(true, true), true, List.of("\"agg_0\"", "\"orders\".\"id\""), List.of(aggregate),
                "\"orders\"", FREE);
    }

    @Test
    void pagedSeekStatementJoinsShellSeekAndOrderByWithNoLimit() {
        // The seek statement is assembled in core: shell + connector + null-guarded seek + ORDER BY,
        // ending at ORDER BY with NO limit clause (the runtime splices the literal LIMIT for the extra row).
        String next = builder().pagedSeekStatement(widget("\"id\", \"name\""),
                List.of("\"name\""), List.of(true), true, List.of("\"name\""), null, null, FREE);
        assertThat(next).isEqualTo(
                "SELECT \"id\", \"name\" FROM \"widget\" WHERE (:cursor0 IS NULL OR ((\"name\" > :cursor0)))"
                        + " ORDER BY \"name\" ASC");
        // No baked limit fragment: the statement ends on a token, not whitespace, so it can format.
        assertThat(next).endsWith("ASC");
        assertThat(next).doesNotContain("LIMIT");
    }

    @Test
    void pagedSeekStatementAndsTheSeekOntoAShellThatAlreadyHasWhere() {
        String prev = builder().pagedSeekStatement(widget("\"id\"", and("\"id\" > 0")),
                List.of("\"name\""), List.of(true), false, List.of("\"name\""), null, null, FREE);
        assertThat(prev).isEqualTo("SELECT \"id\" FROM \"widget\" WHERE \"id\" > 0"
                + " AND (:cursor0 IS NULL OR ((\"name\" < :cursor0))) ORDER BY \"name\" ASC");
    }

    @Test
    void pagedSeekStatementSeeksNothingWithoutTerms() {
        assertThat(builder().pagedSeekStatement(widget("\"id\", \"name\""),
                List.of(), List.of(), true, List.of(), null, null, FREE))
                .isEqualTo("SELECT \"id\", \"name\" FROM \"widget\"");
        // Nothing is ANDed after the criteria, so an OR stays ungrouped
        assertThat(builder().pagedSeekStatement(widget("\"id\"", and("\"name\" = :name"), or("\"tag\" = :tag")),
                List.of(), List.of(), true, List.of(), null, null, FREE))
                .isEqualTo("SELECT \"id\" FROM \"widget\" WHERE \"name\" = :name OR \"tag\" = :tag");
    }

    @Test
    void pagedSeekStatementGroupsOrJoinedCriteriaBeforeAndingTheSeek() {
        // AND binds tighter than OR: the seek used to be appended as "a OR b AND (seek)", so it narrowed the last
        // disjunct only and every row matching an earlier one came back on every page. The criteria become one
        // parenthesised conjunct, keeping their own precedence inside it (a AND b OR c is (a AND b) OR c).
        String seek = " AND (:cursor0 IS NULL OR ((\"id\" > :cursor0))) ORDER BY \"id\" ASC";
        assertThat(byIdSeek(widget("\"id\"", and("\"name\" = :name"), or("\"tag\" = :tag"))))
                .isEqualTo("SELECT \"id\" FROM \"widget\" WHERE (\"name\" = :name OR \"tag\" = :tag)" + seek);
        assertThat(byIdSeek(widget("\"id\"", and("\"name\" = :name"), and("\"tag\" = :tag"), or("\"id\" = :id"))))
                .isEqualTo("SELECT \"id\" FROM \"widget\""
                        + " WHERE (\"name\" = :name AND \"tag\" = :tag OR \"id\" = :id)" + seek);
    }

    @Test
    void pagedSeekStatementAndsTheSeekOntoAndOnlyCriteriaUngrouped() {
        // Without an OR the statement keeps exactly the text it had: no parentheses are added.
        String seek = " AND (:cursor0 IS NULL OR ((\"id\" > :cursor0))) ORDER BY \"id\" ASC";
        assertThat(byIdSeek(widget("\"id\"", and("\"name\" = :name"), and("\"tag\" = :tag"))))
                .isEqualTo("SELECT \"id\" FROM \"widget\" WHERE \"name\" = :name AND \"tag\" = :tag" + seek);
        assertThat(byIdSeek(widget("\"id\"", and("\"name\" = :name"))))
                .isEqualTo("SELECT \"id\" FROM \"widget\" WHERE \"name\" = :name" + seek);
    }

    @Test
    void pagedSeekStatementNeedsAStructuredShellToAndTheSeekOnto() {
        assertThatThrownBy(() -> byIdSeek(new SqlFragment.Opaque("SELECT \"id\" FROM \"widget\" WHERE \"id\" > 0")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("structured shell");
    }

    @Test
    void singleKeyUsesTheDirectionOperator() {
        assertThat(seek(List.of("\"name\""), List.of(true), true))
                .isEqualTo("((\"name\" > :cursor0))");
        assertThat(seek(List.of("\"name\""), List.of(true), false))
                .isEqualTo("((\"name\" < :cursor0))");
        assertThat(seek(List.of("\"name\""), List.of(false), true))
                .isEqualTo("((\"name\" < :cursor0))");
    }

    @Test
    void precedingKeysCompareWithEqualityNotTheDirectionOperator() {
        // Regression: every key used to take the direction operator, so the second disjunct
        // ("name" > :c0 AND ...) was a subset of the first ("name" > :c0) and the predicate
        // degenerated to a single-key seek — every row sharing the leading key was unreachable
        // from page two onward.
        assertThat(seek(List.of("\"name\"", "\"id\""), List.of(true, false), true))
                .isEqualTo("((\"name\" > :cursor0)"
                        + " OR ((\"name\" = :cursor0 OR (\"name\" IS NULL AND :cursor0 IS NULL))"
                        + " AND \"id\" < :cursor1))");
    }

    @Test
    void backwardPagingInvertsOnlyTheTrailingKey() {
        assertThat(seek(List.of("\"name\"", "\"id\""), List.of(true, true), false))
                .isEqualTo("((\"name\" < :cursor0)"
                        + " OR ((\"name\" = :cursor0 OR (\"name\" IS NULL AND :cursor0 IS NULL))"
                        + " AND \"id\" < :cursor1))");
    }

    @Test
    void compositeKeyExpandsOneDisjunctPerKey() {
        // Each disjunct pins the preceding keys with = and advances on its own key, so the trailing
        // key of disjunct i is the only term carrying the direction operator.
        assertThat(seek(List.of("\"a\"", "\"b\"", "\"c\""), List.of(true, true, true), true))
                .isEqualTo("((\"a\" > :cursor0)"
                        + " OR ((\"a\" = :cursor0 OR (\"a\" IS NULL AND :cursor0 IS NULL))"
                        + " AND \"b\" > :cursor1)"
                        + " OR ((\"a\" = :cursor0 OR (\"a\" IS NULL AND :cursor0 IS NULL))"
                        + " AND (\"b\" = :cursor1 OR (\"b\" IS NULL AND :cursor1 IS NULL))"
                        + " AND \"c\" > :cursor2))");
    }

    @Test
    void nullSafeEqualityGuardsNullCursorKeys() {
        // A cursor key is legitimately null (an empty or all-null to-many list reduces to a null
        // edge); "t = NULL" is UNKNOWN, so a preceding key must also match on IS NULL.
        assertThat(seek(List.of("\"name\"", "\"id\""), List.of(true, true), true))
                .contains("\"name\" = :cursor0 OR (\"name\" IS NULL AND :cursor0 IS NULL)");
    }

    @Test
    void relationSortedTermsAreSplicedVerbatim() {
        String aggregate = "(SELECT MAX(\"i\".\"quantity\") FROM \"order_item\" \"i\""
                + " WHERE \"i\".\"order_id\" = \"order\".\"id\")";
        assertThat(seek(List.of(aggregate, "\"order\".\"id\""), List.of(true, true), true))
                .isEqualTo("((" + aggregate + " > :cursor0)"
                        + " OR ((" + aggregate + " = :cursor0 OR (" + aggregate
                        + " IS NULL AND :cursor0 IS NULL))"
                        + " AND \"order\".\"id\" > :cursor1))");
    }

    @Test
    void mismatchedDirectionsAndEmptyKeysAreRejected() {
        assertThatThrownBy(() -> seek(List.of("\"name\"", "\"id\""), List.of(true), true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("one direction per key");

        assertThatThrownBy(() -> seek(List.of(), List.of(), true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at least one cursor key");
    }

    @Test
    void pagedSeekStatementWrapsToManyAggregateSeeksInADerivedTable() {
        // The to-many shape: the seek compares an aggregate subquery, so the statement wraps the
        // shell in a derived table and re-points the aggregate + root-qualified terms at the inner alias.
        String shell = "SELECT \"id\", \"status\" FROM \"orders\""
                + " LEFT JOIN \"lines\" AS lines_ ON lines_.\"order_id\" = \"orders\".\"id\"";
        String aggregate = "(SELECT MIN(\"lines_.\"product\") FROM \"lines\" \"lines\""
                + " WHERE \"lines\".\"order_id\" = \"orders\".\"id\")";
        String stmt = builder().pagedSeekStatement(new SqlFragment.Opaque(shell),
                List.of(aggregate, "\"orders\".\"id\""), List.of(true, true), true,
                List.of("\"agg_0\"", "\"orders\".\"id\""), List.of(aggregate), "\"orders\"", FREE);
        assertThat(stmt).isEqualTo("SELECT inner_.* FROM (" + shell + ") AS inner_"
                + " WHERE (:cursor0 IS NULL OR ((inner_.\"agg_0\" > :cursor0)"
                + " OR ((inner_.\"agg_0\" = :cursor0 OR (inner_.\"agg_0\" IS NULL AND :cursor0 IS NULL))"
                + " AND inner_.\"id\" > :cursor1)))"
                + " ORDER BY inner_.\"agg_0\" ASC, inner_.\"id\" ASC");
    }

    @Test
    void cursorSortProjectionFiltersTheRootRowsInsideTheShellBeforeTheGroupBy() {
        // The criteria filter the roots ahead of the GROUP BY, qualified as the joined child may share a column;
        // without criteria the shell is the bare LEFT JOIN + GROUP BY. The shell used to drop the criteria.
        SqlBuilder.CursorProjection filtered = ordersByLineProduct(
                List.of(Predicate.of("status", Operator.EQ, "status")));
        assertThat(filtered.shell().render(H2Dialect.INSTANCE))
                .isEqualTo(ORDERS_SELECT + " WHERE \"orders\".\"status\" = :status" + ORDERS_GROUP_BY);
        assertThat(filtered.orderByTerms()).containsExactly("\"agg_0\"");
        assertThat(filtered.seekTerms()).containsExactly("MIN(\"lines_\".\"product\")");
        assertThat(ordersByLineProduct(List.of()).shell().render(H2Dialect.INSTANCE))
                .isEqualTo(ORDERS_SELECT + ORDERS_GROUP_BY);
    }

    @Test
    void pagedSeekStatementSeeksAWrappedShellInTheDerivedTablesOwnWhere() {
        // The aggregate aliases exist only outside the grouped shell, so the seek opens the derived table's own
        // WHERE whether or not the shell has one: it used to append " AND (...)" right after "AS inner_".
        String seek = " WHERE (:cursor0 IS NULL OR ((inner_.\"agg_0\" > :cursor0)"
                + " OR ((inner_.\"agg_0\" = :cursor0 OR (inner_.\"agg_0\" IS NULL AND :cursor0 IS NULL))"
                + " AND inner_.\"id\" > :cursor1)))"
                + " ORDER BY inner_.\"agg_0\" ASC, inner_.\"id\" ASC";
        String filtered = ORDERS_SELECT + " WHERE \"orders\".\"status\" = :status" + ORDERS_GROUP_BY;
        assertThat(ordersSeek(ordersByLineProduct(List.of(Predicate.of("status", Operator.EQ, "status"))).shell()))
                .isEqualTo("SELECT inner_.* FROM (" + filtered + ") AS inner_" + seek);
        String unfiltered = ORDERS_SELECT + ORDERS_GROUP_BY;
        assertThat(ordersSeek(ordersByLineProduct(List.of()).shell()))
                .isEqualTo("SELECT inner_.* FROM (" + unfiltered + ") AS inner_" + seek);
        // Nothing is ANDed onto the grouped shell's own WHERE, so its OR filters the roots ungrouped
        String either = ORDERS_SELECT + " WHERE \"orders\".\"status\" = :status OR \"orders\".\"status\" = :other"
                + ORDERS_GROUP_BY;
        assertThat(ordersSeek(ordersByLineProduct(List.of(Predicate.of("status", Operator.EQ, "status"),
                Predicate.of("status", Operator.EQ, "other", Connector.OR, false))).shell()))
                .isEqualTo("SELECT inner_.* FROM (" + either + ") AS inner_" + seek);
    }

    @Test
    void cursorSortProjectionComputesASecondToManySortInsideTheShell() {
        // Sorted by the tags, another child table, and then by the joined lines: the tags become the shell's
        // first aggregate column, a subquery correlated with the grouped root row, so the derived table's seek and
        // ORDER BY name inner_ aliases only. The tags subquery used to be compared outside the derived table,
        // where "orders" is not in scope, and the shell aggregated the lines alone.
        QueryDefinition.Read read = new QueryDefinition.Read(ResultKind.LIST, List.of(), List.of(), false,
                Order.None.INSTANCE, Window.None.unpaged());
        SqlBuilder.CursorProjection projection = new SqlBuilder(ORDERS).cursorSortProjection(read, "lines",
                "order_id", "lines_", List.of(new SqlBuilder.ToManySort("tags", "order_id", "label", false),
                        new SqlBuilder.ToManySort("lines", "order_id", "product", true)));
        String tags = "(SELECT MAX(\"tags\".\"label\") FROM \"tags\""
                + " WHERE \"tags\".\"order_id\" = \"orders\".\"id\")";
        String lines = "MIN(\"lines_\".\"product\")";
        String shell = "SELECT \"orders\".\"id\", \"orders\".\"status\", " + tags + " AS \"agg_0\", "
                + lines + " AS \"agg_1\" FROM \"orders\""
                + " LEFT JOIN \"lines\" AS \"lines_\" ON \"orders\".\"id\" = \"lines_\".\"order_id\""
                + ORDERS_GROUP_BY;
        assertThat(projection.shell().render(H2Dialect.INSTANCE)).isEqualTo(shell);
        assertThat(projection.orderByTerms()).containsExactly("\"agg_0\"", "\"agg_1\"");
        assertThat(projection.seekTerms()).containsExactly(tags, lines);

        String stmt = builder().pagedSeekStatement(projection.shell(), List.of(tags, lines, "\"orders\".\"id\""),
                List.of(false, true, true), true, List.of("\"agg_0\"", "\"agg_1\"", "\"orders\".\"id\""),
                projection.seekTerms(), "\"orders\"", FREE);
        assertThat(stmt).isEqualTo("SELECT inner_.* FROM (" + shell + ") AS inner_"
                + " WHERE (:cursor0 IS NULL OR ((inner_.\"agg_0\" < :cursor0)"
                + " OR ((inner_.\"agg_0\" = :cursor0 OR (inner_.\"agg_0\" IS NULL AND :cursor0 IS NULL))"
                + " AND inner_.\"agg_1\" > :cursor1)"
                + " OR ((inner_.\"agg_0\" = :cursor0 OR (inner_.\"agg_0\" IS NULL AND :cursor0 IS NULL))"
                + " AND (inner_.\"agg_1\" = :cursor1 OR (inner_.\"agg_1\" IS NULL AND :cursor1 IS NULL))"
                + " AND inner_.\"id\" > :cursor2)))"
                + " ORDER BY inner_.\"agg_0\" DESC, inner_.\"agg_1\" ASC, inner_.\"id\" ASC");
    }

    @Test
    void pagedSeekStatementSkipsTheWrapForLocalKeySeeks() {
        String stmt = builder().pagedSeekStatement(widget("\"id\", \"name\""),
                List.of("\"name\""), List.of(true), true, List.of("\"name\""), null, null, FREE);
        assertThat(stmt).doesNotContain("inner_");
        assertThat(stmt).doesNotContain("FROM (");
    }

    @Test
    void pagedSeekStatementAliasesAggregatesByContentNotPosition() {
        // A simple local key sorting BEFORE a to-many aggregate must not be mistaken for the aggregate:
        // the aggregate still aliases to inner_.agg_0 (its seek term matches the aggregate expression),
        // not by position; the bare local key stays unqualified in the outer derived table.
        String shell = "SELECT \"orders\".\"status\", MIN(lines_.\"product\") AS \"agg_0\""
                + " FROM \"orders\" LEFT JOIN \"lines\" AS lines_ ON lines_.\"order_id\" = \"orders\".\"id\""
                + " GROUP BY \"orders\".\"status\"";
        String aggregate = "MIN(lines_.\"product\")";
        String stmt = builder().pagedSeekStatement(new SqlFragment.Opaque(shell),
                List.of("\"status\"", aggregate, "\"orders\".\"id\""), List.of(true, true, true), true,
                List.of("\"status\"", "\"agg_0\"", "\"orders\".\"id\""), List.of(aggregate), "\"orders\"", FREE);
        assertThat(stmt)
                .contains("inner_.\"agg_0\" > :cursor1")
                .contains(" ORDER BY \"status\" ASC, inner_.\"agg_0\" ASC, inner_.\"id\" ASC");
    }

    @Test
    void cursorKeysStepAsideForACriterionOfTheSameName() {
        // A criterion already bound as :cursor0 keeps that name: the first cursor key, its null guard
        // included, is bound as :_cursor0 so neither value overwrites the other. A free key keeps its name.
        Window.ParameterNames names = Window.ParameterNames.of(
                List.of(new ParamBinding(0, "cursor0", LikePattern.NONE)));
        String shell = "SELECT \"id\", \"cursor0\" FROM \"widget\" WHERE \"cursor0\" = :cursor0";
        String stmt = builder().pagedSeekStatement(widget("\"id\", \"cursor0\"", and("\"cursor0\" = :cursor0")),
                List.of("\"name\"", "\"id\""), List.of(true, true), true, List.of("\"name\"", "\"id\""), null, null,
                names);
        assertThat(stmt).isEqualTo(shell + " AND (:_cursor0 IS NULL OR ((\"name\" > :_cursor0)"
                + " OR ((\"name\" = :_cursor0 OR (\"name\" IS NULL AND :_cursor0 IS NULL))"
                + " AND \"id\" > :cursor1))) ORDER BY \"name\" ASC, \"id\" ASC");
    }

    @Test
    void pagedSeekStatementAppliesPrettyFormatToTheUnwrappedBranch() {
        // The plain seek-onto-criteria branch (no to-many aggregate) must go through the same
        // shared format helper every other SqlBuilder method already applies, not stay compact
        // regardless of the SqlBuilder's own format field.
        String stmt = prettyBuilder().pagedSeekStatement(widget("\"id\", \"name\""),
                List.of("\"name\""), List.of(true), true, List.of("\"name\""), null, null, FREE);
        assertThat(stmt).isEqualTo("SELECT \"id\", \"name\"\n"
                + "FROM \"widget\"\n"
                + "WHERE (:cursor0 IS NULL OR ((\"name\" > :cursor0)))\n"
                + "ORDER BY \"name\" ASC");
    }

    @Test
    void pagedSeekStatementAppliesPrettyFormatToTheDerivedTableBranch() {
        // The to-many derived-table wrap is the exact gap this closes: it used to call
        // shell.render(dialect) directly, bypassing the SqlBuilder's own format field entirely,
        // so the CURSOR_... constant stayed compact even under SqlFormat.PRETTY.
        String shell = "SELECT \"id\", \"status\" FROM \"orders\""
                + " LEFT JOIN \"lines\" AS lines_ ON lines_.\"order_id\" = \"orders\".\"id\"";
        String aggregate = "(SELECT MIN(\"lines_.\"product\") FROM \"lines\" \"lines\""
                + " WHERE \"lines\".\"order_id\" = \"orders\".\"id\")";
        String stmt = prettyBuilder().pagedSeekStatement(new SqlFragment.Opaque(shell),
                List.of(aggregate, "\"orders\".\"id\""), List.of(true, true), true,
                List.of("\"agg_0\"", "\"orders\".\"id\""), List.of(aggregate), "\"orders\"", FREE);
        assertThat(stmt).isEqualTo("SELECT inner_.*\n"
                + "FROM (SELECT \"id\", \"status\"\n"
                + "    FROM \"orders\"\n"
                + "    LEFT\n"
                + "    JOIN \"lines\" AS lines_ ON lines_.\"order_id\" = \"orders\".\"id\") AS inner_\n"
                + "WHERE (:cursor0 IS NULL OR ((inner_.\"agg_0\" > :cursor0)"
                + " OR ((inner_.\"agg_0\" = :cursor0 OR (inner_.\"agg_0\" IS NULL AND :cursor0 IS NULL))"
                + " AND inner_.\"id\" > :cursor1)))\n"
                + "ORDER BY inner_.\"agg_0\" ASC, inner_.\"id\" ASC");
    }

    @Test
    void pagedSeekStatementWithoutTermsAppliesPrettyFormatToo() {
        // The terms.isEmpty() early return (no seek at all — a cursor finder with no sort keys
        // never happens in practice, but the branch exists and must honour format like the others).
        String stmt = prettyBuilder().pagedSeekStatement(widget("\"id\", \"name\""),
                List.of(), List.of(), true, List.of(), null, null, FREE);
        assertThat(stmt).isEqualTo("SELECT \"id\", \"name\"\nFROM \"widget\"");
    }

    @Test
    void pagedSeekStatementCompactOutputIsUnaffectedByTheFormatFix() {
        // The default SqlBuilder (SqlFormat.COMPACT) must still render byte-identical single-line
        // SQL for every branch — the fix only adds a PRETTY path, it must not change compact output.
        String unwrapped = byIdSeek(widget("\"id\""));
        assertThat(unwrapped).doesNotContain("\n");
        String shell = "SELECT \"id\", \"status\" FROM \"orders\""
                + " LEFT JOIN \"lines\" AS lines_ ON lines_.\"order_id\" = \"orders\".\"id\"";
        String aggregate = "(SELECT MIN(\"lines_.\"product\") FROM \"lines\" \"lines\""
                + " WHERE \"lines\".\"order_id\" = \"orders\".\"id\")";
        String derived = builder().pagedSeekStatement(new SqlFragment.Opaque(shell),
                List.of(aggregate, "\"orders\".\"id\""), List.of(true, true), true,
                List.of("\"agg_0\"", "\"orders\".\"id\""), List.of(aggregate), "\"orders\"", FREE);
        assertThat(derived).doesNotContain("\n");
        assertThat(derived).isEqualTo("SELECT inner_.* FROM (" + shell + ") AS inner_"
                + " WHERE (:cursor0 IS NULL OR ((inner_.\"agg_0\" > :cursor0)"
                + " OR ((inner_.\"agg_0\" = :cursor0 OR (inner_.\"agg_0\" IS NULL AND :cursor0 IS NULL))"
                + " AND inner_.\"id\" > :cursor1)))"
                + " ORDER BY inner_.\"agg_0\" ASC, inner_.\"id\" ASC");
    }
}
