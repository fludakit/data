package io.github.fludakit.data.processor;

import io.github.fludakit.data.Names;
import io.github.fludakit.data.annotation.AggregateRoot;
import io.github.fludakit.data.annotation.Association;
import io.github.fludakit.data.annotation.Entity;
import io.github.fludakit.data.annotation.Identity;
import io.github.fludakit.data.annotation.ValueObject;
import io.github.fludakit.data.annotation.Version;
import io.github.fludakit.data.metadata.TypeDefinition;
import io.github.fludakit.data.processor.support.Diagnostics;

import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * Scans {@code @Entity}, {@code @AggregateRoot}, and {@code @ValueObject} annotated types and
 * builds {@link TypeDefinition} instances into the {@link TypeGraph} the processor owns. All
 * building happens here, during the early scan — consumers downstream read the populated graph
 * and never trigger a build.
 *
 * <p>Two-pass approach: the first pass builds all definitions with {@code definition=null} for unresolved
 * cross-references; the second pass fills in targets from the cache.
 */
final class TypeDefinitionScanner {

    private final Types types;
    private final Elements elements;
    private final Diagnostics diagnostics;

    /** The whole type graph: definitions, managed entities, and deferred targets. */
    private final TypeGraph graph;

    /** FQNs currently being built — cycle detection. */
    private final Set<String> inProgress = new HashSet<>();

    /** The second pass, which re-resolves relation targets once every type has been scanned. */
    private final ReferenceResolver references;

    TypeDefinitionScanner(Types types, Elements elements, Diagnostics diagnostics, TypeGraph graph) {
        this.types = types;
        this.elements = elements;
        this.diagnostics = diagnostics;
        this.graph = graph;
        this.references = new ReferenceResolver(graph, this::get);
    }

    // ── Scanning ─────────────────────────────────────────────────────────

    /**
     * Scans the given {@code @Entity}, {@code @AggregateRoot}, and {@code @ValueObject} types,
     * then resolves cross-references in a second pass.
     *
     * <p>A failing type is reported as a diagnostic located on that type and skipped; the remaining
     * types are still scanned and the resolution pass runs for everything that succeeded.</p>
     */
    void scanTypes(List<TypeElement> types) {
        for (TypeElement type : types) {
            try {
                scanType(type, false);
            } catch (RuntimeException e) {
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getName();
                diagnostics.error("fluda-data: " + msg, type);
            }
        }

        try {
            references.resolveAllReferences();
        } catch (RuntimeException e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getName();
            diagnostics.error("fluda-data: " + msg, null);
        }
    }

    /**
     * Builds the {@link TypeDefinition} for a single type, optionally forcing entity treatment.
     * Returns the cached definition if already scanned, or {@code null} if a cycle is detected.
     */
    private TypeDefinition scanType(TypeElement type, boolean forceEntity) {
        String fqn = type.getQualifiedName().toString();
        if (graph.contains(fqn)) return graph.get(fqn);
        if (!inProgress.add(fqn)) return null; // cycle
        try {
            return buildDefinition(type, fqn, forceEntity);
        } finally {
            inProgress.remove(fqn);
        }
    }

