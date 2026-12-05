package io.github.fludakit.data.processor.emitter;

import com.squareup.javapoet.ClassName;
import com.squareup.javapoet.CodeBlock;
import com.squareup.javapoet.MethodSpec;
import io.github.fludakit.data.metadata.ColumnPlacement;
import io.github.fludakit.data.metadata.ColumnRef;
import io.github.fludakit.data.metadata.JoinEdge;
import io.github.fludakit.data.metadata.TypeDefinition;
import io.github.fludakit.data.metadata.UnknownAttributePathException;
import io.github.fludakit.data.processor.context.MethodContext;
import io.github.fludakit.data.processor.context.MethodContext.Operation;
import io.github.fludakit.data.processor.context.RepositoryContext;
import io.github.fludakit.data.processor.support.ExceptionTranslation;
import io.github.fludakit.data.processor.support.MethodOverrides;
import io.github.fludakit.data.query.Order;
import io.github.fludakit.data.query.Predicate;
import io.github.fludakit.data.query.QueryDefinition;
import io.github.fludakit.data.query.ResultKind;
import io.github.fludakit.data.query.SortSpec;
import io.github.fludakit.data.query.Window;
import io.github.fludakit.data.sql.SqlBuilder;
import io.github.fludakit.data.sql.SqlDialect;
import io.github.fludakit.data.sql.SqlFormat;
import io.github.fludakit.data.sql.SqlFragment;

