package io.github.fludakit.data.sql;

import io.github.fludakit.data.metadata.ColumnPlacement;
import io.github.fludakit.data.metadata.ColumnRef;
import io.github.fludakit.data.metadata.JoinEdge;
import io.github.fludakit.data.metadata.TypeDefinition;
import io.github.fludakit.data.query.QueryDefinition;
import io.github.fludakit.data.query.ResultKind;
import io.github.fludakit.data.query.Window;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Turns an {@link SqlFragment} into a SQL literal. Compilation belongs to {@link QueryCompiler};
 * this class only renders, optionally formats, and splices call-time clauses (seek, order).
 *
 * <pre>
 * new SqlBuilder(typeModel).dialect(dialect).sql(definition);
 * new SqlBuilder(typeModel).format(SqlFormat.PRETTY).sql(fragment);
 * </pre>
 */
public final class SqlBuilder {

    private final TypeDefinition typeModel;
    private SqlDialect dialect;
    private SqlFormat format;

    /** Type model as both physical table shape and attribute-path model. */
    public SqlBuilder(TypeDefinition typeModel) {
        this.typeModel = typeModel;
        this.dialect = H2Dialect.INSTANCE;
        this.format = SqlFormat.COMPACT;
    }

    public SqlBuilder dialect(SqlDialect dialect) {
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        return this;
    }

    public SqlBuilder format(SqlFormat format) {
        this.format = Objects.requireNonNull(format, "format");
        return this;
    }

    // --------------------------------------------------------------- terminal

    /**
     * Applies {@link #format} to an already-rendered statement: formats it when {@link SqlFormat#PRETTY},
     * leaves it as-is otherwise. Shared by every method that assembles a complete statement outside
     * {@link #sql(SqlFragment)} itself (currently {@link #pagedSeekStatement}), so formatting is applied in
     * exactly one place.
     */
    private String applyFormat(String rendered) {
        return format == SqlFormat.PRETTY ? SqlFormatter.format(rendered) : rendered;
    }

    /** Renders {@code fragment}, then formats when {@link SqlFormat#PRETTY}. */
    public String sql(SqlFragment fragment) {
        Objects.requireNonNull(fragment, "fragment");
        return applyFormat(fragment.render(dialect));
    }

    /** Compiles then renders a repository statement. */
    public String sql(QueryDefinition definition) {
        return sql(fragment(definition));
    }

    /** Compiles a repository statement without rendering it, for a caller that splices more criteria onto it. */
    public SqlFragment fragment(QueryDefinition definition) {
        return QueryCompiler.compile(definition, requireTypeModel(), dialect);
    }

    /** Compiles with extra joins/projection, then renders. */
    public String sql(QueryDefinition definition, List<JoinEdge> extraEdges, String extraProjection) {
        return sql(QueryCompiler.compile(definition, requireTypeModel(), dialect, extraEdges, extraProjection));
    }

    // --------------------------------------------------------------- runtime splices

    /**
     * Assembles a cursor-paged seek statement: shell + null-guarded seek + ORDER BY, binding the cursor keys
     * under {@code names}. No LIMIT — the caller splices that at runtime. The seek is ANDed onto the shell's own
     * criteria, grouped first when they are joined with OR ({@link SqlFragment.Query#and}), so a structured
     * {@link SqlFragment.Query} shell is required. A seek over {@code aggregateExpressions} wraps the shell in a
     * derived table and seeks in that table's own WHERE, since the aggregate aliases exist only outside the shell.
     */
    public String pagedSeekStatement(SqlFragment shell, List<String> terms, List<Boolean> ascending,
                                     boolean forward, List<String> orderByTerms,
                                     List<String> aggregateExpressions, String rootTable,
                                     Window.ParameterNames names) {
        if (terms.isEmpty()) {
            return applyFormat(shell.render(dialect) + renderOrderBy(orderByTerms, ascending));
        }
        String guard = "(:" + names.cursor(0) + " IS NULL OR ";
        if (aggregateExpressions == null || aggregateExpressions.isEmpty()) {
            if (!(shell instanceof SqlFragment.Query query)) {
                throw new IllegalArgumentException("a seek is ANDed onto the criteria of a structured shell, not "
                        + shell);
            }
            String seek = guard + SeekClause.render(terms, ascending, forward, names) + ")";
            return applyFormat(query.and(seek).render(dialect) + renderOrderBy(orderByTerms, ascending));
        }
        String innerAlias = "inner_";
        List<String> aliasedSeek = new java.util.ArrayList<>(terms.size());
        List<String> aliasedOrderBy = new java.util.ArrayList<>(orderByTerms.size());
        int aggIndex = 0;
        for (int i = 0; i < terms.size(); i++) {
            if (aggregateExpressions.contains(terms.get(i))) {
                String aggAlias = innerAlias + "." + dialect.quoteIdentifier("agg_" + aggIndex);
                aliasedSeek.add(aggAlias);
                aliasedOrderBy.add(aggAlias);
                aggIndex++;
            } else {
                aliasedSeek.add(repoint(terms.get(i), rootTable, innerAlias));
                aliasedOrderBy.add(repoint(orderByTerms.get(i), rootTable, innerAlias));
            }
        }
        return applyFormat("SELECT " + innerAlias + ".* FROM (" + shell.render(dialect) + ") AS " + innerAlias
                + " WHERE " + guard + SeekClause.render(aliasedSeek, ascending, forward, names) + ")"
                + renderOrderBy(aliasedOrderBy, ascending));
    }