    private TypeDefinition buildDefinition(TypeElement type, String fqn, boolean forceEntity) {
        boolean hasAggregateAnnotation = type.getAnnotation(AggregateRoot.class) != null;
        boolean hasEntityAnnotation = type.getAnnotation(Entity.class) != null;
        boolean hasVOAnnotation = type.getAnnotation(ValueObject.class) != null;
        boolean isRecordType = type.getKind() == ElementKind.RECORD;

        if (isRecordType && (hasAggregateAnnotation || hasEntityAnnotation)) {
            diagnostics.error("fluda-data: record type " + fqn
                    + " cannot be annotated @Entity or @AggregateRoot — records are only supported as implicit "
                    + "value objects (issue #4); entities need the mutable, identity-bearing shape a record "
                    + "does not have", type);
        }

        // @ValueObject always wins — never treat VOs as entities even when forceEntity=true; a record is
        // always treated as a value object too, never as an entity, even when @Entity/@AggregateRoot is
        // (invalidly) present above — reported but not honoured.
        boolean isVO = hasVOAnnotation || isRecordType;
        boolean isAggregate = !isVO && hasAggregateAnnotation;
        boolean isEntity = !isVO && (forceEntity || hasAggregateAnnotation || hasEntityAnnotation);

        String tableName = isEntity ? Names.tableName(type.getSimpleName().toString()) : null;
        String ownerSingular = type.getSimpleName().toString();

        // Collect props by category
        Props props = Props.create();
        TypeDefinition.Prop.Id idProp = null;
        String annotatedIdName = null;
        TypeDefinition.Prop.Version versionProp = null;
        String annotatedVersionName = null;
        int declarationOrder = 0;

        for (Element member : elements.getAllMembers(type)) {
            if (member.getKind() != ElementKind.FIELD) continue;
            if (member.getModifiers().contains(Modifier.STATIC)) continue;

            VariableElement field = (VariableElement) member;
            String fieldName = field.getSimpleName().toString();
            TypeMirror fieldType = field.asType();
            int fieldOrder = declarationOrder++;

            if (isRecordType && rejectUnsupportedRecordVOField(type, field)) {
                continue;
            }

            if (hasIdentityAnnotation(field)) {
                if (annotatedIdName != null) {
                    throw new IllegalArgumentException("Entity " + fqn + " declares multiple @Identity fields ('"
                            + annotatedIdName + "', '" + fieldName + "'); keep exactly one");
                }
                annotatedIdName = fieldName;
                // @Identity wins over the name fallback regardless of field order
                idProp = buildIdProp(fieldName, fieldType);
            } else if (idProp == null && isNamedId(field)) {
                idProp = buildIdProp(fieldName, fieldType);
            } else if (hasVersionAnnotation(field)) {
                if (annotatedVersionName != null) {
                    throw new IllegalArgumentException("Entity " + fqn + " declares multiple @Version fields ('"
                            + annotatedVersionName + "', '" + fieldName + "'); keep exactly one");
                }
                annotatedVersionName = fieldName;
                versionProp = buildVersionProp(fieldName, fieldType);
            } else if (isVO) {
                classifyVOField(field, props, fieldOrder);
            } else {
                classifyEntityField(field, ownerSingular, isAggregate, fqn, props, fieldOrder);
            }
        }

        // Build appropriate TypeDefinition variant
        TypeDefinition definition;
        if (isAggregate) {
            if (idProp == null) {
                throw new IllegalArgumentException("Entity " + fqn
                        + " declares no identifier property; annotate a field with @Identity");
            }
            definition = new TypeDefinition.Aggregate(
                    fqn, tableName, idProp, versionProp,
                    props.scalars(), props.embedded(), props.associations(), props.entityCollections(),
                    props.elementCollections());
        } else if (isEntity) {
            if (idProp == null) {
                throw new IllegalArgumentException("Entity " + fqn
                        + " declares no identifier property; annotate a field with @Identity");
            }
            definition = new TypeDefinition.Entity(
                    fqn, tableName, idProp, versionProp,
                    props.scalars(), props.embedded(), props.associations(), props.entityCollections(),
                    props.elementCollections());
        } else {
            definition = props.toValueObject(fqn, isRecordType);
        }

        graph.put(fqn, definition);
        return definition;
    }

    /**
     * Resolves a type by name while scanning: a cached definition when the graph already holds
     * one, otherwise an on-demand build with forced entity treatment — the rule that makes a
     * relation target an entity because it is referenced. Scan-internal only; repository entity
     * types must carry their own annotation, and consumers read the populated graph exclusively.
     */
    private TypeDefinition get(String fqn) {
        TypeDefinition def = graph.get(fqn);
        if (def == null) {
            TypeElement te = elements.getTypeElement(fqn);
            if (te != null && !inProgress.contains(te.getQualifiedName().toString())) {
                scanType(te, true);
                def = graph.get(fqn);
            }
        }
        return def;
    }

    private TypeDefinition.Prop.Id buildIdProp(String fieldName, TypeMirror fieldType) {
        String typeFqn = typeFqn(fieldType);
        String columnName = Names.toSnakeCase(fieldName);
        return new TypeDefinition.Prop.Id(fieldName, typeFqn, columnName);
    }

    private static boolean hasIdentityAnnotation(VariableElement field) {
        return field.getAnnotation(Identity.class) != null;
    }

    private TypeDefinition.Prop.Version buildVersionProp(String fieldName, TypeMirror fieldType) {
        String typeFqn = typeFqn(fieldType);
        String columnName = Names.toSnakeCase(fieldName);
        return new TypeDefinition.Prop.Version(fieldName, typeFqn, columnName);
    }

