package io.github.fludakit.data.processor.writer;

import com.squareup.javapoet.ClassName;
import com.squareup.javapoet.CodeBlock;
import com.squareup.javapoet.JavaFile;
import com.squareup.javapoet.MethodSpec;
import com.squareup.javapoet.ParameterizedTypeName;
import com.squareup.javapoet.TypeName;
import com.squareup.javapoet.TypeSpec;
import io.github.fludakit.data.metadata.TypeDefinition;
import io.github.fludakit.data.processor.TypeGraph;
import io.github.fludakit.data.processor.support.Diagnostics;

import javax.annotation.processing.Filer;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.util.Elements;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;

/**
 * Generates {@code XXXRowMapper} classes that implement {@code RowMapper<XXX>}.
 *
 * <p>Each generated class has a single {@code mapRow(ResultSet rs)} method that reads columns
 * by name from the {@link java.sql.ResultSet} and constructs the entity via setters.</p>
 *
 * <p>Eligibility: an entity is eligible only if all its props are JDBC-safe (scalars, enums,
 * or embedded value objects). Entities with {@link TypeDefinition.Prop.EntityCollection},
 * or {@link TypeDefinition.Prop.ElementCollection} are NOT eligible and get no row mapper.</p>
 */
public final class RowMapperWriter {

    private static final String ROW_MAPPER_FQN = "io.github.fludakit.jdbc.RowMapper";
    private static final ClassName RESULT_SET = ClassName.get("java.sql", "ResultSet");

    /** Boxed types that use {@code rs.getObject(column, Type.class)}. */
    private static final Set<String> BOXED_TYPES = Set.of(
            "java.lang.Boolean", "java.lang.Byte", "java.lang.Short",
            "java.lang.Integer", "java.lang.Long", "java.lang.Float",
            "java.lang.Double"
    );

    /** Types that use {@code rs.getObject(column, Type.class)} (non-primitive, non-String). */
    private static final Set<String> OBJECT_TYPES = Set.of(
            "java.math.BigDecimal", "java.math.BigInteger",
            "java.time.LocalDate", "java.time.LocalDateTime", "java.time.LocalTime",
            "java.time.OffsetDateTime", "java.time.OffsetTime", "java.time.Instant",
            "java.time.ZonedDateTime",
            "java.util.UUID",
            "java.lang.Number"
    );

    private final Elements elements;
    private final Filer filer;
    private final Diagnostics diagnostics;

    /** FQNs of mappers already written in this compilation; the TypeGraph outlives a single round. */
    private final Set<String> written = new HashSet<>();

    public RowMapperWriter(Elements elements, Filer filer, Diagnostics diagnostics) {
        this.elements = elements;
        this.filer = filer;
        this.diagnostics = diagnostics;
    }

    /**
     * Derives the row-mapper {@link ClassName} for a mapped type without writing a file.
     * Convention: {@code <package>.<SimpleName>RowMapper}.
     */
    public static ClassName rowMapperClassName(String typeFqn) {
        return ClassName.get(packageNameOf(typeFqn), simpleNameOf(typeFqn) + "RowMapper");
    }

    /**
     * Writes a row mapper for every managed entity or aggregate, and for every value object used
     * as an element-collection element type.
     *
     * <p>No kind test: the graph's accessors already encode it. A managed node is an entity or an
     * aggregate by construction, and an element-collection value object is a value object by
     * construction — {@code @ValueObject} wins over every other kind in the scanner — so testing the
     * type here could only ever be redundant. A value object whose scan was cut short by a cycle or
     * a failure has no node at all, and is skipped rather than dereferenced.</p>
     */
    public void write(TypeGraph graph) {
        for (String fqn : graph.managedEntities()) {
            writeRowMapper(graph.get(fqn));
        }

        for (String fqn : graph.elementCollectionValueObjects()) {
            TypeDefinition mapping = graph.get(fqn);
            if (mapping != null) {
                writeRowMapper(mapping);
            }
        }
    }

