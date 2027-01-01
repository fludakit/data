package io.github.fludakit.data.processor.emitter;

import com.squareup.javapoet.ClassName;
import com.squareup.javapoet.CodeBlock;
import com.squareup.javapoet.MethodSpec;
import io.github.fludakit.data.metadata.TypeDefinition;
import io.github.fludakit.data.processor.context.MethodContext;
import io.github.fludakit.data.processor.context.MethodContext.Operation;
import io.github.fludakit.data.processor.context.CascadePlan;
import io.github.fludakit.data.processor.context.CascadePlan.CascadeMode;
import io.github.fludakit.data.processor.context.CascadePlan.CascadeStep;
import io.github.fludakit.data.processor.context.RepositoryContext;
import io.github.fludakit.data.processor.support.ExceptionTranslation;
import io.github.fludakit.data.processor.support.MethodOverrides;
import io.github.fludakit.data.query.Predicate;
import io.github.fludakit.data.query.QueryDefinition;
import io.github.fludakit.data.query.ResultKind;
import io.github.fludakit.data.sql.SqlBuilder;
import io.github.fludakit.data.sql.SqlDialect;
import io.github.fludakit.data.sql.SqlFormat;
import io.github.fludakit.data.sql.UpsertForm;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;

/**
 * Generates method implementations for write operations: save, insert, update, and deleteById.
 *
 * <p>Dispatches on {@link Operation}. The cascade plan comes from
 * {@link CascadePlan#of(TypeDefinition, CascadePlan.WriteKind)}; the cascade / child-table
 * bodies and the parameter-binding helpers live in the nested classes {@link Cascades} and
 * {@link Bindings} (formerly {@code CascadeSupport} and {@code WriteSupport}). All SQL comes from {@link SqlBuilder}.
 * Insert/save branch on null id at emit time — no identity-generation metadata.</p>
 */
final class WriteEmitter {

    private final SqlDialect dialect;
    private final SqlFormat format;
    private final Types types;
    private final DeclaredType baseRepositoryType;
    private final DeclaredType repositoryOwnType;
    private final Bindings bindings;
    private final Cascades cascades;

    private static final ClassName GENERATED_KEY_HOLDER =
            ClassName.get("io.github.fludakit.jdbc.support", "GeneratedKeyHolder");

    private static final ClassName OPTIMISTIC_LOCKING_FAILURE_EXCEPTION =
            ClassName.get("jakarta.data.exceptions", "OptimisticLockingFailureException");

    WriteEmitter(SqlDialect dialect, SqlFormat format, Types types, Elements elements,
                        DeclaredType baseRepositoryType, DeclaredType repositoryOwnType) {
        this.dialect = dialect;
        this.format = format;
        this.types = types;
        this.baseRepositoryType = baseRepositoryType;
        this.repositoryOwnType = repositoryOwnType;
        this.bindings = new Bindings(elements);
        this.cascades = new Cascades(dialect, format, this.bindings);
    }

    private DeclaredType resolveTypeFor(ExecutableElement method) {
        if (method.getEnclosingElement().equals(repositoryOwnType.asElement())) {
            return repositoryOwnType;
        }
        return baseRepositoryType;
    }

    /**
     * Generates a method override for a write method.
     *
     * @return the method spec, or {@code null} if the method is not handled by this emitter
     */
    MethodSpec emit(RepositoryContext ctx, MethodContext method) {
        Operation op = method.operation();

        if (LifecycleEmitter.isBatchLifecycleMethod(method)) {
            return null;
        }

        LocalNames locals = LocalNames.of(method);
        if (op == Operation.SAVE) {
            return emitSave(ctx, method, locals);
        }
        if (op == Operation.INSERT) {
            return emitInsert(ctx, method, locals);
        }
        if (op == Operation.UPDATE) {
            return emitUpdate(ctx, method, locals);
        }
        if (op == Operation.DELETE && method.query() instanceof QueryDefinition.DeleteById) {
            return emitDeleteById(ctx, method, locals);
        }
        if (op == Operation.DELETE && method.query() instanceof QueryDefinition.DeleteWhere) {
            return emitDeleteBy(ctx, method, locals);
        }
        return null;
    }

    private MethodSpec emitSave(RepositoryContext ctx, MethodContext method, LocalNames locals) {
        MethodSpec.Builder builder = MethodOverrides.resolveOverride(
                method.method(), resolveTypeFor(method.method()), types,
                ClassName.bestGuess(ctx.entity().typeName()));
        TypeDefinition entity = ctx.entity();
        String entityVar = method.parameters().isEmpty() ? "entity"
                : method.parameters().getFirst().getSimpleName().toString();
        TypeDefinition.Prop.Id idProp = entity.id();
        String idTypeFqn = idProp != null ? idProp.javaType() : "java.lang.Long";
        TypeDefinition.Prop.Version versionProp = entity.version();
        boolean hasUpsert = dialect.upsertForm() != UpsertForm.NONE && versionProp == null;

        CascadePlan plan = CascadePlan.of(ctx.entity(), method.writeKind());

        String upsertSql;
        if (hasUpsert) {
            SqlBuilder sb = new SqlBuilder(entity);
            sb.dialect(dialect);
            sb.format(format);
            upsertSql = sb.upsert();
        } else {
            SqlBuilder sb = new SqlBuilder(entity);
            sb.dialect(dialect);
            sb.format(format);
            upsertSql = sb.update();
        }
        String upsertConstName = ctx.registerConstant(
                hasUpsert ? "UPSERT" : "UPDATE_FOR_SAVE", upsertSql);

        SqlBuilder insertSb = new SqlBuilder(entity);
        insertSb.dialect(dialect);
        insertSb.format(format);
        String insertConstName = ctx.registerConstant("INSERT", insertSb.insert(false));

        CodeBlock.Builder body = CodeBlock.builder();
        boolean returnsEntity = method.resultKind() == ResultKind.SINGLE;

        for (CascadeStep step : plan.steps()) {
            if (step.mode() == CascadeMode.PRE_INSERT) {
                cascades.emitPreInsertStep(body, step, ctx, entityVar, locals);
            }
        }

        // null id → insert + keyholder; id present → upsert/update
        String keysVar = locals.name("keys");
        body.add("if ($L.getId() == null) {\n", entityVar);
        body.add("    $T $L = new $T();\n", GENERATED_KEY_HOLDER, keysVar,
                GENERATED_KEY_HOLDER);
        body.add("    $L.sql($L)", locals.jdbcClient(), insertConstName);
        bindings.appendNonIdBindings(body, entity, entityVar);
        if (versionProp != null) {
            body.add(".param($S, $L.getVersion())", versionProp.name(), entityVar);
        }
        body.add(".update($L);\n", keysVar);
        bindings.applyGeneratedKey(body, entityVar, keysVar, idTypeFqn);
        body.add("} else {\n");
        if (versionProp == null) {
            body.add("    $L.sql($L)", locals.jdbcClient(), upsertConstName);
            bindings.appendAllBindings(body, entity, entityVar);
            body.add(".update();\n");
        } else {
            String rowsVar = locals.name("rows");
            body.add("    int $L = $L.sql($L)", rowsVar, locals.jdbcClient(), upsertConstName);
            bindings.appendAllBindings(body, entity, entityVar);
            body.add(".update();\n");
            body.add("    if ($L == 0) {\n", rowsVar);
            body.add("        throw new $T($S + $L.getId());\n", OPTIMISTIC_LOCKING_FAILURE_EXCEPTION,
                    "Optimistic locking failure updating " + simpleTypeName(entity.typeName()) + " id=", entityVar);
            body.add("    }\n");
            body.add("    $L.setVersion($L.getVersion() + 1);\n", entityVar, entityVar);
        }
        body.add("}");

        builder.addCode(ExceptionTranslation.wrap(body.build(), locals.name("e")));

        for (CascadeStep step : plan.steps()) {
            if (step.mode() != CascadeMode.PRE_INSERT) {
                cascades.emitPostCascadeStep(step, ctx, entityVar, locals, builder::addStatement);
            }
        }

        if (returnsEntity) {
            builder.addStatement("return $L", entityVar);
        }

        return builder.build();
    }