    private static boolean hasVersionAnnotation(VariableElement field) {
        return field.getAnnotation(Version.class) != null;
    }

    private static boolean isNamedId(VariableElement field) {
        return field.getSimpleName().toString().equalsIgnoreCase("id");
    }

    /** The scanner's identifier rule: {@code @Identity} or a field named {@code id}. */
    private static boolean isIdentifierField(VariableElement field) {
        return hasIdentityAnnotation(field) || isNamedId(field);
    }

    private boolean declaresIdentifier(TypeElement type) {
        return elements.getAllMembers(type).stream()
                .filter(m -> m.getKind() == ElementKind.FIELD)
                .filter(m -> !m.getModifiers().contains(Modifier.STATIC))
                .map(m -> (VariableElement) m)
                .anyMatch(TypeDefinitionScanner::isIdentifierField);
    }

    // ── Property accumulators ────────────────────────────────────────────

    /**
     * The property lists of one type under construction. Fields are classified in declaration order
     * and appended here, so each list's own order is that category's declaration order; every
     * Scalar/Embedded/Association/EntityCollection/ElementCollection prop built below also carries its
     * absolute field index as {@code declarationOrder}, which {@link TypeDefinition#properties()}
     * uses to interleave the five lists back into the type's true source order.
     */
    private record Props(List<TypeDefinition.Prop.Scalar> scalars,
                         List<TypeDefinition.Prop.Embedded> embedded,
                         List<TypeDefinition.Prop.Association> associations,
                         List<TypeDefinition.Prop.EntityCollection> entityCollections,
                         List<TypeDefinition.Prop.ElementCollection> elementCollections) {

        static Props create() {
            return new Props(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>(),
                    new ArrayList<>());
        }

        /**
         * @param recordBacked whether the scanned owner is a plain {@code record} rather than a
         *                      {@code @ValueObject}-annotated class (issue #4).
         */
        TypeDefinition.ValueObject toValueObject(String fqn, boolean recordBacked) {
            return new TypeDefinition.ValueObject(fqn, scalars, embedded, associations, entityCollections,
                    elementCollections, recordBacked);
        }
    }

    // ── Field classification — entities / aggregate roots ────────────────

    private void classifyEntityField(VariableElement field, String ownerSingular, boolean isAggregate,
                                     String ownerFqn, Props props, int declarationOrder) {
        String fieldName = field.getSimpleName().toString();
        TypeMirror fieldType = field.asType();
        TypeElement fieldTypeElement = asTypeElement(fieldType);

        // List<X> — element collection or entity collection
        if (isList(fieldType)) {
            TypeMirror elementType = elementTypeOf(fieldType);
            if (elementType == null) return;
            TypeElement elementTE = asTypeElement(elementType);
            if (elementTE == null) return;

            if (isRecordEntityOrAggregate(elementTE)) {
                diagnostics.error("fluda-data: record type " + elementTE.getQualifiedName()
                        + " cannot be used as an entity-collection element type ('" + fieldName
                        + "'); only element-collection and plain embedded-field usage are supported for "
                        + "records this pass (issue #4)", field);
                return;
            }
            if (isVO(elementTE)) {
                buildElementCollection(fieldName, elementTE, ownerSingular, props.elementCollections(),
                        declarationOrder);
                return;
            }
            if (isEntityOrAggregate(elementTE)) {
                buildEntityCollection(fieldName, elementTE, ownerSingular, ownerFqn, props.entityCollections(),
                        declarationOrder);
                return;
            }
            return;
        }

        // Single-valued field
        if (fieldTypeElement != null) {
            if (isVO(fieldTypeElement)) {
                TypeDefinition voDef = buildEmbeddedVO(fieldTypeElement);
                props.embedded().add(new TypeDefinition.Prop.Embedded(fieldName,
                        fieldTypeElement.getQualifiedName().toString(),
                        (TypeDefinition.ValueObject) voDef, null, declarationOrder));
                return;
            }
            if (field.getAnnotation(Association.class) != null) {
                String targetFqn = fieldTypeElement.getQualifiedName().toString();
                addAssociation(props.associations(), fieldName, targetFqn, get(targetFqn), false, declarationOrder);
                return;
            }
            if (isAggregate && isEntityOrAggregate(fieldTypeElement)) {
                String targetFqn = fieldTypeElement.getQualifiedName().toString();
                // Aggregate-to-aggregate/entity reference: treat as COMPOSITION by default
                addAssociation(props.associations(), fieldName, targetFqn, get(targetFqn), true, declarationOrder);
                return;
            }
            // Bare entity/aggregate reference on non-aggregate owner - treat as association
            if (!isAggregate && isEntityOrAggregate(fieldTypeElement)) {
                String targetFqn = fieldTypeElement.getQualifiedName().toString();
                TypeDefinition target = get(targetFqn);
                if (target instanceof TypeDefinition.Entity entityTarget) {
                    props.associations().add(new TypeDefinition.Prop.Association(fieldName,
                            targetFqn, entityTarget, Names.fkColumn(fieldName), false, false, null,
                            declarationOrder));
                } else if (target instanceof TypeDefinition.Aggregate aggregateTarget) {
                    // Detect back-reference: aggregate has EntityCollection pointing to owner
                    boolean isBackRef = isBackReference(aggregateTarget, ownerFqn);

                    // Treat aggregate target as entity for FK purposes
                    // Create a synthetic Entity view of the Aggregate for the association
                    TypeDefinition.Entity entityView = aggregateTarget.asEntity();
                    props.associations().add(new TypeDefinition.Prop.Association(fieldName,
                            targetFqn, entityView, Names.fkColumn(fieldName), isBackRef, false, null,
                            declarationOrder));
                } else if (target == null) {
                    // Target not available yet - add placeholder with null target for resolution pass
                    props.associations().add(new TypeDefinition.Prop.Association(fieldName,
                            targetFqn, null, Names.fkColumn(fieldName), false, false, null, declarationOrder));
                    // Track for resolution pass
                    graph.deferTarget(ownerFqn, fieldName, targetFqn);
                }
                return;
            }
        }

        // Default: scalar
        props.scalars().add(new TypeDefinition.Prop.Scalar(fieldName, typeFqn(fieldType),
                Names.toSnakeCase(fieldName), true, declarationOrder));
    }

