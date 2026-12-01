package io.github.fludakit.data.processor.emitter;

import com.squareup.javapoet.ClassName;
import com.squareup.javapoet.CodeBlock;
import com.squareup.javapoet.MethodSpec;
import com.squareup.javapoet.ParameterizedTypeName;
import com.squareup.javapoet.TypeName;
import io.github.fludakit.data.processor.context.MethodContext;
import io.github.fludakit.data.processor.context.RepositoryContext;
import io.github.fludakit.data.processor.support.ExceptionTranslation;
import io.github.fludakit.data.processor.support.MethodOverrides;
import io.github.fludakit.data.processor.context.MethodContext.Operation;

import javax.lang.model.element.ExecutableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.util.Types;
import java.util.ArrayList;
import java.util.List;

/**
 * Generates method implementations for batch lifecycle operations:
 * saveAll, deleteAll(Iterable), and deleteByIds.
 *
 * <p>Each method loops over the input iterable and delegates to the
 * corresponding single-entity method (save, deleteById).</p>
 */
final class LifecycleEmitter {

    private final Types types;
    private final DeclaredType baseRepositoryType;
    private final DeclaredType repositoryOwnType;

    LifecycleEmitter(Types types, DeclaredType baseRepositoryType, DeclaredType repositoryOwnType) {
        this.types = types;
        this.baseRepositoryType = baseRepositoryType;
        this.repositoryOwnType = repositoryOwnType;
    }

    private DeclaredType resolveTypeFor(ExecutableElement method) {
        if (method.getEnclosingElement().equals(repositoryOwnType.asElement())) {
            return repositoryOwnType;
        }
        return baseRepositoryType;
    }

    /**
     * Generates a method override for a batch lifecycle method.
     *
     * @return the method spec, or {@code null} if the method is not a batch lifecycle method
     */
    /** The batch lifecycle names - the one list both emitters must agree on. */
    private static final List<String> BATCH_NAMES =
            List.of("saveAll", "insertAll", "updateAll", "deleteAll", "deleteByIds");

    /**
     * Whether a method is one of the batch lifecycle operations, by name or by a first
     * List/Collection parameter. WriteEmitter skips on it, LifecycleEmitter claims on it -
     * one predicate so the two cannot drift.
     */
    static boolean isBatchLifecycleMethod(MethodContext method) {
        if (BATCH_NAMES.contains(method.name())) {
            return true;
        }
        if (!method.parameters().isEmpty()) {
            String paramType = method.parameters().getFirst().asType().toString();
            return paramType.startsWith("java.util.List") || paramType.startsWith("java.util.Collection");
        }
        return false;
    }

    MethodSpec emit(RepositoryContext ctx, MethodContext method) {
        Operation op = method.operation();
        String name = method.name();

        boolean isBatch = isBatchLifecycleMethod(method);

        if (!isBatch) {
            return null;
        }

        LocalNames locals = LocalNames.of(method);
        if (op == Operation.SAVE) {
            return emitBatch(ctx, method, BatchOp.SAVE, locals);
        }
        if (op == Operation.INSERT) {
            return emitBatch(ctx, method, BatchOp.INSERT, locals);
        }
        if (op == Operation.UPDATE) {
            return emitBatch(ctx, method, BatchOp.UPDATE, locals);
        }
        if (op == Operation.DELETE) {
            if ("deleteByIds".equals(name)) {
                return emitDeleteByIds(ctx, method, locals);
            }
            return emitDeleteAll(ctx, method, locals);
        }
        return null;
    }

    // ── batch lifecycle (saveAll/insertAll/updateAll) ────────────────────