    private MethodSpec emitInsert(RepositoryContext ctx, MethodContext method, LocalNames locals) {
        MethodSpec.Builder builder = MethodOverrides.resolveOverride(
                method.method(), resolveTypeFor(method.method()), types,
                ClassName.bestGuess(ctx.entity().typeName()));
        TypeDefinition entity = ctx.entity();
        String entityVar = method.parameters().isEmpty() ? "entity"
                : method.parameters().getFirst().getSimpleName().toString();
        TypeDefinition.Prop.Id idProp = entity.id();
        String idTypeFqn = idProp != null ? idProp.javaType() : "java.lang.Long";
        TypeDefinition.Prop.Version versionProp = entity.version();

        CascadePlan plan = CascadePlan.of(ctx.entity(), method.writeKind());

        SqlBuilder sb = new SqlBuilder(entity);
        sb.dialect(dialect);
        sb.format(format);
        String insertWithoutId = ctx.registerConstant("INSERT", sb.insert(false));
        String insertWithId = ctx.registerConstant("INSERT_WITH_ID", sb.insert(true));

        CodeBlock.Builder body = CodeBlock.builder();
        boolean returnsEntity = method.resultKind() == ResultKind.SINGLE;

        for (CascadeStep step : plan.steps()) {
            if (step.mode() == CascadeMode.PRE_INSERT) {
                cascades.emitPreInsertStep(body, step, ctx, entityVar, locals);
            }
        }

        String keysVar = locals.name("keys");
        body.add("if ($L.getId() == null) {\n", entityVar);
        body.add("    $T $L = new $T();\n", GENERATED_KEY_HOLDER, keysVar,
                GENERATED_KEY_HOLDER);
        body.add("    $L.sql($L)", locals.jdbcClient(), insertWithoutId);
        bindings.appendNonIdBindings(body, entity, entityVar);
        if (versionProp != null) {
            body.add(".param($S, $L.getVersion())", versionProp.name(), entityVar);
        }
        body.add(".update($L);\n", keysVar);
        bindings.applyGeneratedKey(body, entityVar, keysVar, idTypeFqn);
        body.add("} else {\n");
        body.add("    $L.sql($L)", locals.jdbcClient(), insertWithId);
        bindings.appendAllBindings(body, entity, entityVar);
        body.add(".update();\n");
        body.add("}");

        builder.addCode(ExceptionTranslation.wrap(body.build(), locals.name("e")));

        for (CascadeStep step : plan.steps()) {
            if (step.mode() != CascadeMode.PRE_INSERT) {
                cascades.emitPostCascadeStep(step, ctx, entityVar, locals, builder::addStatement);
            }
        }

        if (returnsEntity) {
            builder.addStatement("return $L", entityVar);
        }

        return builder.build();
    }

    private MethodSpec emitUpdate(RepositoryContext ctx, MethodContext method, LocalNames locals) {
        MethodSpec.Builder builder = MethodOverrides.resolveOverride(
                method.method(), resolveTypeFor(method.method()), types,
                ClassName.bestGuess(ctx.entity().typeName()));
        TypeDefinition entity = ctx.entity();
        String entityVar = method.parameters().isEmpty() ? "entity"
                : method.parameters().getFirst().getSimpleName().toString();

        CascadePlan plan = CascadePlan.of(ctx.entity(), method.writeKind());

        SqlBuilder sb = new SqlBuilder(entity);
        sb.dialect(dialect);
        sb.format(format);
        String constName = ctx.registerConstant("UPDATE", sb.update());

        CodeBlock.Builder body = CodeBlock.builder();
        boolean returnsEntity = method.resultKind() == ResultKind.SINGLE;

        TypeDefinition.Prop.Version versionProp = entity.version();
        if (versionProp == null) {
            body.add("$L.sql($L)", locals.jdbcClient(), constName);
            bindings.appendNonIdBindings(body, entity, entityVar);
            body.add(".param($S, $L.getId()).update();\n", "id", entityVar);
        } else {
            String rowsVar = locals.name("rows");
            body.add("int $L = $L.sql($L)", rowsVar, locals.jdbcClient(), constName);
            bindings.appendNonIdBindings(body, entity, entityVar);
            body.add(".param($S, $L.getId()).param($S, $L.getVersion()).update();\n",
                    "id", entityVar, "version", entityVar);
            body.add("if ($L == 0) {\n", rowsVar);
            body.add("    throw new $T($S + $L.getId());\n", OPTIMISTIC_LOCKING_FAILURE_EXCEPTION,
                    "Optimistic locking failure updating " + simpleTypeName(entity.typeName()) + " id=", entityVar);
            body.add("}\n");
            body.add("$L.setVersion($L.getVersion() + 1);\n", entityVar, entityVar);
        }

        for (CascadeStep step : plan.steps()) {
            cascades.emitPostCascadeStep(step, ctx, entityVar, locals, code -> {
                body.add(code);
                body.add("\n");
            });
        }

        if (returnsEntity) body.add("return $L;", entityVar);

        builder.addCode(ExceptionTranslation.wrap(body.build(), locals.name("e")));
        return builder.build();
    }