    // ── Field classification — value objects ─────────────────────────────

    private void classifyVOField(VariableElement field, Props props, int declarationOrder) {
        String fieldName = field.getSimpleName().toString();
        TypeMirror fieldType = field.asType();
        TypeElement fieldTypeElement = asTypeElement(fieldType);
        if (fieldTypeElement != null && isVO(fieldTypeElement)) {
            TypeDefinition voDef = buildEmbeddedVO(fieldTypeElement);
            props.embedded().add(new TypeDefinition.Prop.Embedded(fieldName,
                    fieldTypeElement.getQualifiedName().toString(),
                    (TypeDefinition.ValueObject) voDef, null, declarationOrder));
            return;
        }
        
        // Handle List<X> in VOs - could be ElementCollection or EntityCollection
        if (isList(fieldType)) {
            TypeMirror elementType = elementTypeOf(fieldType);
            if (elementType != null) {
                TypeElement elementTE = asTypeElement(elementType);
                if (elementTE != null) {
                    if (isRecordEntityOrAggregate(elementTE)) {
                        diagnostics.error("fluda-data: record type " + elementTE.getQualifiedName()
                                + " cannot be used as an entity-collection element type ('" + fieldName
                                + "'); only element-collection and plain embedded-field usage are supported "
                                + "for records this pass (issue #4)", field);
                        return;
                    }
                    if (isEntityOrAggregate(elementTE)) {
                        // EntityCollection within a VO
                        String targetFqn = elementTE.getQualifiedName().toString();
                        TypeDefinition target = get(targetFqn);
                        if (target instanceof TypeDefinition.Entity entityTarget) {
                            props.entityCollections().add(new TypeDefinition.Prop.EntityCollection(fieldName,
                                    targetFqn, entityTarget, Names.fkColumn(fieldName), null, declarationOrder));
                        }
                        return;
                    }
                    // Non-entity list elements: only @ValueObject elements have a child-table shape.
                    String elementFqn = elementTE.getQualifiedName().toString();
                    if (reportDisallowedElementType(field, elementTE, elementFqn, fieldName)) {
                        return;
                    }

                    graph.markElementCollectionValueObject(elementFqn);
                    TypeDefinition targetType = graph.get(elementFqn);
                    if (targetType == null && !inProgress.contains(elementFqn)) {
                        scanType(elementTE, false);
                        targetType = graph.get(elementFqn);
                    }
                    if (targetType instanceof TypeDefinition.ValueObject vo) {
                        props.elementCollections().add(new TypeDefinition.Prop.ElementCollection(fieldName,
                                elementFqn, vo, Names.childTable(elementTE.getSimpleName().toString()),
                                Names.fkColumn(fieldName), declarationOrder));
                    } else {
                        diagnostics.error("fluda-data: element type " + elementFqn + " of field '"
                                + fieldName + "' could not be resolved as a value object", field);
                    }
                    return;
                }
            }
        }
        
        // Handle single-valued entity/aggregate references in VOs
        if (fieldTypeElement != null && isEntityOrAggregate(fieldTypeElement)) {
            String targetFqn = fieldTypeElement.getQualifiedName().toString();
            addAssociation(props.associations(), fieldName, targetFqn, get(targetFqn), false, declarationOrder);
            return;
        }
        
        // Default: scalar
        props.scalars().add(new TypeDefinition.Prop.Scalar(fieldName, typeFqn(fieldType),
                Names.toSnakeCase(fieldName), true, declarationOrder));
    }

