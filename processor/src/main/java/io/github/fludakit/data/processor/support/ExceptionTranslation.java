package io.github.fludakit.data.processor.support;

import com.squareup.javapoet.ClassName;
import com.squareup.javapoet.CodeBlock;

/**
 * Wraps a generated method body in a try/catch that translates RuntimeExceptions
 * to Jakarta Data DataException subtypes via DataExceptions.translate().
 */
public final class ExceptionTranslation {

    private static final ClassName DATA_EXCEPTIONS =
            ClassName.get("io.github.fludakit.data.support", "DataExceptions");

    private ExceptionTranslation() {}

    /**
     * Wraps {@code body}, catching the exception as {@code exceptionVar}: a catch parameter may not redeclare a
     * parameter of the generated method, so the caller names it clear of them.
     */
    public static CodeBlock wrap(CodeBlock body, String exceptionVar) {
        return CodeBlock.builder()
                .add("try {\n")
                .indent()
                .add(body)
                .add("\n")
                .unindent()
                .add("} catch ($T $L) {\n", RuntimeException.class, exceptionVar)
                .indent()
                .add("throw $T.translate($L);\n", DATA_EXCEPTIONS, exceptionVar)
                .unindent()
                .add("}\n")
                .build();
    }
}