    /**
     * Generates a row mapper for the given entity or value-object type mapping.
     */
    private void writeRowMapper(TypeDefinition mapping) {
        String typeFqn = mapping.typeName();
        if (!written.add(typeFqn)) {
            return; // already generated in an earlier round
        }
        String packageName = packageNameOf(typeFqn);
        String simpleName = simpleNameOf(typeFqn);
        String mapperName = simpleName + "RowMapper";

        ClassName entityType = ClassName.bestGuess(typeFqn);
        ClassName rowMapperInterface = ClassName.bestGuess(ROW_MAPPER_FQN);
        ParameterizedTypeName parameterizedRowMapper =
                ParameterizedTypeName.get(rowMapperInterface, entityType);

        // Build mapRow method
        MethodSpec mapRow = buildMapRowMethod(entityType, simpleName, mapping);

        TypeSpec typeSpec = TypeSpec.classBuilder(mapperName)
                .addModifiers(Modifier.PUBLIC)
                .addSuperinterface(parameterizedRowMapper)
                .addMethod(mapRow)
                .build();

        try {
            JavaFile.builder(packageName, typeSpec)
                    .build()
                    .writeTo(filer);
        } catch (IOException e) {
            diagnostics.error("fluda-data could not write " + packageName + "." + mapperName
                    + ": " + e.getMessage(), elements.getTypeElement(typeFqn));
        }
    }

    // ── mapRow method construction ───────────────────────────────────────

    private MethodSpec buildMapRowMethod(ClassName entityType, String entitySimpleName,
                                         TypeDefinition mapping) {
        // A record-backed value object used as an element-collection element type (the only place a
        // TOP-LEVEL row mapper is ever built for a ValueObject, per RowMapperWriter#write) has no
        // no-arg constructor and no setters, so it gets its own method body shape entirely; the
        // class-backed shape below this branch is untouched.
        if (mapping instanceof TypeDefinition.ValueObject vo && vo.recordBacked()) {
            return buildRecordMapRowMethod(entityType, vo);
        }

        String entityVar = Character.toLowerCase(entitySimpleName.charAt(0))
                + entitySimpleName.substring(1);

        MethodSpec.Builder method = MethodSpec.methodBuilder("mapRow")
                .addAnnotation(Override.class)
                .addModifiers(Modifier.PUBLIC)
                .returns(entityType)
                .addParameter(RESULT_SET, "rs")
                .addParameter(int.class, "rowNum")
                .addException(ClassName.get("java.sql", "SQLException"));

        // Column labels present in this result set, used to probe optional JOIN / FK columns.
        // Any SQLException from the driver propagates to the caller (mapRow throws SQLException).
        if (hasAssociation(mapping)) {
            method.addStatement("$T<$T> columnLabels = new $T<>()", Set.class, String.class, HashSet.class);
            method.addStatement("$T metaData = rs.getMetaData()", ClassName.get("java.sql", "ResultSetMetaData"));
            method.beginControlFlow("for (int i = 1, n = metaData.getColumnCount(); i <= n; i++)");
            method.addStatement("columnLabels.add(metaData.getColumnLabel(i))");
            method.endControlFlow();
        }

        // Create entity instance
        method.addStatement("$T $L = new $T()", entityType, entityVar, entityType);

        // Read ID column first (if present)
        TypeDefinition.Prop.Id id = mapping.id();
        if (id != null) {
            addScalarRead(method, entityVar, "id", id.columnName(), id.javaType());
        }

        // Read scalar columns
        for (TypeDefinition.Prop prop : mapping.properties()) {
            if (prop instanceof TypeDefinition.Prop.Scalar s) {
                addScalarRead(method, entityVar, s.name(), s.columnName(), s.javaType());
            }
        }

        // Read relations (ASSOCIATION FK and EMBEDDED)
        for (TypeDefinition.Prop prop : mapping.properties()) {
            if (prop instanceof TypeDefinition.Prop.Association assoc) {
                addAssociationRead(method, entityVar, assoc);
            } else if (prop instanceof TypeDefinition.Prop.Embedded embedded) {
                addEmbeddedRead(method, entityVar, embedded.name(), embedded.definition());
            }
        }

        // Return entity
        method.addStatement("return $L", entityVar);

        return method.build();
    }