    /**
     * Reports why an element-collection element type is disallowed, or does nothing and returns
     * {@code false} when it is allowed (a {@code @ValueObject}).
     *
     * <p>Pure message selection: it reads only {@code elementTE}'s kind and annotations and reports
     * at most one diagnostic. Unlike the rest of the element-collection branch in {@code
     * classifyVOField} that calls this, it never touches the graph and never triggers a scan —
     * extracted on its own because it is genuinely separable from that mutation, not because the
     * surrounding branch is.</p>
     */
    private boolean reportDisallowedElementType(VariableElement field, TypeElement elementTE, String elementFqn,
                                                String fieldName) {
        if (elementTE.getKind() == ElementKind.ENUM
                || elementFqn.startsWith("java.") || elementFqn.startsWith("javax.")) {
            diagnostics.error("fluda-data: unsupported element-collection element type "
                    + elementFqn + " for field '" + fieldName + "'", field);
            return true;
        }
        if (!isVO(elementTE)) {
            // elementTE can no longer be a RECORD here: isVO(TypeElement) now covers every record
            // (issue #4), so the branch that used to sit here reporting "not yet supported... (issue
            // #4)" is dead at this specific check and has been removed rather than left dangling.
            if (declaresIdentifier(elementTE)) {
                diagnostics.error("fluda-data: element type " + elementFqn + " of field '"
                        + fieldName + "' declares an identifier; annotate it with @Entity", field);
            } else {
                diagnostics.error("fluda-data: element type " + elementFqn + " of field '"
                        + fieldName + "' is not annotated; annotate it with @ValueObject", field);
            }
            return true;
        }
        return false;
    }

    /**
     * Adds a to-one association for a resolved target, viewed as an entity (an aggregate target is
     * flattened to its FK-only entity view). No-op when the target is unresolved.
     */
    private void addAssociation(List<TypeDefinition.Prop.Association> associations, String fieldName,
                                String targetFqn, TypeDefinition target, boolean composition,
                                int declarationOrder) {
        TypeDefinition.Entity entityTarget = target != null ? target.asEntity() : null;
        if (entityTarget != null) {
            associations.add(new TypeDefinition.Prop.Association(fieldName, targetFqn, entityTarget,
                    Names.fkColumn(fieldName), false, composition, null, declarationOrder));
        }
    }

    // ── VO builders ──────────────────────────────────────────────────────

    private TypeDefinition buildEmbeddedVO(TypeElement voType) {
        String voFqn = voType.getQualifiedName().toString();
        boolean recordBacked = voType.getKind() == ElementKind.RECORD;
        if (!inProgress.add(voFqn)) {
            diagnostics.note("Cycle detected in VO scanning: " + voFqn + " — skipping embedded fields", voType);
            return new TypeDefinition.ValueObject(voFqn, List.of(), List.of(), List.of(), List.of(), List.of(),
                    recordBacked);
        }
        try {
            Props props = Props.create();
            scanVOProps(voType, props);
            return props.toValueObject(voFqn, recordBacked);
        } finally {
            inProgress.remove(voFqn);
        }
    }