    private MethodSpec emitDeleteById(RepositoryContext ctx, MethodContext method, LocalNames locals) {
        MethodSpec.Builder builder = MethodOverrides.resolveOverride(
                method.method(), resolveTypeFor(method.method()), types,
                ClassName.bestGuess(ctx.entity().typeName()));
        TypeDefinition entity = ctx.entity();

        CascadePlan plan = CascadePlan.of(ctx.entity(), method.writeKind());

        SqlBuilder sb = new SqlBuilder(entity);
        sb.dialect(dialect);
        sb.format(format);
        String constName = ctx.registerConstant("DELETE", sb.deleteById());

        String entityVar = method.parameters().isEmpty() ? "entity"
                : method.parameters().getFirst().getSimpleName().toString();
        String parentIdExpr = method.firstParameterIsEntity(entity) ? entityVar + ".getId()" : entityVar;

        CodeBlock.Builder body = CodeBlock.builder();
        cascades.emitCascadePreDelete(body, ctx, plan, parentIdExpr, locals);
        body.add("$L.sql($L).param($S, $L).update();\n", locals.jdbcClient(), constName, "id", parentIdExpr);
        cascades.emitCascadePostDelete(body, ctx, plan, locals);

        builder.addCode(ExceptionTranslation.wrap(body.build(), locals.name("e")));
        return builder.build();
    }

    private MethodSpec emitDeleteBy(RepositoryContext ctx, MethodContext method, LocalNames locals) {
        MethodSpec.Builder builder = MethodOverrides.resolveOverride(
                method.method(), resolveTypeFor(method.method()), types,
                ClassName.bestGuess(ctx.entity().typeName()));

        TypeDefinition entity = ctx.entity();
        SqlBuilder sqlBuilder = new SqlBuilder(entity);
        sqlBuilder.dialect(dialect);
        sqlBuilder.format(format);
        String sql = sqlBuilder.sql(method.query());
        String constName = ctx.registerConstant(method.sqlConstantBase(), sql);

        CodeBlock.Builder body = CodeBlock.builder();

        boolean isDeleteById = isDeleteByIdPredicate(entity, method);
        String parentIdExpr = isDeleteById ? idParamName(method, entity) : null;
        CascadePlan plan = isDeleteById ? CascadePlan.of(entity, method.writeKind()) : null;

        if (plan != null) {
            cascades.emitCascadePreDelete(body, ctx, plan, parentIdExpr, locals);
        }

        boolean isVoid = method.resultKind() == ResultKind.VOID;
        if (!isVoid) body.add("return ");
        body.add("$L\n", locals.jdbcClient());
        body.add("    .sql($L)\n", constName);
        ParamBindingCode.append(body, method);
        body.add("    .update();\n");

        if (plan != null) {
            cascades.emitCascadePostDelete(body, ctx, plan, locals);
        }

        builder.addCode(ExceptionTranslation.wrap(body.build(), locals.name("e")));
        return builder.build();
    }

    private static boolean isDeleteByIdPredicate(TypeDefinition entity, MethodContext method) {
        if (method.operation() != Operation.DELETE) return false;
        List<Predicate> preds = method.predicates();
        if (preds.size() != 1) return false;
        Predicate pred = preds.getFirst();
        TypeDefinition.Prop.Id id = entity.id();
        String idPropName = id != null ? id.name() : null;
        return idPropName != null && pred.property().equals(idPropName);
    }

    private static String idParamName(MethodContext method, TypeDefinition entity) {
        if (method.parameters().isEmpty()) return "id";
        String paramName = method.parameters().getFirst().getSimpleName().toString();
        return method.firstParameterIsEntity(entity) ? paramName + ".getId()" : paramName;
    }

    /**
     * The simple name of {@code fqn}, for a readable {@code OptimisticLockingFailureException}
     * message; computed once here at generation time rather than at runtime off the entity.
     */
    private static String simpleTypeName(String fqn) {
        int dot = fqn.lastIndexOf('.');
        return dot < 0 ? fqn : fqn.substring(dot + 1);
    }

    /**
     * Package-private pass-through to {@link Cascades#emitPostCascadeStep} for a method whose only parameter is
     * {@code entityVar}; kept so {@code WriteEmitterCascadeTest} can drive the post-cascade renderer directly.
     */
    void emitPostCascadeStep(CascadeStep step, RepositoryContext ctx, String entityVar,
                             Consumer<CodeBlock> sink) {
        cascades.emitPostCascadeStep(step, ctx, entityVar, new LocalNames(List.of(entityVar)), sink);
    }

    // ══ Cascade / child-table code (formerly CascadeSupport) ═══════════════
    private static final class Cascades {

        private final SqlDialect dialect;
        private final SqlFormat format;
        private final Bindings bindings;

        Cascades(SqlDialect dialect, SqlFormat format, Bindings bindings) {
            this.dialect = dialect;
            this.format = format;
            this.bindings = bindings;
        }

        /**
         * Generates code for a single PRE_INSERT cascade step (composition association).
         * Inserts the child before the root so its generated ID can be bound as FK on the root row.
         */
        void emitPreInsertStep(CodeBlock.Builder body, CascadeStep step, RepositoryContext ctx, String entityVar,
                               LocalNames locals) {
            if (!(step.prop() instanceof TypeDefinition.Prop.Association assoc)) return;
            if (!(step.target() instanceof TypeDefinition.Entity childEntity)) return;

            String childVar = entityVar + "." + assoc.name();

            SqlBuilder childSb = new SqlBuilder(childEntity);
            childSb.dialect(dialect);
            childSb.format(format);
            TypeDefinition.Prop.Id childIdProp = childEntity.id();
            String childIdTypeFqn = childIdProp != null ? childIdProp.javaType() : "java.lang.Long";
            String childInsertSql = childSb.insert(false);
            String childInsertConst = ctx.registerConstant(
                    "CASCADE_INSERT_" + assoc.name().toUpperCase(), childInsertSql);
            String childUpdateSql = childSb.update();
            String childUpdateConst = ctx.registerConstant(
                    "CASCADE_UPDATE_" + assoc.name().toUpperCase(), childUpdateSql);

            body.add("if ($L != null) {\n", childVar);

            for (CascadeStep child : step.children()) {
                if (child.mode() == CascadeMode.PRE_INSERT) {
                    emitPreInsertStep(body, child, ctx, childVar, locals);
                }
            }

            String keysVar = locals.name("childKeys_" + assoc.name());
            body.add("    if ($L.getId() == null) {\n", childVar);
            body.add("        $T $L = new $T();\n", GENERATED_KEY_HOLDER,
                    keysVar, GENERATED_KEY_HOLDER);
            body.add("        $L.sql($L)", locals.jdbcClient(), childInsertConst);
            bindings.appendNonIdBindings(body, childEntity, childVar);
            body.add(".update($L);\n", keysVar);
            bindings.applyGeneratedKey(body, childVar, keysVar, childIdTypeFqn);
            body.add("    } else {\n");
            body.add("        $L.sql($L)", locals.jdbcClient(), childUpdateConst);
            bindings.appendAllBindings(body, childEntity, childVar);
            body.add(".update();\n");
            body.add("    }\n");

            for (CascadeStep child : step.children()) {
                if (child.mode() != CascadeMode.PRE_INSERT) {
                    emitPostCascadeStep(child, ctx, childVar, locals, body::add);
                }
            }

            body.add("}\n");
        }

