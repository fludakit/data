package io.github.fludakit.data.processor.emitter;

import io.github.fludakit.data.processor.context.MethodContext;

import java.util.Collection;
import java.util.Set;

/**
 * The names a generated method body declares itself: locals, loop variables, lambda and catch parameters. None of
 * them may redeclare a parameter of the method, so each default name is prefixed with {@code _} while a parameter
 * already uses it, the convention {@code Window.ParameterNames} applies to SQL bind names. A method without such a
 * parameter keeps every default name.
 *
 * <p>A parameter named {@code jdbcClient} hides the generated class's field of that name, so the body then reaches
 * the field through {@code this}.</p>
 */
final class LocalNames {

    private static final String JDBC_CLIENT = "jdbcClient";

    private final Set<String> parameters;

    /** @param parameters the names of the method's parameters */
    LocalNames(Collection<String> parameters) {
        this.parameters = Set.copyOf(parameters);
    }

    /** The names left free by {@code method}'s parameters. */
    static LocalNames of(MethodContext method) {
        return new LocalNames(method.parameters().stream()
                .map(parameter -> parameter.getSimpleName().toString())
                .toList());
    }

    /** {@code name}, prefixed with {@code _} while a parameter uses it. */
    String name(String name) {
        return parameters.contains(name) ? name("_" + name) : name;
    }

    /** The JDBC client field: {@code jdbcClient}, or {@code this.jdbcClient} while a parameter hides it. */
    String jdbcClient() {
        return parameters.contains(JDBC_CLIENT) ? "this." + JDBC_CLIENT : JDBC_CLIENT;
    }
}