    private void buildElementCollection(String fieldName, TypeElement elementTE, String ownerSingular,
                                        List<TypeDefinition.Prop.ElementCollection> elementCollections,
                                        int declarationOrder) {
        String voFqn = elementTE.getQualifiedName().toString();
        String elementTypeName = elementTE.getSimpleName().toString();
        String childTable = Names.childTable(elementTypeName);
        String parentFkCol = Names.fkColumn(ownerSingular);

        // Track this VO as used in an element collection
        graph.markElementCollectionValueObject(voFqn);

        // Look up the element type's TypeDefinition from the graph
        TypeDefinition targetType = graph.get(voFqn);
        if (targetType == null) {
            // Element type not scanned yet - scan it now
            if (!inProgress.contains(voFqn)) {
                scanType(elementTE, true);
                targetType = graph.get(voFqn);
            }
        }

        elementCollections.add(new TypeDefinition.Prop.ElementCollection(fieldName,
                voFqn, (TypeDefinition.ValueObject) targetType, childTable, parentFkCol, declarationOrder));
    }

    private void scanVOProps(TypeElement voType, Props props) {
        boolean recordOwner = voType.getKind() == ElementKind.RECORD;
        int declarationOrder = 0;
        for (Element member : elements.getAllMembers(voType)) {
            if (member.getKind() != ElementKind.FIELD) continue;
            if (member.getModifiers().contains(Modifier.STATIC)) continue;

            VariableElement field = (VariableElement) member;
            if (recordOwner && rejectUnsupportedRecordVOField(voType, field)) continue;
            if (field.getAnnotation(Identity.class) != null) continue;

            classifyVOField(field, props, declarationOrder++);
        }
    }

    /**
     * Reports, and skips, a record value object's field that this pass does not support yet: an
     * identifier-shaped field (reinforces the entity/aggregate rejection in {@link #buildDefinition}
     * at the field level, in case a record slips through as a VO-scanned type that happens to have an
     * id-shaped field), an {@code @Association}, a {@code List<X>}, or a nested embedded value object
     * (record-in-record and record-embedding-class-VO are both out of scope for this pass). Returns
     * {@code false}, reporting nothing, when the field is a plain scalar the record-as-VO shape
     * supports. Shared by {@link #buildDefinition}'s own field loop (a record scanned directly, e.g.
     * as an element-collection element type) and by {@link #scanVOProps} (a record scanned as an
     * embedded field of some other type), so a record cannot slip past one path and not the other.
     */
    private boolean rejectUnsupportedRecordVOField(TypeElement voType, VariableElement field) {
        String voFqn = voType.getQualifiedName().toString();
        String fieldName = field.getSimpleName().toString();

        if (isIdentifierField(field)) {
            diagnostics.error("fluda-data: record value object " + voFqn + " field '" + fieldName
                    + "' looks like an identifier; records are only supported as implicit value objects, "
                    + "never as entities (issue #4)", field);
            return true;
        }
        if (field.getAnnotation(Association.class) != null) {
            diagnostics.error("fluda-data: record value object " + voFqn + " field '" + fieldName
                    + "' cannot be annotated @Association; associations are not yet supported inside a "
                    + "record value object (issue #4)", field);
            return true;
        }
        if (isList(field.asType())) {
            diagnostics.error("fluda-data: record value object " + voFqn + " field '" + fieldName
                    + "' cannot be a List; list-valued fields are not yet supported inside a record value "
                    + "object (issue #4)", field);
            return true;
        }
        TypeElement fieldTypeElement = asTypeElement(field.asType());
        if (fieldTypeElement != null && isVO(fieldTypeElement)) {
            diagnostics.error("fluda-data: record value object " + voFqn + " field '" + fieldName
                    + "' cannot embed another value object (" + fieldTypeElement.getQualifiedName()
                    + "); nested embedding inside a record value object is not yet supported (issue #4)", field);
            return true;
        }
        return false;
    }

    // ── Entity collection builder ────────────────────────────────────────

    private void buildEntityCollection(String fieldName, TypeElement elementTE,
                                       String ownerSingular, String ownerFqn,
                                       List<TypeDefinition.Prop.EntityCollection> entityCollections,
                                       int declarationOrder) {
        String targetFqn = elementTE.getQualifiedName().toString();
        TypeDefinition target = get(targetFqn);
        String inverseFkColumn = Names.fkColumn(ownerSingular);

        if (target == null) {
            // Target not available yet - defer to resolution pass
            graph.deferTarget(ownerFqn, fieldName, targetFqn);
            // Still add a placeholder with null target for now
            entityCollections.add(new TypeDefinition.Prop.EntityCollection(fieldName,
                    targetFqn, null, inverseFkColumn, null, declarationOrder));
        } else if (target instanceof TypeDefinition.Entity entityTarget) {
            entityCollections.add(new TypeDefinition.Prop.EntityCollection(fieldName,
                    targetFqn, entityTarget, inverseFkColumn, null, declarationOrder));
        }
    }