    /**
     * The record-backed shape: no entity variable, no setters, no presence check — a row always
     * represents one present element here (the parent's own presence check, if any, already gated
     * this row's existence), so every leaf is read into its own local and handed straight to the
     * canonical constructor in {@link TypeDefinition#properties()} order. That order is the same
     * order the record's actual canonical constructor declares its components in: both come from
     * the same source-declaration order {@code TypeDefinitionScanner} read the fields in, so no
     * separate reordering step is needed here. A record-backed value object's own properties are,
     * by construction, scalars only (nested embedding, associations, and list-valued fields are all
     * rejected for a record VO at scan time — issue #4), so no association/embedded handling is
     * needed either.
     */
    private MethodSpec buildRecordMapRowMethod(ClassName entityType, TypeDefinition.ValueObject mapping) {
        MethodSpec.Builder method = MethodSpec.methodBuilder("mapRow")
                .addAnnotation(Override.class)
                .addModifiers(Modifier.PUBLIC)
                .returns(entityType)
                .addParameter(RESULT_SET, "rs")
                .addParameter(int.class, "rowNum")
                .addException(ClassName.get("java.sql", "SQLException"));

        java.util.List<String> argVars = new java.util.ArrayList<>();
        for (TypeDefinition.Prop prop : mapping.properties()) {
            if (prop instanceof TypeDefinition.Prop.Scalar s) {
                addNullableScalarReadToVar(method, s.name(), s.columnName(), s.javaType());
                argVars.add(s.name());
            }
        }
        method.addStatement("return new $T($L)", entityType, String.join(", ", argVars));

        return method.build();
    }

    /** Whether the mapping (or any embedded value object, recursively) has a to-one association. */
    private static boolean hasAssociation(TypeDefinition mapping) {
        for (TypeDefinition.Prop prop : mapping.properties()) {
            if (prop instanceof TypeDefinition.Prop.Association) return true;
            if (prop instanceof TypeDefinition.Prop.Embedded e && hasAssociation(e.definition())) return true;
        }
        return false;
    }

    // ── Scalar reading ───────────────────────────────────────────────────

    private void addScalarRead(MethodSpec.Builder method, String entityVar,
                               String fieldName, String column, String typeFqn) {
        CodeBlock readExpr = buildReadExpression(column, typeFqn);
        method.addStatement("$L.$L($L)", entityVar, setterName(fieldName), readExpr);
    }

    /**
     * Builds the code expression for reading a single column value from the ResultSet.
     */
    private CodeBlock buildReadExpression(String column, String typeFqn) {
        // Primitive types
        switch (typeFqn) {
            case "boolean":
                return CodeBlock.of("rs.getBoolean($S)", column);
            case "byte":
                return CodeBlock.of("rs.getByte($S)", column);
            case "short":
                return CodeBlock.of("rs.getShort($S)", column);
            case "int":
                return CodeBlock.of("rs.getInt($S)", column);
            case "long":
                return CodeBlock.of("rs.getLong($S)", column);
            case "float":
                return CodeBlock.of("rs.getFloat($S)", column);
            case "double":
                return CodeBlock.of("rs.getDouble($S)", column);
            case "char":
                // char is not directly supported by ResultSet; read as String and take first char
                return CodeBlock.of("rs.getString($S).charAt(0)", column);
        }

        // String
        if ("java.lang.String".equals(typeFqn)) {
            return CodeBlock.of("rs.getString($S)", column);
        }

        // byte[]
        if ("byte[]".equals(typeFqn)) {
            return CodeBlock.of("rs.getBytes($S)", column);
        }

        // Enum types — null-safe: return null when column is NULL
        if (isEnum(typeFqn)) {
            ClassName enumType = ClassName.bestGuess(typeFqn);
            return CodeBlock.of("rs.getString($S) == null ? null : $T.valueOf($T.class, rs.getString($S))",
                    column, Enum.class, enumType, column);
        }

        // Boxed types and well-known object types → getObject(column, Type.class)
        if (BOXED_TYPES.contains(typeFqn) || OBJECT_TYPES.contains(typeFqn)) {
            ClassName typeClass = ClassName.bestGuess(typeFqn);
            return CodeBlock.of("rs.getObject($S, $T.class)", column, typeClass);
        }

        // Default: getObject with the type class (covers any other JDBC-compatible type)
        ClassName typeClass = ClassName.bestGuess(typeFqn);
        return CodeBlock.of("rs.getObject($S, $T.class)", column, typeClass);
    }

    // ── Embedded VO reading ──────────────────────────────────────────────