        /**
         * Renders one post-cascade step and hands it to the sink. A step that contributes no code is
         * skipped, so a sink never receives an empty statement.
         *
         * @param locals the names the method's body declares itself
         * @param sink   where the rendered step goes — a method body, a statement, or a loop body
         */
        void emitPostCascadeStep(CascadeStep step, RepositoryContext ctx, String entityVar, LocalNames locals,
                                 Consumer<CodeBlock> sink) {
            CodeBlock code = buildPostCascadeCodeBlock(step, ctx, entityVar, locals);
            if (!code.toString().isEmpty()) {
                sink.accept(code);
            }
        }

        private CodeBlock buildPostCascadeCodeBlock(CascadeStep step, RepositoryContext ctx, String entityVar,
                                                    LocalNames locals) {
            return switch (step.mode()) {
                case UPDATE -> buildCompositionUpdateCodeBlock(step, ctx, entityVar, locals);
                case DIFF_SYNC -> buildDiffSyncCodeBlock(step, ctx, entityVar, locals);
                case REPLACE -> {
                    if (step.prop() instanceof TypeDefinition.Prop.ElementCollection ec) {
                        yield buildElementCollectionReplaceCodeBlock(ctx, entityVar, ec, locals);
                    }
                    yield CodeBlock.builder().build();
                }
                case CASCADE_DELETE -> buildCascadeDeleteCodeBlock(step, ctx, entityVar + ".getId()", locals);
                default -> CodeBlock.builder().build();
            };
        }

        private CodeBlock buildCompositionUpdateCodeBlock(CascadeStep step, RepositoryContext ctx, String entityVar,
                                                          LocalNames locals) {
            if (!(step.prop() instanceof TypeDefinition.Prop.Association assoc)) return CodeBlock.builder().build();
            if (!(step.target() instanceof TypeDefinition.Entity childEntity)) return CodeBlock.builder().build();

            String childVar = entityVar + "." + assoc.name();

            SqlBuilder childSb = new SqlBuilder(childEntity);
            childSb.dialect(dialect);
            childSb.format(format);
            String childUpdateSql = childSb.update();
            String childUpdateConst = ctx.registerConstant(
                    "CASCADE_UPDATE_" + assoc.name().toUpperCase(), childUpdateSql);

            CodeBlock.Builder cascade = CodeBlock.builder();
            cascade.add("if ($L != null) {\n", childVar);
            cascade.add("    $L.sql($L)", locals.jdbcClient(), childUpdateConst);
            bindings.appendAllBindings(cascade, childEntity, childVar);
            cascade.add(".update();\n");

            for (CascadeStep child : step.children()) {
                emitPostCascadeStep(child, ctx, childVar, locals, code -> {
                    cascade.add(code);
                    cascade.add("\n");
                });
            }

            cascade.add("}");
            return cascade.build();
        }

        private CodeBlock buildDiffSyncCodeBlock(CascadeStep step, RepositoryContext ctx, String entityVar,
                                                 LocalNames locals) {
            if (!(step.prop() instanceof TypeDefinition.Prop.EntityCollection ec)) return CodeBlock.builder().build();
            if (!(step.target() instanceof TypeDefinition.Entity childEntity)) return CodeBlock.builder().build();

            String collectionGetter = entityVar + "." + bindings.getter(ec.name()) + "()";
            String childVar = locals.name("child_" + ec.name());
            String existingIdsVar = locals.name("existingIds_" + ec.name());
            String currentIdsVar = locals.name("currentIds_" + ec.name());
            String keysVar = locals.name("ecKeys_" + ec.name());
            String orphanIdVar = locals.name("orphanId");
            String parentIdExpr = entityVar + ".getId()";

            String inverseName = Bindings.findInverseRelationName(childEntity, ctx.entity().typeName());

            SqlBuilder childSb = new SqlBuilder(childEntity);
            childSb.dialect(dialect);
            childSb.format(format);
            TypeDefinition.Prop.Id childIdProp = childEntity.id();
            String childIdTypeFqn = childIdProp != null ? childIdProp.javaType() : "java.lang.Long";
            String childInsertSql = childSb.insert(false);
            String childInsertConst = ctx.registerConstant(
                    "EC_INSERT_" + ec.name().toUpperCase(), childInsertSql);

            String childUpdateSql = childSb.update();
            String childUpdateConst = ctx.registerConstant(
                    "EC_UPDATE_" + ec.name().toUpperCase(), childUpdateSql);

            String deleteSql = childSb.deleteChildByIdAndFk(childEntity.tableName(), childEntity.idColumn(), ec.fkColumn());
            String deleteConst = ctx.registerConstant("EC_DELETE_" + ec.name().toUpperCase(), deleteSql);

            String selectIdsSql = childSb.selectChildIds(childEntity.tableName(), childEntity.idColumn(), ec.fkColumn());
            String selectIdsConst = ctx.registerConstant("EC_IDS_" + ec.name().toUpperCase(), selectIdsSql);

            CodeBlock.Builder cascade = CodeBlock.builder();

            ClassName childIdType = ClassName.bestGuess(childIdTypeFqn);
            cascade.add("$T<$T> $L = new $T<>($L\n",
                    java.util.Set.class, childIdType, existingIdsVar, java.util.HashSet.class, locals.jdbcClient());
            cascade.add("    .sql($L)\n", selectIdsConst);
            cascade.add("    .param($S, $L)\n", "parentId", parentIdExpr);
            cascade.add("    .query($T.class)\n", childIdType);
            cascade.add("    .list());\n");

            cascade.add("$T<$T> $L = new $T<>();\n",
                    java.util.Set.class, childIdType, currentIdsVar, java.util.HashSet.class);

            cascade.add("if ($L != null) {\n", collectionGetter);
            cascade.add("    for (var $L : $L) {\n", childVar, collectionGetter);

            cascade.add("        if ($L.getId() == null) {\n", childVar);
            cascade.add("            $T $L = new $T();\n", GENERATED_KEY_HOLDER,
                    keysVar, GENERATED_KEY_HOLDER);
            cascade.add("            $L.sql($L)", locals.jdbcClient(), childInsertConst);
            bindings.appendChildNonIdBindings(cascade, childEntity, childVar, parentIdExpr, inverseName, ec.fkColumn());
            cascade.add(".update($L);\n", keysVar);
            bindings.applyGeneratedKey(cascade, childVar, keysVar, childIdTypeFqn);
            cascade.add("        } else {\n");
            cascade.add("            $L.sql($L)", locals.jdbcClient(), childUpdateConst);
            bindings.appendChildPropBindings(cascade, childEntity, childVar, parentIdExpr, inverseName, ec.fkColumn());
            cascade.add(".update();\n");
            cascade.add("        }\n");
            cascade.add("        $L.add($L.getId());\n", currentIdsVar, childVar);

            for (CascadeStep child : step.children()) {
                emitCascadeStepIntoLoop(cascade, child, ctx, childVar, locals);
            }

            cascade.add("    }\n");
            cascade.add("}\n");

            cascade.add("$L.removeAll($L);\n", existingIdsVar, currentIdsVar);
            cascade.add("for ($T $L : $L) {\n", childIdType, orphanIdVar, existingIdsVar);
            cascade.add("    $L.sql($L).param($S, $L).param($S, $L).update();\n",
                    locals.jdbcClient(), deleteConst, "childId", orphanIdVar, "parentId", parentIdExpr);
            cascade.add("}");

            return cascade.build();
        }