    // ── Resolution pass ──────────────────────────────────────────────────

    /**
     * The second pass: rebuilds every entity and aggregate whose to-one or to-many relation targets
     * can be resolved against the graph now that all types are scanned. Targets are looked up through
     * the scanner's {@code get}, which can still scan a type on demand and so shares its cycle
     * detection.
     */
    private static final class ReferenceResolver {

        private final TypeGraph graph;
        private final Function<String, TypeDefinition> lookup;

        ReferenceResolver(TypeGraph graph, Function<String, TypeDefinition> lookup) {
            this.graph = graph;
            this.lookup = lookup;
        }

        void resolveAllReferences() {
            List<String> keys = new ArrayList<>(graph.nodes());
            for (String fqn : keys) {
                TypeDefinition definition = graph.get(fqn);
                TypeDefinition resolved = resolveDefinition(definition, fqn);
                if (resolved != definition) {
                    graph.put(fqn, resolved);
                }
            }
        }

        private TypeDefinition resolveDefinition(TypeDefinition definition, String ownerFqn) {
            List<TypeDefinition.Prop.Association> associations;
            List<TypeDefinition.Prop.EntityCollection> entityCollections;
            if (definition instanceof TypeDefinition.Entity entity) {
                associations = entity.associations();
                entityCollections = entity.entityCollections();
            } else if (definition instanceof TypeDefinition.Aggregate aggregate) {
                associations = aggregate.associations();
                entityCollections = aggregate.entityCollections();
            } else {
                return definition;
            }

            List<TypeDefinition.Prop.Association> resolvedAssociations = new ArrayList<>();
            boolean changed = false;
            for (TypeDefinition.Prop.Association assoc : associations) {
                TypeDefinition.Prop.Association resolved = resolveAssociation(assoc, ownerFqn);
                resolvedAssociations.add(resolved);
                if (resolved != assoc) changed = true;
            }

            List<TypeDefinition.Prop.EntityCollection> resolvedEntityCollections = new ArrayList<>();
            for (TypeDefinition.Prop.EntityCollection ec : entityCollections) {
                TypeDefinition.Prop.EntityCollection resolved = resolveEntityCollection(ec, ownerFqn);
                resolvedEntityCollections.add(resolved);
                if (resolved != ec) changed = true;
            }

            if (!changed) {
                return definition;
            }

            return definition.accept(new TypeDefinition.Visitor<>() {
                @Override
                public TypeDefinition visitEntity(TypeDefinition.Entity entity) {
                    return new TypeDefinition.Entity(
                            entity.typeName(), entity.tableName(), entity.id(), entity.version(),
                            entity.scalars(), entity.embedded(), resolvedAssociations, resolvedEntityCollections,
                            entity.elementCollections());
                }

                @Override
                public TypeDefinition visitAggregate(TypeDefinition.Aggregate aggregate) {
                    return new TypeDefinition.Aggregate(
                            aggregate.typeName(), aggregate.tableName(), aggregate.id(),
                            aggregate.version(), aggregate.scalars(), aggregate.embedded(),
                            resolvedAssociations, resolvedEntityCollections, aggregate.elementCollections());
                }

                @Override
                public TypeDefinition visitValueObject(TypeDefinition.ValueObject valueObject) {
                    return valueObject;
                }
            });
        }

        private TypeDefinition.Prop.Association resolveAssociation(TypeDefinition.Prop.Association assoc,
                                                                   String ownerFqn) {
            // Get the original target type from javaType (not the synthetic Entity view)
            TypeDefinition originalTarget = lookup.apply(assoc.javaType());

            if (originalTarget == null) {
                String targetFqn = graph.pendingTarget(ownerFqn, assoc.name());
                if (targetFqn != null) {
                    originalTarget = lookup.apply(targetFqn);
                }
            }

            // Detect back-reference: if original target is Aggregate with EntityCollection pointing to owner
            boolean isBackRef = assoc.backReference();
            if (!isBackRef && originalTarget instanceof TypeDefinition.Aggregate aggregateTarget) {
                isBackRef = isBackReference(aggregateTarget, ownerFqn);
            }

            if (originalTarget instanceof TypeDefinition.Entity entityTarget) {
                return new TypeDefinition.Prop.Association(assoc.name(), assoc.javaType(),
                        entityTarget, assoc.fkColumn(), isBackRef, assoc.composition(), assoc.cascade(),
                        assoc.declarationOrder());
            } else if (originalTarget instanceof TypeDefinition.Aggregate aggregateTarget) {
                // Create synthetic Entity view if needed
                TypeDefinition.Entity entityView;
                if (assoc.definition() != null) {
                    entityView = assoc.definition();
                } else {
                    entityView = aggregateTarget.asEntity();
                }
                return new TypeDefinition.Prop.Association(assoc.name(), assoc.javaType(),
                        entityView, assoc.fkColumn(), isBackRef, assoc.composition(), assoc.cascade(),
                        assoc.declarationOrder());
            }

            return assoc;
        }