    /**
     * Generates code to read an embedded value object's fields from the ResultSet, and sets it
     * on the parent entity.
     *
     * <p>A thin wrapper around {@link #addEmbeddedReadReturning}, which already does the whole
     * job — temp-var scalar reads, recursive nested-embedded reads, the presence check from the
     * collected null-check vars, and the construct-or-null branches — for the top-level VO exactly
     * as it does for a nested one. The one thing that shape does not need, and this adds, is the
     * entity setter call.</p>
     *
     * <p>The entity setter call stays guarded by {@code if (voVar != null)} rather than running
     * unconditionally after the if/else, so the behavior matches what this method used to emit
     * directly: the old body called the setter only inside its own if-branch and never touched
     * the entity field at all in the absent case, leaving whatever the entity's own no-arg
     * constructor had set there (normally {@code null}, but not necessarily, for a constructor
     * that defaults the field itself). That guard reproduces the same "don't touch it" behavior
     * on top of {@link #addEmbeddedReadReturning}'s always-declared variable.</p>
     */
    private void addEmbeddedRead(MethodSpec.Builder method, String entityVar,
                                 String fieldName, TypeDefinition.ValueObject voMapping) {
        if (voMapping == null) return;
        addEmbeddedReadReturning(method, fieldName, fieldName, "", voMapping);
        method.beginControlFlow("if ($L != null)", fieldName);
        method.addStatement("$L.$L($L)", entityVar, setterName(fieldName), fieldName);
        method.endControlFlow();
    }

    /**
     * Like {@link #addEmbeddedRead} but guarantees the nested VO variable is always declared
     * (either to a new instance or null), so the parent can reference it in its presence check.
     */
    private void addEmbeddedReadReturning(MethodSpec.Builder method, String voVar,
                                           String fieldName, String columnPrefix,
                                           TypeDefinition.ValueObject voMapping) {
        if (voMapping == null) {
            method.addStatement("$T $L = null", ClassName.get(Object.class), voVar);
            return;
        }

        String voTypeFqn = voMapping.typeName();
        ClassName voType = ClassName.bestGuess(voTypeFqn);
        String newPrefix = columnPrefix + io.github.fludakit.data.Names.columnBase(fieldName) + "_";

        // A record-backed nested VO gets its own shape (read-into-locals, ONE presence check, ONE
        // canonical-constructor call) — see addRecordEmbeddedReadReturning. Nested embedding inside a
        // record VO is itself rejected at scan time (issue #4), so voMapping.properties() here is
        // only ever scalars when recordBacked() is true; the class-backed shape below this branch is
        // untouched.
        if (voMapping.recordBacked()) {
            addRecordEmbeddedReadReturning(method, voVar, voType, newPrefix, voMapping);
            return;
        }

        java.util.List<String> nullCheckVars = new java.util.ArrayList<>();
        java.util.List<Runnable> setters = new java.util.ArrayList<>();

        for (TypeDefinition.Prop prop : voMapping.properties()) {
            if (prop instanceof TypeDefinition.Prop.Scalar s) {
                String column = newPrefix + s.columnName();
                String tempVar = voVar + "_" + s.name();
                addNullableScalarReadToVar(method, tempVar, column, s.javaType());
                nullCheckVars.add(tempVar);
                setters.add(() -> method.addStatement("$L.$L($L)", voVar, setterName(s.name()), tempVar));
            }
        }
        for (TypeDefinition.Prop prop : voMapping.properties()) {
            if (prop instanceof TypeDefinition.Prop.Embedded embedded && embedded.definition() != null) {
                String nestedVar = voVar + "_" + embedded.name();
                addEmbeddedReadReturning(method, nestedVar, embedded.name(),
                        newPrefix, embedded.definition());
                nullCheckVars.add(nestedVar);
                setters.add(() -> method.addStatement("$L.$L($L)", voVar, setterName(embedded.name()), nestedVar));
            }
        }

        method.addStatement("$T $L", voType, voVar);
        method.beginControlFlow("if ($L)", buildPresenceCheck(nullCheckVars));
        method.addStatement("$L = new $T()", voVar, voType);
        for (Runnable setter : setters) {
            setter.run();
        }
        method.nextControlFlow("else");
        method.addStatement("$L = null", voVar);
        method.endControlFlow();
    }