        private void emitCascadeStepIntoLoop(CodeBlock.Builder body, CascadeStep step, RepositoryContext ctx,
                                             String entityVar, LocalNames locals) {
            if (step.mode() == CascadeMode.PRE_INSERT) {
                emitPreInsertStep(body, step, ctx, entityVar, locals);
            } else {
                emitPostCascadeStep(step, ctx, entityVar, locals, body::add);
            }
        }

        private CodeBlock buildCascadeDeleteCodeBlock(CascadeStep step, RepositoryContext ctx, String parentIdExpr,
                                                      LocalNames locals) {
            if (step.prop() instanceof TypeDefinition.Prop.EntityCollection ec
                    && step.target() instanceof TypeDefinition.Entity childEntity) {
                SqlBuilder childSb = new SqlBuilder(childEntity);
                childSb.dialect(dialect);
                childSb.format(format);
                String deleteSql = childSb.deleteByFk(childEntity.tableName(), ec.fkColumn());
                String deleteConst = ctx.registerConstant("EC_COLL_DELETE_" + ec.name().toUpperCase(), deleteSql);
                return CodeBlock.builder().add("$L.sql($L).param($S, $L).update()",
                        locals.jdbcClient(), deleteConst, "parentId", parentIdExpr).build();
            }
            return CodeBlock.builder().build();
        }

        private CodeBlock buildElementCollectionReplaceCodeBlock(RepositoryContext ctx, String entityVar,
                                                                 TypeDefinition.Prop.ElementCollection ec,
                                                                 LocalNames locals) {
            String getterName = entityVar + ".get" + bindings.capitalize(ec.name()) + "()";
            String parentIdExpr = entityVar + ".getId()";

            TypeDefinition elementType = ec.definition();
            if (elementType == null) return CodeBlock.builder().build();

            String elementVar = locals.name("element");
            // A record-backed element type's own top-level properties read back through the bare
            // accessor (issue #4); they are always scalars only (nested embedding, associations and
            // list fields are all rejected inside a record VO at scan time), but classifying through
            // the SAME record-aware overload keeps this in one place rather than re-deriving it.
            boolean elementRecordBacked = elementType instanceof TypeDefinition.ValueObject elementVo
                    && elementVo.recordBacked();
            List<Leaf> leaves = new ArrayList<>();
            for (TypeDefinition.Prop prop : elementType.properties()) {
                Bindings.PropBinding binding = Bindings.PropBinding.classify(prop, bindings, elementRecordBacked);
                if (binding != null) {
                    flattenLeaves(binding, leaves, elementVar, "");
                }
            }

            List<String> columns = new ArrayList<>();
            columns.add(ec.fkColumn());
            List<String> params = new ArrayList<>();
            params.add("parentId");
            for (Leaf leaf : leaves) {
                columns.add(leaf.columnName());
                params.add(leaf.columnName());
            }

            SqlBuilder childSb = new SqlBuilder(ctx.entity());
            childSb.dialect(dialect);
            childSb.format(format);
            String insertSql = childSb.insertColumns(ec.childTable(), columns, params);
            String insertConst = ctx.registerConstant("EC_INSERT_" + ec.name().toUpperCase(), insertSql);

            String deleteSql = childSb.deleteByFk(ec.childTable(), ec.fkColumn());
            String deleteConst = ctx.registerConstant("EC_DELETE_" + ec.name().toUpperCase(), deleteSql);

            CodeBlock.Builder cascade = CodeBlock.builder();
            cascade.add("$L.sql($L).param($S, $L).update();\n",
                    locals.jdbcClient(), deleteConst, "parentId", parentIdExpr);
            cascade.add("if ($L != null) {\n", getterName);
            cascade.add("    for (var $L : $L) {\n", elementVar, getterName);
            cascade.add("        $L.sql($L)", locals.jdbcClient(), insertConst);
            cascade.add(".param($S, $L)", "parentId", parentIdExpr);
            for (Leaf leaf : leaves) {
                cascade.add(".param($S, $L)", leaf.columnName(), leaf.binding());
            }
            cascade.add(".update();\n");
            cascade.add("    }\n");
            cascade.add("}");

            return cascade.build();
        }

        private record Leaf(String columnName, String binding) {
        }