import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.util.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Generates method implementations for finder, count, exists, and {@code @Query} methods.
 *
 * <p>Dispatches on {@link MethodContext#query()} ({@link QueryDefinition}):</p>
 * <ul>
 *   <li>{@link QueryDefinition.Read} + {@link Window.None}/{@link Window.Limit} &rarr; plain finder</li>
 *   <li>{@link QueryDefinition.Read} + {@link Window.Offset} &rarr; offset-paged finder</li>
 *   <li>{@link QueryDefinition.Read} + {@link Window.Cursor} &rarr; cursor-paged finder</li>
 *   <li>{@link QueryDefinition.Count} / {@link QueryDefinition.Exists}</li>
 *   <li>{@link QueryDefinition.Native} &rarr; custom {@code @Query}</li>
 * </ul>
 */
final class FindEmitter {

    private static final ClassName SIMPLE_PAGE = ClassName.get("io.github.fludakit.data.page", "SimplePage");
    private static final ClassName SIMPLE_CURSORED_PAGE = ClassName.get("io.github.fludakit.data.page", "SimpleCursoredPage");
    private static final ClassName CURSOR = ClassName.get("jakarta.data.page", "PageRequest", "Cursor");
    private static final ClassName CURSOR_KEYS = ClassName.get("io.github.fludakit.data.sql", "CursorKeys");
    private static final ClassName VALUE_ACCESS = ClassName.get("io.github.fludakit.data.metadata", "ValueReader");

    private final SqlDialect dialect;
    private final SqlFormat format;
    private final Types types;
    private final DeclaredType baseRepositoryType;
    private final DeclaredType repositoryOwnType;

    private final SelectSql selectSql;
    private final OffsetPageEmitter offsetPages;
    private final CursorPageEmitter cursorPages;

    FindEmitter(SqlDialect dialect, SqlFormat format, Types types, DeclaredType baseRepositoryType,
                DeclaredType repositoryOwnType) {
        this.dialect = dialect;
        this.format = format;
        this.types = types;
        this.baseRepositoryType = baseRepositoryType;
        this.repositoryOwnType = repositoryOwnType;
        this.selectSql = new SelectSql(dialect, format);
        this.offsetPages = new OffsetPageEmitter(dialect, format, selectSql);
        this.cursorPages = new CursorPageEmitter(dialect, format, selectSql);
    }

    /**
     * Returns the appropriate DeclaredType for overriding the given method.
     * If the method is declared on the repository interface itself, use the repository's own type.
     * If the method is inherited from a base repository (CrudRepository etc.), use the parameterized base type.
     */
    private DeclaredType resolveTypeFor(ExecutableElement method) {
        if (method.getEnclosingElement().equals(repositoryOwnType.asElement())) {
            return repositoryOwnType;
        }
        return baseRepositoryType;
    }

    /** The override builder for {@code method}, resolved against the repository type that declares it. */
    private MethodSpec.Builder overrideFor(RepositoryContext ctx, MethodContext method) {
        return MethodOverrides.resolveOverride(method.method(), resolveTypeFor(method.method()), types, ClassName.bestGuess(ctx.entity().typeName()));
    }

    /**
     * Generates a method override for a finder, count, exists, deleteBy, or @Query method.
     *
     * @return the method spec, or {@code null} if the method is not handled by this emitter
     */
    MethodSpec emit(RepositoryContext ctx, MethodContext method) {
        LocalNames locals = LocalNames.of(method);
        return switch (method.query()) {
            case QueryDefinition.Native ignored -> emitCustomQuery(ctx, method, locals);
            case QueryDefinition.Count ignored -> emitCount(ctx, method, locals);
            case QueryDefinition.Exists ignored -> emitExists(ctx, method, locals);
            case QueryDefinition.Read read -> switch (read.window()) {
                case Window.Offset ignored ->
                        offsetPages.emitOffsetPagedFinder(overrideFor(ctx, method), ctx, method, locals);
                case Window.Cursor ignored ->
                        cursorPages.emitCursorPagedFinder(overrideFor(ctx, method), ctx, method, locals);
                case Window.None ignored -> emitPlainFinder(ctx, method, locals);
                case Window.Limit ignored -> emitPlainFinder(ctx, method, locals);
            };
            default -> null;
        };
    }

    /**
     * Select shell from the method's {@link QueryDefinition.Read}. A static {@code First<n>} cap
     * ({@link Window.None}) and a {@link Window.Limit} parameter stay on the shell, so the compiler renders
     * them after the {@code ORDER BY}; a {@code PageRequest} window is not part of the shell (paged
     * limit/seek are applied later).
     */
    private static QueryDefinition.Read selectShell(MethodContext method) {
        QueryDefinition.Read read = requireRead(method);
        ResultKind rk = switch (read.resultKind()) {
            case COUNT, EXISTS -> ResultKind.LIST;
            default -> read.resultKind();
        };
        Window window = read.window() instanceof Window.None || read.window() instanceof Window.Limit
                ? read.window()
                : Window.None.unpaged();
        return new QueryDefinition.Read(
                rk, read.predicates(), read.paramBindings(), read.distinct(),
                read.order(), window);
    }

    /** Select shell with order stripped — {@code ORDER BY} is spliced at runtime. */
    private static QueryDefinition.Read selectShellUnordered(MethodContext method) {
        QueryDefinition.Read shell = selectShell(method);
        return new QueryDefinition.Read(
                shell.resultKind(), shell.predicates(), shell.paramBindings(), shell.distinct(),
                Order.None.INSTANCE, Window.None.unpaged());
    }

    private static QueryDefinition.Read requireRead(MethodContext method) {
        if (method.query() instanceof QueryDefinition.Read read) {
            return read;
        }
        throw new IllegalStateException("Expected QueryDefinition.Read for " + method.name()
                + ", got " + method.query().getClass().getSimpleName());
    }

    private static QueryDefinition.Count countDefinition(MethodContext method) {
        return switch (method.query()) {
            case QueryDefinition.Count c -> c;
            case QueryDefinition.Read r -> new QueryDefinition.Count(r.predicates(), r.paramBindings(), r.distinct());
            case QueryDefinition.Criteria c -> new QueryDefinition.Count(c.predicates(), c.paramBindings(), false);
            default -> throw new IllegalStateException("Cannot derive COUNT from " + method.query());
        };
    }

    private static QueryDefinition.Exists existsDefinition(MethodContext method) {
        return switch (method.query()) {
            case QueryDefinition.Exists e -> e;
            case QueryDefinition.Criteria c -> new QueryDefinition.Exists(c.predicates(), c.paramBindings());
            default -> throw new IllegalStateException("Cannot derive EXISTS from " + method.query());
        };
    }

    // ── Plain finder ─────────────────────────────────────────────────────

    private MethodSpec emitPlainFinder(RepositoryContext ctx, MethodContext method, LocalNames locals) {
        MethodSpec.Builder builder = overrideFor(ctx, method);

        String sql = selectSql.buildSelectSql(ctx, method);
        String constBase = method.sqlConstantBase();
        String constName = ctx.registerConstant(constBase, sql);

        addPlainFinderBody(builder, ctx, method, constName, locals);
        return builder.build();
    }

    private void addPlainFinderBody(MethodSpec.Builder builder, RepositoryContext ctx,
                                     MethodContext method, String sqlConstantName, LocalNames locals) {
        ClassName rowMapperType = ctx.rowMapperType();
        boolean needsHydration = hasToManyCollections(ctx.entity());
        String result = locals.name("result");

        CodeBlock.Builder body = CodeBlock.builder();

        if (needsHydration) {
            // For aggregate roots, capture result in a variable and hydrate before returning
            if (method.resultKind() == ResultKind.STREAM) {
                // Stream: get list first, hydrate, then convert to stream
                body.add("var $L = $L\n", result, locals.jdbcClient());
                body.add("    .sql($L)\n", sqlConstantName);
                appendLimitBindings(body, method);
                ParamBindingCode.append(body, method);
                body.add("    .query(new $T())\n", rowMapperType);
                body.add("    .list();\n");
                emitHydrationCall(dialect, format, body, ResultKind.LIST, ctx, result);
                body.add("return $L.stream();", result);
            } else {
                body.add("var $L = $L\n", result, locals.jdbcClient());
                body.add("    .sql($L)\n", sqlConstantName);
                appendLimitBindings(body, method);
                ParamBindingCode.append(body, method);
                body.add("    .query(new $T())\n", rowMapperType);
                emitTerminal(body, method.resultKind(), ctx);
                body.add(";\n");
                emitHydrationCall(dialect, format, body, method.resultKind(), ctx, result);
                body.add("return $L;", result);
            }
        } else {
            body.add("return $L\n", locals.jdbcClient());
            body.add("    .sql($L)\n", sqlConstantName);
            appendLimitBindings(body, method);
            ParamBindingCode.append(body, method);
            body.add("    .query(new $T())\n", rowMapperType);
            emitTerminal(body, method.resultKind(), ctx);
            body.add(";");
        }
        builder.addCode(ExceptionTranslation.wrap(body.build(), locals.name("e")));
    }

    /**
     * The {@code .param(...)} lines of a {@link Window.Limit}: its row cap, and the rows skipped before the
     * cap ({@code startAt()} is 1-based). Nothing for any other window.
     */
    private static void appendLimitBindings(CodeBlock.Builder body, MethodContext method) {
        if (requireRead(method).window() instanceof Window.Limit window) {
            Window.ParameterNames names = Window.ParameterNames.of(method.paramBindings());
            String limit = method.parameters().get(window.parameterIndex()).getSimpleName().toString();
            body.add("    .param($S, $L.maxResults())\n", names.limit(), limit);
            body.add("    .param($S, $L.startAt() - 1)\n", names.offset(), limit);
        }
    }

    // ── Count ────────────────────────────────────────────────────────────

    private MethodSpec emitCount(RepositoryContext ctx, MethodContext method, LocalNames locals) {
        MethodSpec.Builder builder = overrideFor(ctx, method);

        String sql = selectSql.buildCountSql(ctx, method);
        String constBase = method.sqlConstantBase();
        String constName = ctx.registerConstant(constBase, sql);

        CodeBlock.Builder body = CodeBlock.builder();
        body.add("return $L\n", locals.jdbcClient());
        body.add("    .sql($L)\n", constName);
        ParamBindingCode.append(body, method);
        body.add("    .query($T.class).single();", Long.class);
        builder.addCode(ExceptionTranslation.wrap(body.build(), locals.name("e")));

        return builder.build();
    }

    // ── Exists ───────────────────────────────────────────────────────────

    private MethodSpec emitExists(RepositoryContext ctx, MethodContext method, LocalNames locals) {
        MethodSpec.Builder builder = overrideFor(ctx, method);

        String sql = selectSql.buildExistsSql(ctx, method);
        String constBase = method.sqlConstantBase();
        String constName = ctx.registerConstant(constBase, sql);

        CodeBlock.Builder body = CodeBlock.builder();
        body.add("return $L\n", locals.jdbcClient());
        body.add("    .sql($L)\n", constName);
        ParamBindingCode.append(body, method);
        body.add("    .query($T.class).single();", Boolean.class);
        builder.addCode(ExceptionTranslation.wrap(body.build(), locals.name("e")));

        return builder.build();
    }

    // ── Custom @Query methods ────────────────────────────────────────────

    /**
     * Generates a method override for a {@code @Query}-annotated method.
     * Uses the raw SQL from the annotation, binds parameters by name,
     * and handles the return type (SINGLE, LIST, OPTIONAL, etc.).
     */
    private MethodSpec emitCustomQuery(RepositoryContext ctx, MethodContext method, LocalNames locals) {
        MethodSpec.Builder builder = overrideFor(ctx, method);

        String sql = method.customSql();
        String constBase = method.sqlConstantBase();
        String constName = ctx.registerConstant(constBase, sql);

        ClassName rowMapperType = ctx.rowMapperType();
        Operation op = method.operation();

        CodeBlock.Builder body = CodeBlock.builder();

        if (op == Operation.DELETE) {
            // DELETE query: jdbcClient.sql(SQL).param(...).update()
            boolean isVoid = method.resultKind() == ResultKind.VOID;
            if (!isVoid) body.add("return ");
            body.add("$L\n", locals.jdbcClient());
            body.add("    .sql($L)\n", constName);
            ParamBindingCode.append(body, method);
            body.add("    .update();");
        } else {
            // SELECT query: jdbcClient.sql(SQL).param(...).query(new RowMapper()).terminal()
            body.add("return $L\n", locals.jdbcClient());
            body.add("    .sql($L)\n", constName);
            ParamBindingCode.append(body, method);
            body.add("    .query(new $T())\n", rowMapperType);
            emitTerminal(body, method.resultKind(), ctx);
            body.add(";");
        }

        builder.addCode(ExceptionTranslation.wrap(body.build(), locals.name("e")));
        return builder.build();
    }

    // ── Shared helpers ───────────────────────────────────────────────────

    private static String findPageRequestParam(MethodContext method) {
        for (VariableElement param : method.parameters()) {
            String fqn = param.asType().toString();
            if (fqn.contains("PageRequest")) {
                return param.getSimpleName().toString();
            }
        }
        return "pageRequest";
    }

    /**
     * Appends the terminal operation call to the code block.
     */
    private static void emitTerminal(CodeBlock.Builder body, ResultKind resultKind, RepositoryContext ctx) {
        switch (resultKind) {
            case SINGLE -> body.add(".single()");
            case OPTIONAL -> body.add(".optional()");
            case LIST -> body.add(".list()");
            case ARRAY -> {
                String entityFqn = ctx.entity().typeName();
                ClassName entityType = ClassName.bestGuess(entityFqn);
                body.add(".list().toArray(new $T[0])", entityType);
            }
            case STREAM -> body.add(".list().stream()");
            case SET -> body.add(".list().stream().collect($T.toSet())",
                    ClassName.get("java.util.stream", "Collectors"));
            default -> body.add(".list()");
        }
    }

    // ── Hydration helpers ────────────────────────────────────────────────

    /**
     * Returns whether the entity has to-many collections that need hydration.
     */
    private static boolean hasToManyCollections(TypeDefinition entity) {
        for (TypeDefinition.Prop prop : entity.properties()) {
            if (prop instanceof TypeDefinition.Prop.EntityCollection
                    || prop instanceof TypeDefinition.Prop.ElementCollection) {
                return true;
            }
        }
        return false;
    }

    /**
     * Emits the hydration call on the local {@code result} appropriate for the result kind, but only if the entity
     * has collections to hydrate.
     */
    private static void emitHydrationCall(SqlDialect dialect, SqlFormat format, CodeBlock.Builder body,
                                          ResultKind resultKind, RepositoryContext ctx, String result) {
        HydrationEmitter hydrationEmitter = new HydrationEmitter(dialect, format);
        if (!hydrationEmitter.hasCollectionsToHydrate(ctx.entity())) {
            return; // No hydration needed
        }
        
        switch (resultKind) {
            case SINGLE -> body.add("hydrate($L);\n", result);
            case OPTIONAL -> body.add("$L.ifPresent(this::hydrate);\n", result);
            case LIST, SET, ARRAY, STREAM -> body.add("hydrateList($L);\n", result);
            default -> { }
        }
    }

    // ── Select / count / exists SQL ──────────────────────────────────────

    /** Renders the SELECT (with composing / predicate-driven joins), COUNT and EXISTS statements. */
    private static final class SelectSql {

        private final SqlDialect dialect;
        private final SqlFormat format;

        SelectSql(SqlDialect dialect, SqlFormat format) {
            this.dialect = dialect;
            this.format = format;
        }

        String buildSelectSql(RepositoryContext ctx, MethodContext method) {
            SqlBuilder sqlBuilder = new SqlBuilder(ctx.entity());
            sqlBuilder.dialect(dialect);
            sqlBuilder.format(format);
        
            // Check if entity has composing associations that need JOIN projection
            List<TypeDefinition.Prop.Association> composingAssocs = getComposingAssociations(ctx.entity());
        
            // Also check if predicates traverse any associations (predicate-driven JOINs)
            List<TypeDefinition.Prop.Association> predicateDrivenAssocs = getPredicateDrivenAssociations(ctx, method);
        
            // Combine both sets of associations
            List<TypeDefinition.Prop.Association> allAssocs = new ArrayList<>();
            allAssocs.addAll(composingAssocs);
            for (TypeDefinition.Prop.Association assoc : predicateDrivenAssocs) {
                if (!allAssocs.contains(assoc)) {
                    allAssocs.add(assoc);
                }
            }
        
            if (!allAssocs.isEmpty()) {
                // Build SQL with LEFT JOINs for associations
                return buildSelectWithComposingJoins(ctx, allAssocs, method);
            }

            return sqlBuilder.sql(selectShell(method));
        }

        /**
         * Returns associations that are traversed in method predicates.
         * These need JOIN projection to fully materialize the target.
         */
        private List<TypeDefinition.Prop.Association> getPredicateDrivenAssociations(RepositoryContext ctx, MethodContext method) {
            List<TypeDefinition.Prop.Association> result = new ArrayList<>();
        
            for (Predicate pred : method.predicates()) {
                String propPath = pred.property();
                if (propPath.contains(".")) {
                    String firstSegment = propPath.substring(0, propPath.indexOf('.'));
                
                    // Check if this segment is an association
                    for (TypeDefinition.Prop prop : ctx.entity().properties()) {
                        if (prop instanceof TypeDefinition.Prop.Association assoc 
                            && assoc.name().equals(firstSegment)
                            && !result.contains(assoc)) {
                            result.add(assoc);
                        }
                    }
                }
            }
        
            return result;
        }

        /**
         * Returns all composing to-one associations for an entity.
         */
        private List<TypeDefinition.Prop.Association> getComposingAssociations(TypeDefinition entity) {
            List<TypeDefinition.Prop.Association> result = new ArrayList<>();
        
            // Handle both Entity and Aggregate types
            java.util.List<TypeDefinition.Prop.Association> associations;
            if (entity instanceof TypeDefinition.Entity e) {
                associations = e.associations();
            } else if (entity instanceof TypeDefinition.Aggregate a) {
                associations = a.associations();
            } else {
                return result; // ValueObject or other type - no associations
            }
        
            for (TypeDefinition.Prop.Association assoc : associations) {
                if (assoc.composition()) {
                    result.add(assoc);
                }
            }
            return result;
        }

        /**
         * Builds SELECT SQL with LEFT JOINs for composing associations.
         * Delegates to SqlBuilder with JoinEdge objects for proper SQL generation.
         */
        private String buildSelectWithComposingJoins(RepositoryContext ctx, 
                                                      List<TypeDefinition.Prop.Association> composingAssocs,
                                                      MethodContext method) {
            SqlBuilder sqlBuilder = new SqlBuilder(ctx.entity());
            sqlBuilder.dialect(dialect);
            sqlBuilder.format(format);
        
            // Build JoinEdge.ToOne objects for each composing association
            List<JoinEdge> joinEdges = new ArrayList<>();
            for (TypeDefinition.Prop.Association assoc : composingAssocs) {
                if (assoc.definition() instanceof TypeDefinition.Entity childEntity) {
                    // ToOne edge: owner.fkColumn = child.idColumn
                    joinEdges.add(new JoinEdge.ToOne(
                            new ColumnRef.ForeignKey(assoc.fkColumn(), ctx.entity().tableName()),
                            new ColumnRef.Simple(childEntity.idColumn(), childEntity.tableName())));
                }
            }
        
            // Build extra projection for composing association columns. The qualifier is the JOIN's
            // alias — the child table, by the one rule SqlFragment renders joins with — while the
            // column label keeps the property name the row mapper reads.
            StringBuilder extraProjection = new StringBuilder();
            for (TypeDefinition.Prop.Association assoc : composingAssocs) {
                if (assoc.definition() instanceof TypeDefinition.Entity childEntity) {
                    String joinAlias = dialect.quoteIdentifier(childEntity.tableName());
                    String columnPrefix = assoc.name() + "_join_";
                
                    for (TypeDefinition.Prop childProp : childEntity.properties()) {
                        if (childProp instanceof TypeDefinition.Prop.Scalar s) {
                            if (extraProjection.length() > 0) extraProjection.append(", ");
                            extraProjection.append(joinAlias).append(".").append(dialect.quoteIdentifier(s.columnName()))
                                .append(" AS ").append(dialect.quoteIdentifier(columnPrefix + s.columnName()));
                        } else if (childProp instanceof TypeDefinition.Prop.Id id) {
                            if (extraProjection.length() > 0) extraProjection.append(", ");
                            extraProjection.append(joinAlias).append(".").append(dialect.quoteIdentifier(id.columnName()))
                                .append(" AS ").append(dialect.quoteIdentifier(columnPrefix + id.columnName()));
                        } else if (childProp instanceof TypeDefinition.Prop.Embedded emb && emb.definition() != null) {
                            // Handle embedded VOs in the child entity
                            String embPrefix = columnPrefix + emb.name() + "_";
                            for (TypeDefinition.Prop embProp : emb.definition().properties()) {
                                if (embProp instanceof TypeDefinition.Prop.Scalar s) {
                                    if (extraProjection.length() > 0) extraProjection.append(", ");
                                    extraProjection.append(joinAlias).append(".").append(dialect.quoteIdentifier(emb.name() + "_" + s.columnName()))
                                        .append(" AS ").append(dialect.quoteIdentifier(embPrefix + s.columnName()));
                                }
                            }
                        }
                    }
                }
            }
        
            // Use SqlBuilder to render the query with JOINs
            return sqlBuilder.sql(selectShell(method), joinEdges, extraProjection.toString());
        }

        /**
         * Builds SELECT SQL without ORDER BY clause for dynamic Order handling.
         * This is used when the method has an Order<T> parameter that needs runtime resolution.
         */
        String buildSelectSqlWithoutOrderBy(RepositoryContext ctx, MethodContext method) {
            // Check if entity has composing associations that need JOIN projection
            List<TypeDefinition.Prop.Association> composingAssocs = getComposingAssociations(ctx.entity());
        
            if (!composingAssocs.isEmpty()) {
                // Build SQL with LEFT JOINs for composing associations (but no ORDER BY)
                return buildSelectWithComposingJoins(ctx, composingAssocs, method);
            }
        
            SqlBuilder sqlBuilder = new SqlBuilder(ctx.entity());
            sqlBuilder.dialect(dialect);
            sqlBuilder.format(format);

            // Empty sorts — ORDER BY is spliced at runtime from the Order parameter.
            return sqlBuilder.sql(selectShellUnordered(method));
        }

        String buildCountSql(RepositoryContext ctx, MethodContext method) {
            SqlBuilder sqlBuilder = new SqlBuilder(ctx.entity());
            sqlBuilder.dialect(dialect);
            sqlBuilder.format(format);
            return sqlBuilder.sql(countDefinition(method));
        }

        String buildExistsSql(RepositoryContext ctx, MethodContext method) {
            SqlBuilder sqlBuilder = new SqlBuilder(ctx.entity());
            sqlBuilder.dialect(dialect);
            sqlBuilder.format(format);
            return sqlBuilder.sql(existsDefinition(method));
        }
    }

    // ── Offset-paged finder ──────────────────────────────────────────────

    /** Offset-paged finder ({@link Window.Offset}), including the dynamic {@code Order} parameter support. */
    private static final class OffsetPageEmitter {

        private final SqlDialect dialect;
        private final SqlFormat format;
        private final SelectSql select;

        OffsetPageEmitter(SqlDialect dialect, SqlFormat format, SelectSql select) {
            this.dialect = dialect;
            this.format = format;
            this.select = select;
        }

        MethodSpec emitOffsetPagedFinder(MethodSpec.Builder builder, RepositoryContext ctx, MethodContext method,
                                         LocalNames locals) {
            ClassName entityType = ClassName.bestGuess(ctx.entity().typeName());
            ClassName rowMapperType = ctx.rowMapperType();

            // Check if method has Order<T> parameter for dynamic sorting
            boolean hasOrderParam = hasOrderParameter(method);
            String orderParamName = hasOrderParam ? findOrderParamName(method) : null;

            // Build the base SELECT SQL (without ORDER BY if we have dynamic Order param)
            String selectSql;
            if (hasOrderParam) {
                // For dynamic Order, build SQL without ORDER BY - we'll add it at runtime
                selectSql = select.buildSelectSqlWithoutOrderBy(ctx, method);
            } else {
                selectSql = select.buildSelectSql(ctx, method);
            }
            String selectConstBase = method.sqlConstantBase();
            String selectConstName = ctx.registerConstant(selectConstBase, selectSql);

            // Build the COUNT SQL
            String countSql = select.buildCountSql(ctx, method);
            String countConstBase = method.sqlConstantBase("COUNT_");
            String countConstName = ctx.registerConstant(countConstBase, countSql);

            // Find the PageRequest parameter name
            String pageRequestParam = findPageRequestParam(method);
            // The row cap and the skipped rows step aside for a criterion of the same name
            Window.ParameterNames names = Window.ParameterNames.of(method.paramBindings());
            String limitOffset = dialect.limitOffsetClause(":" + names.limit(), ":" + names.offset());
            // The Java locals step aside for a parameter of the same name, independently of the bind names
            String offsetVar = locals.name("offset");
            String contentVar = locals.name("content");
            String totalVar = locals.name("total");
            String hasNextVar = locals.name("hasNext");

            CodeBlock.Builder body = CodeBlock.builder();

            // long offset = (pageRequest.page() - 1) * pageRequest.size();
            body.addStatement("long $L = ($L.page() - 1) * $L.size()", offsetVar, pageRequestParam, pageRequestParam);

            // The SQL source read by both requestTotal() branches below: the static constant, or a
            // dynamically ORDER-BY'd local variable built once from the Order<T> parameter. Building it
            // is unaffected by requestTotal() and must not be duplicated into both branches.
            String sqlSource = hasOrderParam
                    ? appendDynamicOrderBy(body, ctx, locals, orderParamName, selectConstName)
                    : selectConstName;

            // The row cap depends on requestTotal() at runtime, the same condition the total already
            // reads below: requestTotal() == true has the real COUNT total, so LIMIT stays exactly
            // pageRequest.size() and hasNext is derived from that total at the Page level (unchanged).
            // requestTotal() == false has no COUNT to fall back on, so the content query overfetches one
            // extra row (LIMIT size + 1); hasNext is then whether that extra row came back, and the extra
            // row itself is trimmed off before hydration and before the page is built — it must never
            // reach the returned content, a hydrated collection, or any other count.
            body.add("$T<$T> $L;\n", List.class, entityType, contentVar);
            body.add("boolean $L;\n", hasNextVar);
            body.add("if ($L.requestTotal()) {\n", pageRequestParam);
            body.add("    $L = $L\n", contentVar, locals.jdbcClient());
            body.add("        .sql($L + $S)\n", sqlSource, limitOffset);
            body.add("        .param($S, $L.size())\n", names.limit(), pageRequestParam);
            body.add("        .param($S, $L)\n", names.offset(), offsetVar);
            ParamBindingCode.append(body, method);
            body.add("        .query(new $T())\n", rowMapperType);
            body.addStatement("        .list()");
            body.addStatement("    $L = false", hasNextVar);
            body.add("} else {\n");
            body.add("    $L = $L\n", contentVar, locals.jdbcClient());
            body.add("        .sql($L + $S)\n", sqlSource, limitOffset);
            body.add("        .param($S, $L.size() + 1)\n", names.limit(), pageRequestParam);
            body.add("        .param($S, $L)\n", names.offset(), offsetVar);
            ParamBindingCode.append(body, method);
            body.add("        .query(new $T())\n", rowMapperType);
            body.addStatement("        .list()");
            body.addStatement("    $L = $L.size() > $L.size()", hasNextVar, contentVar, pageRequestParam);
            body.add("    if ($L) {\n", hasNextVar);
            body.addStatement("        $L = $L.subList(0, $L.size())", contentVar, contentVar, pageRequestParam);
            body.add("    }\n");
            body.add("}\n");

            // Add hydration if entity has collections — after the trim, so a hydrated collection never
            // sees the overfetched row
            if (hasToManyCollections(ctx.entity())) {
                body.addStatement("$L($L)", "hydrateList", contentVar);
            }

            // long total = pageRequest.requestTotal() ? jdbcClient.sql(COUNT_SQL)...single() : 0;
            body.add("long $L = $L.requestTotal() ? $L\n", totalVar, pageRequestParam, locals.jdbcClient());
            body.add("    .sql($L)\n", countConstName);
            ParamBindingCode.append(body, method);
            body.addStatement("    .query($T.class).single() : 0", Long.class);

            // return new SimplePage<>(pageRequest, content, hasNext, total);
            body.addStatement("return new $T<>($L, $L, $L, $L)", SIMPLE_PAGE, pageRequestParam, contentVar,
                    hasNextVar, totalVar);

            builder.addCode(ExceptionTranslation.wrap(body.build(), locals.name("e")));
            return builder.build();
        }

        /**
         * Builds {@code String sql = SELECT_CONST; if (order != null) { ...splice ORDER BY... }} from the
         * {@code Order<T>} parameter, unconditionally on requestTotal() (the dynamic ORDER BY has nothing to
         * do with whether the total is counted), returning the local variable name the caller reads {@code sql}
         * from.
         */
        private String appendDynamicOrderBy(CodeBlock.Builder body, RepositoryContext ctx, LocalNames locals,
                                             String orderParamName, String selectConstName) {
            String sqlVar = locals.name("sql");
            String clausesVar = locals.name("orderClauses");
            String sortVar = locals.name("sort");
            String propVar = locals.name("prop");
            String termVar = locals.name("orderTerm");
            // String sql = SELECT_SQL;
            body.addStatement("$T $L = $L", String.class, sqlVar, selectConstName);

            // if (orderParam != null && !orderParam.isEmpty()) { ... }
            body.add("if ($L != null) {\n", orderParamName);
            body.addStatement("    java.util.List<String> $L = new java.util.ArrayList<>()", clausesVar);

            // for (jakarta.data.Sort<?> sort : orderParam.sorts()) { ... }
            body.add("    for (jakarta.data.Sort<?> $L : $L.sorts()) {\n", sortVar, orderParamName);

            // String prop = sort.property();
            body.addStatement("        String $L = $L.property()", propVar, sortVar);

            // One OrderTerm classified per sortable path (what rendering shape it needs: a single
            // string with an embedded runtime ternary, or two precomputed strings picked between at
            // runtime), then each term renders its own switch-case arm - classification kept apart
            // from rendering, instead of one loop that decides the shape and emits its code for every
            // path in the same breath.
            Map<String, ColumnPlacement> orderPaths = collectDynamicOrderPaths(ctx.entity());
            SqlBuilder sortSql = new SqlBuilder(ctx.entity()).dialect(dialect).format(format);
            List<OrderTerm> terms = orderPaths.entrySet().stream()
                    .map(entry -> OrderTerm.classify(entry.getKey(), entry.getValue(), sortSql))
                    .toList();
            body.add("        String $L = switch ($L) {\n", termVar, propVar);
            for (OrderTerm term : terms) {
                term.renderCase(body, sortVar);
            }
            body.add("            default -> null;\n");
            body.add("        };\n");
            body.add("        if ($L != null) {\n", termVar);
            body.addStatement("            $L.add($L)", clausesVar, termVar);
            body.add("        }\n");
            body.add("    }\n");

            // if (!orderClauses.isEmpty()) { sql += " ORDER BY " + String.join(", ", orderClauses); }
            body.add("    if (!$L.isEmpty()) {\n", clausesVar);
            body.addStatement("        $L += $S + String.join($S, $L)", sqlVar, " ORDER BY ", ", ", clausesVar);
            body.add("    }\n");
            body.add("}\n");
            return sqlVar;
        }

        /**
         * One dynamic {@code ORDER BY} path's render strategy, classified once by {@link #classify} from a
         * {@link ColumnPlacement} alone, then rendered into its own {@code case $S -> ...;} arm by
         * {@link #renderCase}: a strategy object per kind of placement, instead of one loop that both
         * decides the kind and emits its code for every kind in the same breath.
         *
         * <p>Exactly two kinds exist, matching the two structurally different compile-time/runtime splits a
         * placement can need: {@link Local}, a root-table column whose direction is a runtime ternary
         * embedded INSIDE one SQL string ({@code column + (sort.isAscending() ? " ASC" : " DESC")}), and
         * {@link Aggregate}, a relation path whose two whole correlated-subquery strings are precomputed at
         * compile time (one {@code aggregateSortTerm} call per direction), with only the choice BETWEEN the
         * two finished strings left to runtime. Both still render into the same {@code case} arm shape, so
         * there is nothing to interface differently at the call site beyond the one {@code renderCase}
         * method; {@code sortVar} is supplied there, not baked in at classification time, because it names a
         * per-method local the classified term has no business knowing about.</p>
         */
        private sealed interface OrderTerm permits OrderTerm.Local, OrderTerm.Aggregate {

            /** Appends this path's {@code case $S -> ...;} arm to the body of a {@code switch (prop)}. */
            void renderCase(CodeBlock.Builder body, String sortVar);

            /** Classifies {@code placement} into the term that knows how to render its own case arm. */
            static OrderTerm classify(String path, ColumnPlacement placement, SqlBuilder sortSql) {
                if (placement.local()) {
                    return new Local(path, placement.leaf().column());
                }
                return new Aggregate(path, sortSql.aggregateSortTerm(placement, true),
                        sortSql.aggregateSortTerm(placement, false));
            }

            /** A root-table column: one SQL string, with ASC/DESC decided by a runtime ternary inside it. */
            record Local(String path, String column) implements OrderTerm {
                @Override
                public void renderCase(CodeBlock.Builder body, String sortVar) {
                    body.add("            case $S -> $S + ($L.isAscending() ? $S : $S);\n",
                            path, column, sortVar, " ASC", " DESC");
                }
            }

            /**
             * A relation path: both directions' correlated-subquery SQL precomputed, runtime only picks
             * between the two finished strings.
             */
            record Aggregate(String path, String ascendingSql, String descendingSql) implements OrderTerm {
                @Override
                public void renderCase(CodeBlock.Builder body, String sortVar) {
                    body.add("            case $S -> $L.isAscending() ? $S : $S;\n",
                            path, sortVar, ascendingSql, descendingSql);
                }
            }
        }

        /**
         * The sortable paths for a dynamic {@code Order} parameter: the entity's local columns plus the
         * one-level reference traversals the offset finder can turn into a correlated aggregate sort term.
         */
        private Map<String, ColumnPlacement> collectDynamicOrderPaths(TypeDefinition entity) {
            Map<String, ColumnPlacement> paths = new LinkedHashMap<>();

            Map<String, ColumnRef> localRefs = entity.columnRefs();
            for (Map.Entry<String, ColumnRef> entry : localRefs.entrySet()) {
                paths.put(entry.getKey(), new ColumnPlacement(entry.getValue()));
            }

            for (TypeDefinition.Prop prop : entity.properties()) {
                if (prop instanceof TypeDefinition.Prop.Association assoc && assoc.definition() != null) {
                    JoinEdge.ToOne edge = buildAssociationEdge(entity, assoc);
                    if (edge == null) continue;
                    for (Map.Entry<String, ColumnRef> targetEntry
                            : assoc.definition().columnRefs().entrySet()) {
                        paths.put(assoc.name() + "." + targetEntry.getKey(),
                                new ColumnPlacement(targetEntry.getValue(), List.of(edge)));
                    }
                } else if (prop instanceof TypeDefinition.Prop.EntityCollection ec && ec.definition() != null) {
                    JoinEdge.ToMany edge = buildEntityCollectionEdge(entity, ec);
                    if (edge == null) continue;
                    for (Map.Entry<String, ColumnRef> targetEntry
                            : ec.definition().columnRefs().entrySet()) {
                        paths.put(ec.name() + "." + targetEntry.getKey(),
                                new ColumnPlacement(targetEntry.getValue(), List.of(edge)));
                    }
                }
            }
            return paths;
        }

        private JoinEdge.ToOne buildAssociationEdge(TypeDefinition owner, TypeDefinition.Prop.Association assoc) {
            if (assoc.definition() == null || assoc.definition().tableName() == null
                    || assoc.definition().idColumn() == null || assoc.fkColumn() == null) return null;
            return new JoinEdge.ToOne(
                    new ColumnRef.ForeignKey(assoc.fkColumn(), owner.tableName()),
                    new ColumnRef.Simple(assoc.definition().idColumn(), assoc.definition().tableName()));
        }

        private JoinEdge.ToMany buildEntityCollectionEdge(TypeDefinition owner, TypeDefinition.Prop.EntityCollection ec) {
            if (ec.definition() == null || ec.definition().tableName() == null
                    || ec.fkColumn() == null || owner.idColumn() == null) {
                return null;
            }
            return new JoinEdge.ToMany(
                    new ColumnRef.Simple(owner.idColumn(), owner.tableName()),
                    new ColumnRef.ForeignKey(ec.fkColumn(), ec.definition().tableName()));
        }

        /**
         * Checks if the method has an Order<T> parameter for dynamic runtime sorting.
         */
        private boolean hasOrderParameter(MethodContext method) {
            for (VariableElement param : method.parameters()) {
                String typeFqn = param.asType().toString();
                if (typeFqn.contains("jakarta.data.Order")) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Finds the parameter name of the Order<T> parameter.
         */
        private String findOrderParamName(MethodContext method) {
            for (VariableElement param : method.parameters()) {
                String simpleName = param.getSimpleName().toString();
                String typeFqn = param.asType().toString();
                if (typeFqn.contains("jakarta.data.Order")) {
                    return simpleName;
                }
            }
            return null;
        }
    }

    // ── Cursor-paged finder ──────────────────────────────────────────────

    /** Cursor-paged (keyset) finder ({@link Window.Cursor}). */
    private static final class CursorPageEmitter {

        private final SqlDialect dialect;
        private final SqlFormat format;
        private final SelectSql select;

        CursorPageEmitter(SqlDialect dialect, SqlFormat format, SelectSql select) {
            this.dialect = dialect;
            this.format = format;
            this.select = select;
        }

        /** The cursor key paths and directions: the sorts, then the optional id tie-breaker. */
        private record SortKeys(List<String> paths, List<Boolean> ascending) {
        }

        /** Per cursor key: the {@code ORDER BY} term (may be an alias) and the seek term (full expression). */
        private record SeekTerms(List<String> orderBy, List<String> seek) {
        }

        MethodSpec emitCursorPagedFinder(MethodSpec.Builder builder, RepositoryContext ctx, MethodContext method,
                                         LocalNames locals) {
            TypeDefinition entity = ctx.entity();
            ClassName entityType = ClassName.bestGuess(entity.typeName());
            List<SortSpec> sorts = method.sorts();

            // A to-many sort is aggregated: through a LEFT JOIN of the first sorted entity collection (which is
            // hydrated after the query), otherwise through a correlated subquery, which is computed inside the
            // grouped shell of that LEFT JOIN when there is one.
            boolean hasToManySort = sorts.stream().anyMatch(sort -> startsWithToMany(entity, sort.property()));
            TypeDefinition.Prop.EntityCollection hydration = hydrationCollection(entity, sorts);

            SqlBuilder sqlBuilder = new SqlBuilder(entity);
            sqlBuilder.dialect(dialect);
            sqlBuilder.format(format);
            QueryDefinition.Read shell = selectShellUnordered(method);
            SqlBuilder.CursorProjection projection = cursorProjection(entity, sqlBuilder, shell, sorts, hydration);
            // No projection: unpaged, unordered shell; seek and order are spliced below
            SqlFragment baseShell = projection != null ? projection.shell() : sqlBuilder.fragment(shell);

            SortKeys keys = sortKeys(entity, sorts, hasToManySort);
            SeekTerms terms = seekTerms(entity, sorts, sqlBuilder, projection, keys.paths().size() > sorts.size());
            // Shell + null-guarded keyset seek + ORDER BY, wrapped in a derived table when the seek compares
            // aggregates; core ANDs the seek onto the criteria (grouping an OR) and renders (and re-aliases) the
            // structured ORDER BY terms. The row cap and the cursor keys step aside for a criterion of the same name.
            Window.ParameterNames names = Window.ParameterNames.of(method.paramBindings());
            String seekStmt = sqlBuilder.pagedSeekStatement(baseShell, terms.seek(), keys.ascending(), true,
                    terms.orderBy(), seekAggregates(terms.seek(), projection),
                    dialect.quoteIdentifier(entity.tableName()), names);

            String seekConstName = ctx.registerConstant(method.sqlConstantBase("CURSOR_"), seekStmt);
            // Count SQL for the total (used when requestTotal)
            String countSql = select.buildCountSql(ctx, method);
            String countConstName = ctx.registerConstant(method.sqlConstantBase("COUNT_CURSOR_"), countSql);
            String pageRequestParam = findPageRequestParam(method);

            CodeBlock.Builder body = CodeBlock.builder();
            addContentQuery(body, ctx, method, seekConstName, pageRequestParam, terms.seek().size(), names, locals);
            if (hasToManySort) {
                // Hydrate every to-many collection on the entity, not only the one that drives the SQL
                // projection: a cursor key on an element-collection-only sort is read from this same
                // collection below, and an unhydrated collection reads back empty, yielding a null key that
                // corrupts keyset paging.
                body.addStatement("$L($L)", "hydrateList", locals.name("content"));
            }
            body.addStatement("$T<$T> $L = new $T<>()", List.class, CURSOR, locals.name("cursors"), ArrayList.class);
            if (!keys.paths().isEmpty()) {
                addCursorExtraction(body, entity, entityType, keys, locals);
            }
            addTotalAndReturn(body, method, pageRequestParam, countConstName, locals);

            builder.addCode(ExceptionTranslation.wrap(body.build(), locals.name("e")));
            return builder.build();
        }

        // ── SQL ──────────────────────────────────────────────────────────

        /** Whether {@code path} is a dotted path whose head is an entity or element collection. */
        private static boolean startsWithToMany(TypeDefinition entity, String path) {
            return path.contains(".") && entity.isToManyPath(path);
        }

        /** The entity collection of the first dotted sort path that starts with one, or {@code null}. */
        private static TypeDefinition.Prop.EntityCollection hydrationCollection(TypeDefinition entity,
                                                                                List<SortSpec> sorts) {
            for (SortSpec sort : sorts) {
                String path = sort.property();
                if (path.contains(".")
                        && entity.findProperty(pathHead(path)) instanceof TypeDefinition.Prop.EntityCollection ec) {
                    return ec;
                }
            }
            return null;
        }

        /**
         * The LEFT JOIN / WHERE / GROUP BY shell over {@code shell}'s criteria joining the hydrated collection, with
         * one aggregate per to-many sort in sort order (of the hydrated collection or of any other child table), or
         * {@code null} without a hydrated collection that has a resolved definition.
         */
        private static SqlBuilder.CursorProjection cursorProjection(TypeDefinition entity, SqlBuilder sqlBuilder,
                                                                    QueryDefinition.Read shell, List<SortSpec> sorts,
                                                                    TypeDefinition.Prop.EntityCollection hydration) {
            if (hydration == null || hydration.definition() == null) {
                return null;
            }
            List<SqlBuilder.ToManySort> toManySorts = new ArrayList<>();
            for (SortSpec sort : sorts) {
                SqlBuilder.ToManySort toManySort = toManySort(entity, sort);
                if (toManySort != null) {
                    toManySorts.add(toManySort);
                }
            }
            return sqlBuilder.cursorSortProjection(shell, hydration.definition().tableName(), hydration.fkColumn(),
                    hydration.name() + "_", toManySorts);
        }

        /** The sort paths and directions, plus the id (ascending) as a unique tail behind a to-many sort. */
        private static SortKeys sortKeys(TypeDefinition entity, List<SortSpec> sorts, boolean hasToManySort) {
            List<String> paths = new ArrayList<>();
            List<Boolean> ascending = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (SortSpec sort : sorts) {
                if (!seen.add(sort.property())) {
                    // Two cases with the same literal path would collide in the generated ValueReader
                    // switch (a javac "duplicate case label" error inside the generated file), so this
                    // is rejected here instead, before anything is generated.
                    throw new IllegalArgumentException("Cannot sort a cursor-paged read by '" + sort.property()
                            + "' more than once");
                }
                paths.add(sort.property());
                ascending.add(sort.ascending());
            }
            if (hasToManySort) {
                SortSpec lastSort = sorts.getLast();
                TypeDefinition.Prop.Id id = entity.id();
                String idPropName = id != null ? id.name() : null;
                if (idPropName != null && !(lastSort.property().equals(idPropName) && lastSort.ascending())) {
                    paths.add(idPropName);
                    ascending.add(true);
                }
            }
            return new SortKeys(paths, ascending);
        }

        /**
         * One ORDER BY term and one seek term per sort: for a to-many path the projection's alias and aggregate when
         * there is a projection, else a correlated subquery; for a root scalar or an embedded leaf, the quoted
         * column the path resolves to, through the same model navigation as every other path. With
         * {@code idTieBreaker}, the root-qualified id column is appended.
         */
        private SeekTerms seekTerms(TypeDefinition entity, List<SortSpec> sorts, SqlBuilder sqlBuilder,
                                    SqlBuilder.CursorProjection projection, boolean idTieBreaker) {
            List<String> orderByTerms = new ArrayList<>();
            List<String> seekTerms = new ArrayList<>();
            int aggIndex = 0;
            for (SortSpec sort : sorts) {
                SqlBuilder.ToManySort toManySort = toManySort(entity, sort);
                String orderByTerm;
                String seekTerm;
                if (toManySort == null) {
                    orderByTerm = dialect.quoteIdentifier(localSortColumn(entity, sort));
                    seekTerm = orderByTerm;
                } else if (projection != null) {
                    orderByTerm = projection.orderByTerms().get(aggIndex);
                    seekTerm = projection.seekTerms().get(aggIndex);
                    aggIndex++;
                } else {
                    orderByTerm = sqlBuilder.correlatedSort(toManySort.childTable(), toManySort.column(),
                            toManySort.fkColumn(), entity.tableName(), entity.idColumn(), toManySort.ascending());
                    seekTerm = orderByTerm;
                }
                orderByTerms.add(orderByTerm);
                seekTerms.add(seekTerm);
            }
            if (idTieBreaker) {
                // Qualified with the root table to avoid ambiguity with joined tables
                String qualifiedId = dialect.quoteIdentifier(entity.tableName()) + "."
                        + dialect.quoteIdentifier(entity.idColumn());
                orderByTerms.add(qualifiedId);
                seekTerms.add(qualifiedId);
            }
            return new SeekTerms(orderByTerms, seekTerms);
        }

        /**
         * The to-many key {@code sort} reads, resolved through the mapping like every other sort: the child table, its
         * foreign key to the root and the mapped column of the leaf ({@code workHistory.yearStart} reads
         * {@code year_start}, {@code stops.slot.startsAt} reads {@code slot_starts_at}); {@code null} unless the path
         * starts at an entity or element collection.
         *
         * @throws IllegalArgumentException when the path names no property behind its collection, or crosses another
         *                                  relation there; reported on the method, which is then skipped
         */
        private static SqlBuilder.ToManySort toManySort(TypeDefinition entity, SortSpec sort) {
            String path = sort.property();
            if (!startsWithToMany(entity, path)) {
                return null;
            }
            ColumnPlacement placement;
            try {
                placement = entity.resolve(path);
            } catch (UnknownAttributePathException unknown) {
                throw new IllegalArgumentException("Unknown sort property '" + path + "' on " + entity.typeName(),
                        unknown);
            }
            if (placement.edges().size() != 1) {
                throw new IllegalArgumentException("Cannot sort a cursor-paged read by '" + path
                        + "': it crosses another relation behind the collection");
            }
            JoinEdge edge = placement.edges().getFirst();
            return new SqlBuilder.ToManySort(edge.childTable(), edge.childColumn(), placement.leaf().column(),
                    sort.ascending());
        }

        /**
         * The mapped column of a sort path that is not a to-many key: a root scalar or an embedded leaf, resolved
         * through the mapping like every other sort ({@code fullName} reads {@code full_name}, {@code
         * address.zipCode} reads {@code address_zip_code}). Both are local — {@link ColumnPlacement#edges()} is
         * empty — because an embedded value object flattens into the owner's own table and never crosses a
         * relation. The path used to be rendered from its own Java text (dots flattened to underscores), which is
         * wrong the moment a segment is camelCase or the leaf lives behind an embedded prefix.
         *
         * @throws IllegalArgumentException when the path is unknown, or crosses a to-one association: a cursor seek
         *                                  needs that association's own join, and this emitter only tracks a join
         *                                  already crossed by a criterion, never one added purely for a sort
         */
        private static String localSortColumn(TypeDefinition entity, SortSpec sort) {
            String path = sort.property();
            ColumnPlacement placement;
            try {
                placement = entity.resolve(path);
            } catch (UnknownAttributePathException unknown) {
                throw new IllegalArgumentException("Unknown sort property '" + path + "' on " + entity.typeName(),
                        unknown);
            }
            if (!placement.local()) {
                throw new IllegalArgumentException("Cannot sort a cursor-paged read by '" + path
                        + "': it crosses a to-one association that this cursor sort does not join");
            }
            return placement.leaf().column();
        }

        /** The projection's aggregate seek terms when the seek compares MIN/MAX aggregates, else {@code null}. */
        private static List<String> seekAggregates(List<String> seekTerms, SqlBuilder.CursorProjection projection) {
            boolean hasAggregates = seekTerms.stream().anyMatch(term -> term.contains("MIN(") || term.contains("MAX("));
            return hasAggregates && projection != null ? projection.seekTerms() : null;
        }

        /** The segment before the first dot of a dotted path. */
        private static String pathHead(String path) {
            return path.substring(0, path.indexOf('.'));
        }

        // ── Method body ──────────────────────────────────────────────────

        /**
         * {@code var content = jdbcClient.sql(seek + LIMIT)} with the limit, cursor and predicate bindings, the
         * limit and the cursor keys bound under {@code names}.
         */
        private void addContentQuery(CodeBlock.Builder body, RepositoryContext ctx, MethodContext method,
                                     String seekConstName, String pageRequestParam, int cursorKeyCount,
                                     Window.ParameterNames names, LocalNames locals) {
            String sqlVar = locals.name("sql");
            String cursorVar = locals.name("c");
            String contentVar = locals.name("content");
            String hasNextVar = locals.name("hasNext");
            body.addStatement("$T $L = $L + $S", String.class, sqlVar, seekConstName,
                    dialect.limitClause(":" + names.limit()));
            body.add("var $L = $L\n", contentVar, locals.jdbcClient());
            body.add("    .sql($L)\n", sqlVar);
            // One extra row beyond the requested size: cursor paging has no COUNT-based alternative for
            // "is there a next page" (the count is of the WHOLE result, not of what lies beyond this page),
            // so an overfetched row is the only signal. It is trimmed off immediately below, before
            // hydration and before the cursor keys are read, so it never reaches the returned content, a
            // hydrated collection, the cursor-key list, or any other count.
            body.add("    .param($S, $L.size() + 1)\n", names.limit(), pageRequestParam);
            for (int i = 0; i < cursorKeyCount; i++) {
                body.add("    .param($S, $L.cursor().map($L -> $L.get($L)).orElse(null))\n",
                        names.cursor(i), pageRequestParam, cursorVar, cursorVar, i);
            }
            ParamBindingCode.append(body, method);
            body.add("    .query(new $T())\n", ctx.rowMapperType());
            body.addStatement("    .list()");
            body.addStatement("boolean $L = $L.size() > $L.size()", hasNextVar, contentVar, pageRequestParam);
            body.add("if ($L) {\n", hasNextVar);
            body.addStatement("    $L = $L.subList(0, $L.size())", contentVar, contentVar, pageRequestParam);
            body.add("}\n");
        }

        /** {@code sortPaths}, {@code sortDirs}, a {@code ValueReader} over the key paths, and one cursor per row. */
        private static void addCursorExtraction(CodeBlock.Builder body, TypeDefinition entity, ClassName entityType,
                                                SortKeys keys, LocalNames locals) {
            String sortPathsVar = locals.name("sortPaths");
            String sortDirsVar = locals.name("sortDirs");
            String accessVar = locals.name("access");
            String pathVar = locals.name("path");
            String rowVar = locals.name("row");
            addAsList(body, String.class, sortPathsVar, "$S", keys.paths());
            addAsList(body, Boolean.class, sortDirsVar, "$L", keys.ascending());

            // One classified access per key path (what kind of read this is), then each renders its own
            // switch-case arm (how that kind reads) - classification kept apart from rendering, instead of one
            // method that decides the kind and emits its code in the same breath.
            List<CursorKeyAccess> accesses = keys.paths().stream()
                    .map(path -> CursorKeyAccess.classify(entity, path))
                    .toList();

            body.add("$T<$T> $L = ($L, $L) -> {\n", VALUE_ACCESS, entityType, accessVar, pathVar,
                    locals.name("entity"));
            body.add("    return switch ($L) {\n", pathVar);
            for (CursorKeyAccess access : accesses) {
                access.renderCase(body, locals);
            }
            body.add("        default -> throw new $T($S + $L);\n",
                    IllegalArgumentException.class, "Unknown path: ", pathVar);
            body.add("    };\n");
            body.addStatement("};");

            body.addStatement("for ($T $L : $L) {\n" +
                    "    $L.add($T.forEntity($L, $L, $L, $L));\n" +
                    "}", entityType, rowVar, locals.name("content"), locals.name("cursors"), CURSOR_KEYS,
                    sortPathsVar, sortDirsVar, accessVar, rowVar);
        }

        /** {@code List<type> name = Arrays.asList(...);} with each value rendered by {@code format}. */
        private static void addAsList(CodeBlock.Builder body, Class<?> type, String name, String format,
                                      List<?> values) {
            body.add("$T<$T> $L = $T.asList(", List.class, type, name, Arrays.class);
            for (int i = 0; i < values.size(); i++) {
                if (i > 0) body.add(", ");
                body.add(format, values.get(i));
            }
            body.add(");\n");
        }

        /**
         * One cursor key path's read strategy, classified once by {@link #classify} from the entity and the path
         * alone, then rendered into its own {@code case} arm by {@link #renderCase}: a strategy object per kind
         * of path, instead of one method that both decides the kind and emits its code for every kind in the
         * same breath.
         *
         * <p>Exactly two kinds exist: {@link Chain}, a getter chain that never crosses a collection (a root
         * scalar is a getter chain of one, so the single- and multi-segment cases this replaces are one shape,
         * not two), and {@link ToMany}, a path that crosses an entity or element collection. A {@link ToMany}
         * access always yields the raw mapped list, matching {@code ValueReader}'s own contract ("a to-many path
         * yields its value list"); {@code CursorKeys.forEntity}'s {@code edgeOf} is the only place in the
         * codebase that reduces such a list to its MIN/MAX cursor edge, so that reduction is never duplicated
         * here.</p>
         */
        private sealed interface CursorKeyAccess permits CursorKeyAccess.Chain, CursorKeyAccess.ToMany {

            /** Appends this key's {@code case $S -> ...;} arm to the body of a {@code switch (path)}. */
            void renderCase(CodeBlock.Builder body, LocalNames locals);

            /** Classifies {@code path} on {@code entity} into the access that knows how to render itself. */
            static CursorKeyAccess classify(TypeDefinition entity, String path) {
                if (!path.contains(".") || !entity.isToManyPath(path)) {
                    return new Chain(path, List.of(path.split("\\.")));
                }
                List<String> segments = List.of(path.split("\\."));
                String elementTypeName = resolveCollectionElementType(entity, segments.getFirst());
                return new ToMany(path, segments.getFirst(), elementTypeName,
                        segments.subList(1, segments.size()));
            }

            /**
             * The element type of the collection named {@code head}. {@code classify} only calls this once
             * {@code entity.isToManyPath} has confirmed {@code head} is an entity or element collection property,
             * and both carry a non-null {@code javaType()} (or, for the former, a non-null composed definition),
             * so this never returns {@code null}.
             */
            private static String resolveCollectionElementType(TypeDefinition entity, String head) {
                TypeDefinition.Prop prop = entity.findProperty(head);
                if (prop instanceof TypeDefinition.Prop.EntityCollection ec) {
                    return ec.definition() != null ? ec.definition().typeName() : ec.javaType();
                }
                return ((TypeDefinition.Prop.ElementCollection) prop).javaType();
            }

            /** The getter name for {@code name}: {@code getName}. */
            private static String getterName(String name) {
                return "get" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
            }

            /**
             * A getter chain that never crosses a collection: {@code entity.getX()} for a root scalar
             * ({@code segments} holding its one name), or {@code entity.getX().getY()} for an embedded value
             * object or a to-one association leaf.
             */
            record Chain(String path, List<String> segments) implements CursorKeyAccess {
                @Override
                public void renderCase(CodeBlock.Builder body, LocalNames locals) {
                    StringBuilder chain = new StringBuilder(locals.name("entity"));
                    for (String segment : segments) {
                        chain.append('.').append(getterName(segment)).append("()");
                    }
                    body.add("        case $S -> $L;\n", path, chain.toString());
                }
            }

            /**
             * A to-many path: unwraps the collection, maps each element through the getter chain behind it, and
             * yields the raw mapped list (see the class-level note on why this never pre-aggregates).
             * {@code headSegment} is the collection property ({@code "lines"}); {@code elementSegments} are the
             * property names read off each element ({@code "product"}, or {@code "slot", "startsAt"} for a
             * nested embedded leaf).
             */
            record ToMany(String path, String headSegment, String elementTypeName, List<String> elementSegments)
                    implements CursorKeyAccess {
                @Override
                public void renderCase(CodeBlock.Builder body, LocalNames locals) {
                    String entityVar = locals.name("entity");
                    String headVar = locals.name("v0");
                    String itemVar = locals.name(headSegment + "i");
                    body.add("        case $S -> {\n", path);
                    body.add("            var $L = $L.$L();\n", headVar, entityVar, getterName(headSegment));
                    body.add("            if ($L instanceof $T) {\n", headVar, List.class);
                    body.add("                yield (($T<?>) $L).stream().map($L -> $L).toList();\n",
                            List.class, headVar, itemVar, elementChain(itemVar));
                    // A non-List collection getter (e.g. a Set-typed to-many) has no cursor edge to read.
                    body.add("            } else {\n");
                    body.add("                yield null;\n");
                    body.add("            }\n");
                    body.add("        }\n");
                }

                /** {@code ((Element) item).getB().getC()} for the segments after the collection head. */
                private String elementChain(String itemVar) {
                    StringBuilder chain =
                            new StringBuilder("((" + ClassName.bestGuess(elementTypeName) + ") " + itemVar + ")");
                    for (String segment : elementSegments) {
                        chain.append('.').append(getterName(segment)).append("()");
                    }
                    return chain.toString();
                }
            }
        }

        /** {@code long total = ...} (counted only when requested) and the returned {@code SimpleCursoredPage}. */
        private static void addTotalAndReturn(CodeBlock.Builder body, MethodContext method, String pageRequestParam,
                                              String countConstName, LocalNames locals) {
            String totalVar = locals.name("total");
            String hasNextVar = locals.name("hasNext");
            body.add("long $L = $L.requestTotal() ? $L.sql($L)", totalVar, pageRequestParam, locals.jdbcClient(),
                    countConstName);
            ParamBindingCode.append(body, method);
            body.add(".query($T.class).single() : 0", Long.class);
            body.addStatement("");
            body.addStatement("return new $T<>($L, $L, $L, $L, $L)",
                    SIMPLE_CURSORED_PAGE, pageRequestParam, locals.name("content"), locals.name("cursors"),
                    hasNextVar, totalVar);
        }    }
}