    /**
     * The record-backed shape for a nested (or top-level-via-embedded-field) record VO: every leaf is
     * read into its own local FIRST — the same {@link #addScalarReadToVar} machinery the class-backed
     * shape above uses — THEN one presence check is built from those same locals with the unchanged
     * {@link #buildPresenceCheck}, THEN the true branch constructs via the record's canonical
     * constructor in ONE call (no separate declare-then-assign, no setters), and the false branch is
     * {@code null} — matching the class-backed shape's false branch exactly.
     */
    private void addRecordEmbeddedReadReturning(MethodSpec.Builder method, String voVar, ClassName voType,
                                                 String newPrefix, TypeDefinition.ValueObject voMapping) {
        java.util.List<String> nullCheckVars = new java.util.ArrayList<>();
        java.util.List<String> argVars = new java.util.ArrayList<>();

        for (TypeDefinition.Prop prop : voMapping.properties()) {
            if (prop instanceof TypeDefinition.Prop.Scalar s) {
                String column = newPrefix + s.columnName();
                String tempVar = voVar + "_" + s.name();
                addNullableScalarReadToVar(method, tempVar, column, s.javaType());
                nullCheckVars.add(tempVar);
                argVars.add(tempVar);
            }
        }

        method.addStatement("$T $L", voType, voVar);
        method.beginControlFlow("if ($L)", buildPresenceCheck(nullCheckVars));
        method.addStatement("$L = new $T($L)", voVar, voType, String.join(", ", argVars));
        method.nextControlFlow("else");
        method.addStatement("$L = null", voVar);
        method.endControlFlow();
    }

    /**
     * Like {@link #addScalarReadToVar} but, for a primitive {@code typeFqn}, reads through the
     * boxed JDBC accessor ({@code rs.getObject(column, Double.class)}) instead of the primitive one
     * ({@code rs.getDouble(column)}).
     *
     * <p>{@code rs.getDouble} (and every other primitive getter) returns {@code 0}/{@code false} for
     * a SQL {@code NULL} column, never a real {@code null} — so a presence check built from its
     * result can never see an absent leaf. Every caller that null-checks its scalar reads to decide
     * whether to construct a value object at all (the embedded and record-embedded VO paths) needs
     * the boxed form for that reason; {@link #addScalarRead}'s plain entity-scalar path keeps the
     * primitive read, since it has no presence check to protect and is untouched here.</p>
     */
    private void addNullableScalarReadToVar(MethodSpec.Builder method, String varName,
                                            String column, String typeFqn) {
        TypeName javaType = boxType(typeFqn);
        CodeBlock readExpr = isPrimitive(typeFqn)
                ? CodeBlock.of("rs.getObject($S, $T.class)", column, javaType)
                : buildReadExpression(column, typeFqn);
        method.addStatement("$T $L = $L", javaType, varName, readExpr);
    }

    private static boolean isPrimitive(String typeFqn) {
        return switch (typeFqn) {
            case "boolean", "byte", "short", "int", "long", "float", "double", "char" -> true;
            default -> false;
        };
    }
    private void addScalarReadToVar(MethodSpec.Builder method, String varName,
                                     String column, String typeFqn) {
        CodeBlock readExpr = buildReadExpression(column, typeFqn);
        TypeName javaType = boxType(typeFqn);
        method.addStatement("$T $L = $L", javaType, varName, readExpr);
    }