    private MethodSpec emitBatch(RepositoryContext ctx, MethodContext method, BatchOp op, LocalNames locals) {
        MethodSpec.Builder builder = MethodOverrides.resolveOverride(method.method(), resolveTypeFor(method.method()), types, ClassName.bestGuess(ctx.entity().typeName()));
        ClassName entityClass = ClassName.bestGuess(ctx.entity().typeName());
        // Extract the collection parameter name from the method signature
        String collectionVar = method.parameters().isEmpty() ? "entities"
                : method.parameters().getFirst().getSimpleName().toString();

        // Determine the ArrayList type parameter from the method's return type
        TypeName listTypeArg = resolveListTypeArg(method, entityClass);
        TypeName arrayListType = ParameterizedTypeName.get(ClassName.get(ArrayList.class), listTypeArg);

        String resultVar = locals.name("result");
        String entityVar = locals.name("entity");
        CodeBlock.Builder body = CodeBlock.builder();
        body.add("$T $L = new $T();\n", List.class, resultVar, arrayListType);
        body.add("for ($T $L : $L) {\n", listTypeArg, entityVar, collectionVar);
        body.add("    $L($L);\n", op.methodName(), entityVar);
        body.add("    $L.add($L);\n", resultVar, entityVar);
        body.add("}\n");
        body.add("return $L;", resultVar);

        builder.addCode(ExceptionTranslation.wrap(body.build(), locals.name("e")));
        return builder.build();
    }

    private enum BatchOp {
        SAVE("save"), INSERT("insert"), UPDATE("update");

        private final String methodName;

        BatchOp(String methodName) {
            this.methodName = methodName;
        }

        String methodName() {
            return methodName;
        }
    }

    // ── deleteAll(Iterable<E>) ───────────────────────────────────────────

    private MethodSpec emitDeleteAll(RepositoryContext ctx, MethodContext method, LocalNames locals) {
        MethodSpec.Builder builder = MethodOverrides.resolveOverride(method.method(), resolveTypeFor(method.method()), types, ClassName.bestGuess(ctx.entity().typeName()));
        ClassName entityClass = ClassName.bestGuess(ctx.entity().typeName());
        String collectionVar = method.parameters().isEmpty() ? "entities" 
                : method.parameters().getFirst().getSimpleName().toString();

        String entityVar = locals.name("entity");
        CodeBlock.Builder body = CodeBlock.builder();
        body.add("for ($T $L : $L) {\n", entityClass, entityVar, collectionVar);
        body.add("    deleteById($L.getId());\n", entityVar);
        body.add("}");

        builder.addCode(ExceptionTranslation.wrap(body.build(), locals.name("e")));
        return builder.build();
    }

    // ── deleteByIds(Iterable<ID>) ────────────────────────────────────────

    private MethodSpec emitDeleteByIds(RepositoryContext ctx, MethodContext method, LocalNames locals) {
        MethodSpec.Builder builder = MethodOverrides.resolveOverride(method.method(), resolveTypeFor(method.method()), types, ClassName.bestGuess(ctx.entity().typeName()));
        String idTypeFqn = ctx.entity().id().javaType();
        ClassName idClass = ClassName.bestGuess(idTypeFqn);
        // Iterates the method's own parameter, whatever its name
        String idsVar = method.parameters().isEmpty() ? "ids"
                : method.parameters().getFirst().getSimpleName().toString();
        String idVar = locals.name("id");

        CodeBlock.Builder body = CodeBlock.builder();
        body.add("for ($T $L : $L) {\n", idClass, idVar, idsVar);
        body.add("    deleteById($L);\n", idVar);
        body.add("}");

        builder.addCode(ExceptionTranslation.wrap(body.build(), locals.name("e")));
        return builder.build();
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    /**
     * Resolves the type argument for the ArrayList in saveAll.
     * If the method return type has a type variable (e.g. List&lt;S&gt;), uses that.
     * Otherwise falls back to the concrete entity type.
     */
    private TypeName resolveListTypeArg(MethodContext method, ClassName entityClass) {
        TypeName returnType = TypeName.get(method.method().getReturnType());
        if (returnType instanceof ParameterizedTypeName pt) {
            if (!pt.typeArguments.isEmpty()) {
                return pt.typeArguments.getFirst();
            }
        }
        return entityClass;
    }
}