        /**
         * Flattens one classified {@link Bindings.PropBinding} into this element collection's
         * {@code Leaf} list, walking the SAME classification {@link Bindings.PropBinding#classify}
         * already computes for the root-entity and child-entity write paths — one pass over
         * {@link TypeDefinition#properties()}, in true declaration order — instead of the three
         * separate {@code instanceof} passes (association, then scalar, then embedded) this method
         * used to re-derive that same classification with, on its own, before today's
         * {@code TypeDefinition#properties()} fix made the two agree on order.
         *
         * <p>The binding-expression STRING is still built HERE, not via {@link Bindings.PropBinding#bind}:
         * {@code bind}'s own null-guard convention (an accumulated {@code nullGuard} ternary, re-applied
         * at every nesting level) renders differently from the chain-based ternary a {@code Leaf} needs
         * (a fresh {@code chain == null ? null : …} built from the immediate parent getter, not an
         * OR-accumulated guard) once nesting goes two levels deep. Reusing {@code bind} would silently
         * change the generated child-table INSERT text this method must keep byte-identical to what the
         * three-pass {@code collectLeaves} it replaces used to produce.</p>
         */
        private void flattenLeaves(Bindings.PropBinding binding, List<Leaf> leaves, String chain,
                                   String columnPrefix) {
            if (binding instanceof Bindings.PropBinding.Column col) {
                String columnName = Bindings.qualify(columnPrefix, col.columnName());
                String getterCall = chain + "." + col.getterName() + "()";
                String leafBinding;
                if (col.isEnum()) {
                    leafBinding = getterCall + " == null ? null : " + getterCall + ".name()";
                } else if (columnPrefix.isEmpty()) {
                    leafBinding = getterCall;
                } else {
                    leafBinding = chain + " == null ? null : " + getterCall;
                }
                leaves.add(new Leaf(columnName, leafBinding));
            } else if (binding instanceof Bindings.PropBinding.ForeignKey fk) {
                String columnName = Bindings.qualify(columnPrefix, fk.columnName());
                String getterCall = chain + "." + fk.getterName() + "()";
                String leafBinding = columnPrefix.isEmpty()
                        ? getterCall + " == null ? null : " + getterCall + ".getId()"
                        : chain + " == null ? null : " + getterCall + " == null ? null : " + getterCall + ".getId()";
                leaves.add(new Leaf(columnName, leafBinding));
            } else if (binding instanceof Bindings.PropBinding.ValueObject vo) {
                String newChain = chain + "." + vo.getterName() + "()";
                String newPrefix = Bindings.qualify(columnPrefix, vo.name());
                for (Bindings.PropBinding child : vo.children()) {
                    flattenLeaves(child, leaves, newChain, newPrefix);
                }
            }
        }

        void emitCascadePreDelete(CodeBlock.Builder body, RepositoryContext ctx, CascadePlan plan,
                                  String parentIdExpr, LocalNames locals) {
            SqlBuilder lifecycle = new SqlBuilder(ctx.entity());
            lifecycle.dialect(dialect);
            lifecycle.format(format);

            for (CascadeStep step : plan.steps()) {
                if (step.mode() != CascadeMode.CASCADE_DELETE
                        || !(step.prop() instanceof TypeDefinition.Prop.Association assoc)) {
                    continue;
                }
                if (!(step.target() instanceof TypeDefinition.Entity)) {
                    continue;
                }
                String loadSql = lifecycle.selectForeignKey(assoc.fkColumn());
                String loadConst = ctx.registerConstant("LOAD_FK_" + assoc.name().toUpperCase(), loadSql);
                body.add("Long $L = $L.sql($L).param($S, $L).query(Long.class).single();\n",
                        locals.name("childId_" + assoc.name()), locals.jdbcClient(), loadConst, "id", parentIdExpr);
            }

            for (CascadeStep step : plan.steps()) {
                if (step.mode() != CascadeMode.CASCADE_DELETE
                        || step.prop() instanceof TypeDefinition.Prop.Association) {
                    continue;
                }
                String table;
                String fkColumn;
                String constBase;
                if (step.prop() instanceof TypeDefinition.Prop.ElementCollection ec) {
                    table = ec.childTable();
                    fkColumn = ec.fkColumn();
                    constBase = "EC_DELETE_" + ec.name().toUpperCase();
                } else if (step.prop() instanceof TypeDefinition.Prop.EntityCollection coll
                        && step.target() instanceof TypeDefinition.Entity child) {
                    table = child.tableName();
                    fkColumn = coll.fkColumn();
                    constBase = "EC_COLL_DELETE_" + coll.name().toUpperCase();
                } else {
                    continue;
                }
                String deleteSql = lifecycle.deleteByFk(table, fkColumn);
                String deleteConst = ctx.registerConstant(constBase, deleteSql);
                body.add("$L.sql($L).param($S, $L).update();\n", locals.jdbcClient(), deleteConst, "parentId",
                        parentIdExpr);
            }
        }

        void emitCascadePostDelete(CodeBlock.Builder body, RepositoryContext ctx, CascadePlan plan,
                                   LocalNames locals) {
            for (CascadeStep step : plan.steps()) {
                if (step.mode() != CascadeMode.CASCADE_DELETE
                        || !(step.prop() instanceof TypeDefinition.Prop.Association assoc)) {
                    continue;
                }
                if (!(step.target() instanceof TypeDefinition.Entity childEntity)) {
                    continue;
                }
                SqlBuilder childSql = new SqlBuilder(childEntity);
                childSql.dialect(dialect);
                childSql.format(format);
                String deleteSql = childSql.deleteById();
                String deleteConst = ctx.registerConstant("CASCADE_DELETE_" + assoc.name().toUpperCase(), deleteSql);
                String childIdVar = locals.name("childId_" + assoc.name());
                body.add("if ($L != null) {\n", childIdVar)
                        .add("    $L.sql($L).param($S, $L).update();\n",
                                locals.jdbcClient(), deleteConst, "id", childIdVar)
                        .add("}\n");
            }
        }
    }

    // ══ Parameter binding & naming helpers (formerly WriteSupport) ═════════
    private static final class Bindings {

        private final Elements elements;

        /** @param elements may be {@code null} (tests); only {@link #isEnum} dereferences it. */
        Bindings(Elements elements) {
            this.elements = elements;
        }

        /** Appends .param() calls for ALL columns (id + non-id props). */
        void appendAllBindings(CodeBlock.Builder body, TypeDefinition entity, String varName) {
            TypeDefinition.Prop.Id idProp = entity.id();
            if (idProp != null) {
                body.add(".param($S, $L.getId())", idProp.name(), varName);
            }
            TypeDefinition.Prop.Version versionProp = entity.version();
            if (versionProp != null) {
                body.add(".param($S, $L.getVersion())", versionProp.name(), varName);
            }
            appendPropBindings(body, entity, varName);
        }

        /** Appends .param() calls for non-id columns only. */
        void appendNonIdBindings(CodeBlock.Builder body, TypeDefinition entity, String varName) {
            appendPropBindings(body, entity, varName);
        }

        /**
         * Appends .param() calls for all props of a child entity in an entity collection.
         * The inverse FK (back-reference to parent) is bound to the parent's ID.
         */
        void appendChildPropBindings(CodeBlock.Builder body, TypeDefinition.Entity childEntity,
                                     String childVar, String parentIdExpr,
                                     String inverseName, String fkColumn) {
            TypeDefinition.Prop.Id idProp = childEntity.id();
            if (idProp != null) {
                body.add(".param($S, $L.getId())", idProp.name(), childVar);
            }
            for (TypeDefinition.Prop prop : childEntity.properties()) {
                appendChildPropBinding(body, prop, childVar, parentIdExpr, inverseName, fkColumn);
            }
        }