        private TypeDefinition.Prop.EntityCollection resolveEntityCollection(TypeDefinition.Prop.EntityCollection ec,
                                                                             String ownerFqn) {
            if (ec.definition() != null) return ec;

            // Try to get target from javaType (fully qualified class name)
            TypeDefinition target = lookup.apply(ec.javaType());
            if (target == null) {
                String targetFqn = graph.pendingTarget(ownerFqn, ec.name());
                if (targetFqn != null) {
                    target = lookup.apply(targetFqn);
                }
            }

            if (target instanceof TypeDefinition.Entity entityTarget) {
                return new TypeDefinition.Prop.EntityCollection(ec.name(), ec.javaType(),
                        entityTarget, ec.fkColumn(), ec.mappedBy(), ec.declarationOrder());
            }

            return ec;
        }
    }

    // ── Type utilities ───────────────────────────────────────────────────

    private static TypeElement asTypeElement(TypeMirror type) {
        if (type == null) return null;
        if (type.getKind() == TypeKind.NONE) return null;
        TypeMirror unwrapped = type;
        if (unwrapped.getKind() == TypeKind.ARRAY) return null;
        if (unwrapped.getKind() != TypeKind.DECLARED) return null;
        Element element = ((DeclaredType) unwrapped).asElement();
        return element instanceof TypeElement te ? te : null;
    }

    private static boolean isEntityOrAggregate(TypeElement te) {
        return te.getAnnotation(Entity.class) != null
                || te.getAnnotation(AggregateRoot.class) != null;
    }

    /** A plain {@code record} counts as a value object without the annotation (issue #4). */
    private static boolean isVO(TypeElement te) {
        return te.getAnnotation(ValueObject.class) != null || te.getKind() == ElementKind.RECORD;
    }

    /**
     * A record carrying an {@code @Entity}/{@code @AggregateRoot} annotation it cannot have (issue #4):
     * {@link #isVO} would otherwise absorb it into the value-object path silently, so every list-element
     * call site that used to branch on {@link #isEntityOrAggregate} alone must check this FIRST.
     */
    private static boolean isRecordEntityOrAggregate(TypeElement te) {
        return te.getKind() == ElementKind.RECORD && isEntityOrAggregate(te);
    }

    /**
     * True when {@code aggregateTarget} owns an {@link TypeDefinition.Prop.EntityCollection} whose
     * element type is {@code ownerFqn} — the back-reference rule shared by the first scan pass
     * ({@code classifyEntityField}) and the second resolution pass ({@code ReferenceResolver}).
     */
    private static boolean isBackReference(TypeDefinition.Aggregate aggregateTarget, String ownerFqn) {
        return aggregateTarget.entityCollections().stream()
                .anyMatch(ec -> ec.javaType().equals(ownerFqn));
    }

    private static boolean isList(TypeMirror type) {
        if (type.getKind() != TypeKind.DECLARED) return false;
        DeclaredType dt = (DeclaredType) type;
        TypeElement te = (TypeElement) dt.asElement();
        return te.getQualifiedName().contentEquals("java.util.List");
    }

    private static TypeMirror elementTypeOf(TypeMirror listType) {
        DeclaredType dt = (DeclaredType) listType;
        List<? extends TypeMirror> typeArgs = dt.getTypeArguments();
        if (typeArgs.isEmpty()) return null;
        return typeArgs.getFirst();
    }

    private String typeFqn(TypeMirror type) {
        if (type.getKind().isPrimitive()) {
            return type.toString();
        }
        Element element = types.asElement(type);
        if (element instanceof TypeElement te) {
            return te.getQualifiedName().toString();
        }
        return type.toString();
    }
}
