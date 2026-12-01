package io.github.fludakit.data.query;

import java.util.List;

/**
 * The row window of a {@link QueryDefinition.Read}.
 *
 * <p>Sealed so a method cannot carry two windows at once: a static {@code First<n>} cap, a
 * {@code Limit} parameter, or a {@code PageRequest} (offset or cursor). Illegal combinations are
 * rejected before a definition is built.</p>
 */
public sealed interface Window {

    /**
     * No paging parameter. Optional static cap from {@code First<n>} (or {@link LimitSpec#none()}).
     */
    record None(LimitSpec limit) implements Window {
        public None {
            limit = limit == null ? LimitSpec.none() : limit;
        }

        public static None unpaged() {
            return new None(LimitSpec.none());
        }
    }

    /**
     * A {@code jakarta.data.Limit} parameter at {@code parameterIndex}: a row cap and a number of skipped rows
     * that are only known when the method runs, so the statement binds both.
     */
    record Limit(int parameterIndex) implements Window {
    }

    /** Offset paging via a {@code PageRequest} at {@code pageRequestIndex}. */
    record Offset(int pageRequestIndex) implements Window {
    }

    /** Cursor (keyset) paging via a {@code PageRequest} at {@code pageRequestIndex}. */
    record Cursor(int pageRequestIndex) implements Window {
    }

    /**
     * The bind names a parameter window gives the values it binds itself: the row cap {@code limit}, the
     * skipped rows {@code offset} and the cursor keys {@code cursor0}, {@code cursor1}, ... Each is prefixed
     * with {@code _} while one of the method's own bindings already uses it, so a criterion of the same name
     * keeps its own value. The statement is rendered and the method's arguments are bound through the same
     * names, so the two agree.
     *
     * @param taken the bind names of the method's own parameters
     */
    record ParameterNames(List<String> taken) {

        public ParameterNames {
            taken = List.copyOf(taken);
        }

        /** The names left free by the method's own {@code bindings}. */
        public static ParameterNames of(List<ParamBinding> bindings) {
            return new ParameterNames(bindings.stream().map(ParamBinding::paramName).toList());
        }

        /** The row cap. */
        public String limit() {
            return unused("limit");
        }

        /** The rows skipped before the row cap. */
        public String offset() {
            return unused("offset");
        }

        /** The cursor key at {@code index}, in sort-key order. */
        public String cursor(int index) {
            return unused("cursor" + index);
        }

        private String unused(String name) {
            return taken.contains(name) ? unused("_" + name) : name;
        }
    }
}