        /**
         * Appends .param() calls for non-id props of a child entity in an entity collection.
         * The inverse FK (back-reference to parent) is bound to the parent's ID.
         */
        void appendChildNonIdBindings(CodeBlock.Builder body, TypeDefinition.Entity childEntity,
                                      String childVar, String parentIdExpr,
                                      String inverseName, String fkColumn) {
            for (TypeDefinition.Prop prop : childEntity.properties()) {
                appendChildPropBinding(body, prop, childVar, parentIdExpr, inverseName, fkColumn);
            }
        }

        private void appendChildPropBinding(CodeBlock.Builder body, TypeDefinition.Prop prop, String ownerExpr,
                                            String parentIdExpr, String inverseName, String fkColumn) {
            // The inverse fk only ever shows up as a top-level child property, bound to the parent id
            // already in hand rather than read back off the child's own (possibly unset) association
            // field; nothing below needs that extrinsic wiring, so it is resolved here, before
            // classification runs, instead of as a branch inside the classified binding itself.
            if (prop instanceof TypeDefinition.Prop.Association assoc
                    && (assoc.name().equals(inverseName) || (fkColumn != null && fkColumn.equals(assoc.fkColumn())))) {
                body.add(".param($S, $L)", assoc.name(), parentIdExpr);
                return;
            }
            PropBinding binding = PropBinding.classify(prop, this);
            if (binding != null) {
                binding.bind(body, "", ownerExpr, null);
            }
        }

        private void appendPropBindings(CodeBlock.Builder body, TypeDefinition entity, String varName) {
            for (TypeDefinition.Prop prop : entity.properties()) {
                PropBinding binding = PropBinding.classify(prop, this);
                if (binding != null) {
                    binding.bind(body, "", varName, null);
                }
            }
        }

        /**
         * The write-time binding for one property: classified once, from the property alone, by
         * {@link #classify}, then rendered into its own {@code .param(...)} call(s) by {@link #bind}. The
         * three kinds below were previously re-derived — slightly differently each time — by three
         * separate {@code instanceof} chains ({@code appendPropBindings}, {@code appendChildPropBinding}
         * and {@code appendRelationBinding} itself); they are now classified in exactly one place:
         *
         * <ul>
         *     <li>{@link Column} — a scalar leaf, bound directly (with enum {@code .name()} handling).</li>
         *     <li>{@link ForeignKey} — a to-one association with its own fk column, bound as the
         *     target's id.</li>
         *     <li>{@link ValueObject} — an embedded value object, which owns ONE recursive classify+bind
         *     of its own properties rather than a second, hand-rolled {@code instanceof} chain.</li>
         * </ul>
         *
         * <p>A property that contributes no {@code .param()} call at all — the id (bound separately by
         * the caller), a to-many collection (cascaded elsewhere), a plain association with no fk column, or
         * an embed with no definition — classifies to {@code null}; every caller already treats a
         * {@code null} binding as a no-op, matching what the three original dispatches silently skipped.</p>
         *
         * <p>{@code columnPrefix}/{@code ownerExpr}/{@code nullGuard} are supplied at {@link #bind} time,
         * not baked in at classification time: the same classified scalar or association is rendered with
         * a different prefix/owner/guard depending on how deep the enclosing recursion has gone, exactly as
         * {@code appendColumnBinding}/{@code appendRelationBinding} used to thread that state as
         * parameters.</p>
         */
        private sealed interface PropBinding
                permits PropBinding.Column, PropBinding.ForeignKey, PropBinding.ValueObject {

            /** Appends this property's {@code .param(...)} call(s) under the given prefix/owner/guard. */
            void bind(CodeBlock.Builder body, String columnPrefix, String ownerExpr, String nullGuard);

            /**
             * Classifies {@code prop}, or returns {@code null} when it contributes no write binding at all.
             * {@code ctx} supplies {@link Bindings#getter} and {@link Bindings#isEnum}, baked into the
             * returned binding (and, for {@link ValueObject}, into its whole classified child tree) so
             * {@link #bind} never needs {@code ctx} again. Every caller outside this file uses THIS
             * overload, which is never itself a property of a record-backed value object (an
             * entity/aggregate owner can never be one), so it always classifies with the ordinary
             * {@code getXxx()} accessor.
             */
            static PropBinding classify(TypeDefinition.Prop prop, Bindings ctx) {
                return classify(prop, ctx, false);
            }

            /**
             * The real classifier. {@code ownerRecordBacked} is {@code true} exactly when {@code prop} is
             * itself a property of a record-backed value object, in which case its accessor is the BARE
             * property name (issue #4's record shape), not a {@code getXxx()} getter — {@link Bindings#getter}
             * is parameterized on this flag rather than gaining a fourth {@link PropBinding} variant. Two
             * callers flip it to {@code true}: {@link #classifyChildren}, recursing into an embedded value
             * object's own children when THAT value object is record-backed, and {@code Cascades}'s
             * element-collection leaf flattening, classifying a record-backed element type's OWN top-level
             * properties the same way. Every other caller keeps using the 2-arg overload above, which is
             * always {@code false}.
             */
            static PropBinding classify(TypeDefinition.Prop prop, Bindings ctx, boolean ownerRecordBacked) {
                return switch (prop) {
                    case null -> null;
                    case TypeDefinition.Prop.Scalar s -> new Column(s.name(), s.columnName(),
                            ctx.getter(s.name(), ownerRecordBacked), ctx.isEnum(s.javaType()));
                    case TypeDefinition.Prop.Association a when a.fkColumn() != null -> new ForeignKey(
                            a.name(), a.fkColumn(), ctx.getter(a.name(), ownerRecordBacked));
                    case TypeDefinition.Prop.Association a -> null;
                    case TypeDefinition.Prop.Embedded e when e.definition() != null -> new ValueObject(
                            e.name(), ctx.getter(e.name(), ownerRecordBacked), classifyChildren(e.definition(), ctx));
                    case TypeDefinition.Prop.Embedded e -> null;
                    case TypeDefinition.Prop.Id id -> null;
                    case TypeDefinition.Prop.EntityCollection ec -> null;
                    case TypeDefinition.Prop.ElementCollection ec -> null;
                    case TypeDefinition.Prop.Version v -> null;
                };
            }

            /**
             * Classifies every child property of an embedded value object, dropping the ones that bind
             * nothing. {@code definition} is the EMBEDDED value object whose children these are, so its
             * own {@link TypeDefinition.ValueObject#recordBacked()} — when it is one; an
             * {@code EntityCollection}'s definition never is — decides whether every child below reads
             * back through a bare record accessor or an ordinary getter.
             */
            private static List<PropBinding> classifyChildren(TypeDefinition definition, Bindings ctx) {
                boolean recordBacked = definition instanceof TypeDefinition.ValueObject vo && vo.recordBacked();
                List<PropBinding> children = new ArrayList<>();
                for (TypeDefinition.Prop child : definition.properties()) {
                    PropBinding binding = classify(child, ctx, recordBacked);
                    if (binding != null) {
                        children.add(binding);
                    }
                }
                return children;
            }

            /**
             * A scalar column: {@code .param(name, owner.getX())}, with enum {@code .name()} handling.
             * {@code columnName} is the property's own column — distinct from {@code name}, the write-time
             * PARAM key {@link #bind} uses (the entity/child-table SQL from {@code SqlBuilder} binds
             * placeholders by property name, not column name). {@link #bind} itself never reads
             * {@code columnName}; it is carried so a consumer that binds by COLUMN name instead —
             * {@code Cascades#flattenLeaves}, the element-collection child-table leaf builder — can share
             * this same classification without re-deriving it.
             */
            record Column(String name, String columnName, String getterName, boolean isEnum) implements PropBinding {
                @Override
                public void bind(CodeBlock.Builder body, String columnPrefix, String ownerExpr, String nullGuard) {
                    String paramName = qualify(columnPrefix, name);
                    String leafGetter = ownerExpr + "." + getterName + "()";
                    if (nullGuard == null) {
                        if (isEnum) {
                            body.add(".param($S, $L == null ? null : $L.name())", paramName, leafGetter, leafGetter);
                        } else {
                            body.add(".param($S, $L)", paramName, leafGetter);
                        }
                    } else {
                        String guarded = nullGuard + " ? null : " + leafGetter;
                        if (isEnum) {
                            body.add(".param($S, ($L) == null ? null : ($L).name())", paramName, guarded, guarded);
                        } else {
                            body.add(".param($S, $L)", paramName, guarded);
                        }
                    }
                }
            }

            /**
             * A to-one association's own fk column, bound as the target's id. {@code columnName} is the
             * fk column itself, carried alongside {@code name} (the write-time param key) for the same
             * reason as {@link Column#columnName}.
             */
            record ForeignKey(String name, String columnName, String getterName) implements PropBinding {
                @Override
                public void bind(CodeBlock.Builder body, String columnPrefix, String ownerExpr, String nullGuard) {
                    String paramName = qualify(columnPrefix, name);
                    String assocGetter = ownerExpr + "." + getterName + "()";
                    if (nullGuard == null) {
                        body.add(".param($S, $L == null ? null : $L.getId())", paramName, assocGetter, assocGetter);
                    } else {
                        body.add(".param($S, $L || $L == null ? null : $L.getId())",
                                paramName, nullGuard, assocGetter, assocGetter);
                    }
                }
            }

            /**
             * An embedded value object: binds nothing itself, but recurses into its pre-classified
             * {@code children} with an accumulated column prefix and null guard — the ONE recursive
             * descent this hierarchy needed, replacing the second, slightly different {@code instanceof}
             * chain that used to live inside {@code appendRelationBinding}'s embedded branch.
             */
            record ValueObject(String name, String getterName, List<PropBinding> children) implements PropBinding {
                @Override
                public void bind(CodeBlock.Builder body, String columnPrefix, String ownerExpr, String nullGuard) {
                    String childPrefix = qualify(columnPrefix, name);
                    String childOwner = ownerExpr + "." + getterName + "()";
                    String childGuard = nullGuard == null
                            ? childOwner + " == null"
                            : nullGuard + " || " + childOwner + " == null";
                    for (PropBinding child : children) {
                        child.bind(body, childPrefix, childOwner, childGuard);
                    }
                }
            }
        }