    /**
     * Builds a presence-check expression: {@code true} if the list is empty (no leaves to check),
     * otherwise {@code var1 != null || var2 != null || ...}.
     */
    private static String buildPresenceCheck(java.util.List<String> nullCheckVars) {
        if (nullCheckVars.isEmpty()) return "false";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < nullCheckVars.size(); i++) {
            if (i > 0) sb.append(" || ");
            sb.append(nullCheckVars.get(i)).append(" != null");
        }
        return sb.toString();
    }

    // ── Reference reading ────────────────────────────────────────────────

    /**
     * Generates code to read a to-one reference from the ResultSet.
     * For composing ASSOCIATION relations on aggregate roots, reads the JOIN-projected columns
     * to create a fully materialized definition. Otherwise creates an id-only partial from the FK.
     */
    private void addAssociationRead(MethodSpec.Builder method, String entityVar,
                                  TypeDefinition.Prop.Association assoc) {
        if (!(assoc.definition() instanceof TypeDefinition.Entity targetEntity)) return;

        String targetFqn = targetEntity.typeName();
        ClassName targetType = ClassName.bestGuess(targetFqn);
        String fkColumn = assoc.fkColumn();

        // For ALL ASSOCIATION relations, try to read JOIN-projected columns first, fall back to FK

        // Try to read JOIN-projected columns first (for queries with predicate-driven JOINs or composing TO_ONE)
        String joinPrefix = assoc.name() + "_join_";

        // Read the joined ID column to check if the join produced data
        TypeDefinition.Prop.Id targetIdProp = targetEntity.id();
        String idTypeFqn = targetIdProp != null ? targetIdProp.javaType() : "java.lang.Long";
        String joinedIdVar = assoc.name() + "_joined_id";
        String joinIdColumn = joinPrefix + (targetIdProp != null ? targetIdProp.columnName() : "id");

        // Check if join-projected column exists using ResultSetMetaData
        String hasJoinVar = "hasJoinProjection_" + assoc.name();
        method.addStatement("$T $L = null", boxType(idTypeFqn), joinedIdVar);
        method.addStatement("boolean $L = columnLabels.contains($S)", hasJoinVar, joinIdColumn);

        // If join projection exists, read all joined columns to create full object
        method.beginControlFlow("if ($L)", hasJoinVar);
        CodeBlock joinedIdRead = buildReadExpression(joinIdColumn, idTypeFqn);
        method.addStatement("$L = $L", joinedIdVar, joinedIdRead);
        method.beginControlFlow("if ($L != null)", joinedIdVar);
        method.addStatement("$T $L = new $T()", targetType, assoc.name(), targetType);
        method.addStatement("$L.$L($L)", assoc.name(), setterName("id"), joinedIdVar);

        // Read other columns from the joined definition
        for (TypeDefinition.Prop prop : targetEntity.properties()) {
            if (prop instanceof TypeDefinition.Prop.Scalar s) {
                String joinedColAlias = joinPrefix + s.columnName();
                CodeBlock colRead = buildReadExpression(joinedColAlias, s.javaType());
                method.addStatement("$L.$L($L)", assoc.name(), setterName(s.name()), colRead);
            }
        }
        method.addStatement("$L.$L($L)", entityVar, setterName(assoc.name()), assoc.name());
        method.endControlFlow();
        method.nextControlFlow("else");

        // Fallback: no JOIN projection available, create id-only partial from FK
        String fkVar = assoc.name() + "_fk";

        // Check if FK column exists using ResultSetMetaData before reading
        String hasFkVar = "hasFkColumn_" + assoc.name();
        method.addStatement("$T $L = null", boxType(idTypeFqn), fkVar);
        method.addStatement("boolean $L = columnLabels.contains($S)", hasFkVar, fkColumn);

        // Only read FK if column exists
        method.beginControlFlow("if ($L)", hasFkVar);
        CodeBlock fkRead = buildReadExpression(fkColumn, idTypeFqn);
        method.addStatement("$L = $L", fkVar, fkRead);
        method.beginControlFlow("if ($L != null)", fkVar);
        method.addStatement("$T $L = new $T()", targetType, assoc.name(), targetType);
        method.addStatement("$L.$L($L)", assoc.name(), setterName("id"), fkVar);
        method.addStatement("$L.$L($L)", entityVar, setterName(assoc.name()), assoc.name());
        method.endControlFlow();
        method.endControlFlow();
        method.endControlFlow();
    }

    /**
     * Returns the boxed type for a primitive type, or the type itself if already boxed.
     */
    private static TypeName boxType(String typeFqn) {
        return switch (typeFqn) {
            case "boolean" -> ClassName.get(Boolean.class);
            case "byte" -> ClassName.get(Byte.class);
            case "short" -> ClassName.get(Short.class);
            case "int" -> ClassName.get(Integer.class);
            case "long" -> ClassName.get(Long.class);
            case "float" -> ClassName.get(Float.class);
            case "double" -> ClassName.get(Double.class);
            case "char" -> ClassName.get(Character.class);
            default -> ClassName.bestGuess(typeFqn);
        };
    }

    // ── Type utilities ───────────────────────────────────────────────────

    /**
     * Checks whether the given type FQN refers to an enum type.
     */
    private boolean isEnum(String typeFqn) {
        TypeElement typeElement = elements.getTypeElement(typeFqn);
        return typeElement != null && typeElement.getKind() == ElementKind.ENUM;
    }

    /**
     * Derives the setter method name from a field name: {@code firstName → setFirstName}.
     */
    private static String setterName(String fieldName) {
        return "set" + Character.toUpperCase(fieldName.charAt(0)) + fieldName.substring(1);
    }

    /**
     * Extracts the package name from a fully-qualified type name.
     */
    private static String packageNameOf(String fqn) {
        int lastDot = fqn.lastIndexOf('.');
        return lastDot > 0 ? fqn.substring(0, lastDot) : "";
    }

    /**
     * Extracts the simple name from a fully-qualified type name.
     */
    private static String simpleNameOf(String fqn) {
        int lastDot = fqn.lastIndexOf('.');
        return lastDot > 0 ? fqn.substring(lastDot + 1) : fqn;
    }
}