    private static String renderOrderBy(List<String> terms, List<Boolean> ascending) {
        if (terms == null || terms.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(" ORDER BY ");
        for (int i = 0; i < terms.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(terms.get(i)).append(Boolean.TRUE.equals(ascending.get(i)) ? " ASC" : " DESC");
        }
        return sb.toString();
    }

    private static String repoint(String term, String rootTable, String innerAlias) {
        String prefix = rootTable + ".";
        return term.startsWith(prefix) ? innerAlias + "." + term.substring(prefix.length()) : term;
    }

    // --------------------------------------------------------------- convenience (type-model-backed)

    public String insert(boolean includeId) {
        return insert(includeId, ResultKind.VOID);
    }

    public String insert(boolean includeId, ResultKind resultKind) {
        return sql(new QueryDefinition.Insert(resultKind, includeId));
    }

    public String upsert() {
        return upsert(ResultKind.VOID);
    }

    public String upsert(ResultKind resultKind) {
        return sql(new QueryDefinition.Upsert(resultKind));
    }

    public String update() {
        return update(ResultKind.VOID);
    }

    public String update(ResultKind resultKind) {
        return sql(new QueryDefinition.Update(resultKind));
    }

    public String deleteById() {
        return deleteById(ResultKind.VOID);
    }

    public String deleteById(ResultKind resultKind) {
        return sql(new QueryDefinition.DeleteById(resultKind));
    }

    public String deleteByFk(String table, String fkColumn) {
        return sql(QueryCompiler.deleteByFk(dialect, table, fkColumn));
    }

    public String selectForeignKey(String fkColumn) {
        return sql(QueryCompiler.selectForeignKey(dialect, requireTypeModel(), fkColumn));
    }

    public String deleteChildByIdAndFk(String table, String idColumn, String fkColumn) {
        return sql(QueryCompiler.deleteChildByIdAndFk(dialect, table, idColumn, fkColumn));
    }

    public String selectChildIds(String table, String idColumn, String fkColumn) {
        return sql(QueryCompiler.selectChildIds(dialect, table, idColumn, fkColumn));
    }

    public String insertColumns(String table, List<String> columns, List<String> paramNames) {
        return sql(QueryCompiler.insertColumns(dialect, table, columns, paramNames));
    }

    /**
     * The rendered shape of a cursor-paged to-many sort/projection: the base SELECT shell ({@code LEFT JOIN}
     * child + the read's {@code WHERE} + {@code GROUP BY} root columns + one {@code MIN}/{@code MAX} aggregate per
     * to-many sort), the {@code ORDER BY} aliases, and the keyset seek terms (full aggregate expressions).
     */
    public record CursorProjection(SqlFragment.Query shell, List<String> orderByTerms, List<String> seekTerms) {
        public CursorProjection {
            Objects.requireNonNull(shell, "shell");
            orderByTerms = List.copyOf(orderByTerms);
            seekTerms = List.copyOf(seekTerms);
        }
    }

    /**
     * One to-many sort key of a cursor-paged read: {@code column} of {@code childTable}, whose {@code fkColumn}
     * refers to the root id, reduced to its {@code MIN} when {@code ascending} and to its {@code MAX} otherwise.
     */
    public record ToManySort(String childTable, String fkColumn, String column, boolean ascending) {
        public ToManySort {
            Objects.requireNonNull(childTable, "childTable");
            Objects.requireNonNull(fkColumn, "fkColumn");
            Objects.requireNonNull(column, "column");
        }
    }

    /**
     * Renders a cursor-paged to-many sort/projection over the criteria of {@code read}, an unordered and unpaged
     * read, joining {@code childTable} as {@code joinAlias}. Each of {@code sorts} becomes one column aliased
     * {@code agg_N}, in order: a key of the joined child aggregates the joined rows, {@code MIN(alias.col)}
     * (ascending) or {@code MAX(alias.col)} (descending); a key of any other child table is the same aggregate as a
     * subquery correlated with the grouped root row. Either way the derived table around the shell exposes every
     * key as an alias, so its seek and ORDER BY never name a table only the shell has in scope.
     */
    public CursorProjection cursorSortProjection(QueryDefinition.Read read, String childTable, String fkColumn,
                                                 String joinAlias, List<ToManySort> sorts) {
        TypeDefinition typeModel = requireTypeModel();
        String quotedAlias = dialect.quoteIdentifier(joinAlias);

        List<String> aggregates = new ArrayList<>();
        List<String> orderByTerms = new ArrayList<>();
        List<String> seekTerms = new ArrayList<>();
        int aggIndex = 0;
        for (ToManySort sort : sorts) {
            String expr;
            if (sort.childTable().equals(childTable) && sort.fkColumn().equals(fkColumn)) {
                String aggFunc = sort.ascending() ? "MIN" : "MAX";
                expr = aggFunc + "(" + quotedAlias + "." + dialect.quoteIdentifier(sort.column()) + ")";
            } else {
                // A second LEFT JOIN would multiply the joined rows of every root; the subquery reads its own
                expr = QueryCompiler.correlatedSort(dialect, sort.childTable(), sort.column(), sort.fkColumn(),
                        typeModel.tableName(), typeModel.idColumn(), sort.ascending()).render(dialect);
            }
            String alias = dialect.quoteIdentifier("agg_" + aggIndex);
            aggregates.add(expr + " AS " + alias);
            orderByTerms.add(alias);
            seekTerms.add(expr);
            aggIndex++;
        }

        JoinEdge edge = new JoinEdge.ToMany(
                new ColumnRef.Simple(typeModel.idColumn(), typeModel.tableName()),
                new ColumnRef.ForeignKey(fkColumn, childTable));
        SqlFragment.Query shell = QueryCompiler.groupedShell(read, typeModel, dialect, edge, joinAlias,
                String.join(", ", aggregates));
        return new CursorProjection(shell, orderByTerms, seekTerms);
    }

    public String correlatedSort(String childTable, String leafColumn, String fkColumn,
                                 String ownerTable, String ownerIdColumn, boolean ascending) {
        return sql(QueryCompiler.correlatedSort(dialect, childTable, leafColumn, fkColumn,
                ownerTable, ownerIdColumn, ascending));
    }

    public String selectByFk(String table, String whereColumn, String paramName, String projection) {
        return sql(QueryCompiler.selectByFk(dialect, table, whereColumn, paramName, projection));
    }

    public String rowMapperProjection(TypeDefinition type, boolean associationAliasIsName) {
        return QueryCompiler.rowMapperProjection(dialect, type, associationAliasIsName);
    }

    // --------------------------------------------------------------- splice primitives

    public String aggregateSortTerm(ColumnPlacement placement, boolean ascending) {
        return QueryCompiler.aggregateSortTerm(dialect, requireTypeModel(), placement, ascending);
    }

    public static String paramName(String path) {
        return QueryCompiler.paramName(path);
    }

    private TypeDefinition requireTypeModel() {
        if (typeModel == null) {
            throw new IllegalStateException("this SqlBuilder has no type model — construct it with "
                    + "SqlBuilder(TypeDefinition)");
        }
        return typeModel;
    }
}