        /**
         * Applies a {@code GeneratedKeyHolder} key onto {@code entityVar.setId(...)}.
         * Cast details follow {@code idTypeFqn}; this is not an identity-generation strategy.
         */
        void applyGeneratedKey(CodeBlock.Builder body, String entityVar, String keysVar, String idTypeFqn) {
            body.add("if ($L.getKey() != null) {\n", keysVar);
            switch (idTypeFqn) {
                case "java.lang.Integer", "int" ->
                        body.add("    $L.setId((($T) $L.getKey()).intValue());\n",
                                entityVar, Number.class, keysVar);
                case "java.lang.Short", "short" ->
                        body.add("    $L.setId((($T) $L.getKey()).shortValue());\n",
                                entityVar, Number.class, keysVar);
                case "java.lang.Long", "long" ->
                        body.add("    $L.setId((($T) $L.getKey()).longValue());\n",
                                entityVar, Number.class, keysVar);
                default ->
                        body.add("    $L.setId(($T) $L.getKey());\n",
                                entityVar, ClassName.bestGuess(idTypeFqn), keysVar);
            }
            body.add("}\n");
        }

        /**
         * Finds the name of the TO_ONE relation on the child that targets the parent type.
         */
        static String findInverseRelationName(TypeDefinition.Entity childDef, String parentTypeName) {
            for (TypeDefinition.Prop prop : childDef.properties()) {
                if (prop instanceof TypeDefinition.Prop.Association assoc
                        && assoc.definition() != null
                        && parentTypeName.equals(assoc.definition().typeName())) {
                    return assoc.name();
                }
            }
            String parentSimpleName = parentTypeName.contains(".")
                    ? parentTypeName.substring(parentTypeName.lastIndexOf('.') + 1)
                    : parentTypeName;
            for (TypeDefinition.Prop prop : childDef.properties()) {
                if (prop instanceof TypeDefinition.Prop.Association assoc
                        && assoc.definition() != null
                        && assoc.definition().typeName() != null) {
                    String target = assoc.definition().typeName();
                    String targetSimpleName = target.contains(".")
                            ? target.substring(target.lastIndexOf('.') + 1)
                            : target;
                    if (parentSimpleName.equals(targetSimpleName)) {
                        return assoc.name();
                    }
                }
            }
            return null;
        }

        static String qualify(String prefix, String leaf) {
            return prefix == null || prefix.isEmpty() ? leaf : prefix + "_" + leaf;
        }

        String getter(String propertyName) {
            return "get" + Character.toUpperCase(propertyName.charAt(0)) + propertyName.substring(1);
        }

        /**
         * {@code recordBacked} selects the accessor shape: a record's component has no {@code getXxx()}
         * — its accessor IS the bare property name (issue #4). {@code false} reproduces the ordinary
         * {@link #getter(String)} above exactly, so every pre-existing caller (none of which pass this
         * flag) is unaffected.
         */
        String getter(String propertyName, boolean recordBacked) {
            return recordBacked ? propertyName : getter(propertyName);
        }

        boolean isEnum(String typeFqn) {
            TypeElement typeElement = elements.getTypeElement(typeFqn);
            return typeElement != null && typeElement.getKind() == ElementKind.ENUM;
        }

        String capitalize(String s) {
            if (s == null || s.isEmpty()) return s;
            return Character.toUpperCase(s.charAt(0)) + s.substring(1);
        }
    }
}
