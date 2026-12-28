/*
 * Copyright 2021-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dk.trustworks.essentials.components.adminapi.rest.workflows;

import dk.trustworks.essentials.components.workflows.api.*;
import dk.trustworks.essentials.components.workflows.upgrade.UpgradeSummary;
import dk.trustworks.essentials.shared.security.EssentialsSecurityRoles;
import org.junit.jupiter.api.*;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.*;

import java.lang.reflect.*;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The hand-written OpenAPI fragment {@value #FRAGMENT} against {@link DurableWorkflowsController}: every handler method
 * has exactly one path and method in the fragment and the fragment has nothing else, every operation lists its roles
 * under {@code x-required-roles} (the extension the generated admin API contract uses), exactly the operations whose
 * response carries application payloads list the payload roles under {@code x-payload-roles}, every path parameter is
 * declared, every query parameter and request body matches the handler's {@code @RequestParam}s and {@code @RequestBody}
 * (name, required flag, default) and every schema reference resolves. Every schema has the type of the Java type it
 * describes: each DTO property its record component's (type, format, {@code $ref}, array items), and each DTO schema's
 * {@code required}/{@code nullable} follow from its components: a primitive component and a reference-typed one listed in
 * {@link #NON_NULL_REFERENCES} are required and not nullable, every other reference-typed component (a boxed one
 * included) is nullable and not required. Which reference-typed components are never null is not derived from the
 * code: it is decided by hand in {@link #NON_NULL_REFERENCES}, which must name every DTO schema. Each operation's {@code 200}
 * response has the type of its handler's return type, its {@code requestBody} that of the {@code @RequestBody} parameter,
 * and each query and path parameter that of its {@code @RequestParam} or {@code @PathVariable}. Parsed with Jackson 3 only: swagger-core (Jackson 2) is banned here.
 */
class DurableWorkflowsAdminOpenApiFragmentTest {
    private static final String  FRAGMENT       = "/META-INF/essentials/durable-workflows-admin-openapi.json";
    private static final Pattern PATH_PARAMETER = Pattern.compile("\\{([^}]+)}");
    private static final String  READER         = DurableWorkflowsRoles.WORKFLOW_READER;
    private static final String  WRITER         = DurableWorkflowsRoles.WORKFLOW_WRITER;
    private static final String  PAYLOADS       = DurableWorkflowsRoles.WORKFLOW_PAYLOAD_READER;
    /** The responses that carry application payloads, redacted without {@link #PAYLOADS} */
    private static final Set<Class<?>> PAYLOAD_RESPONSES = Set.of(ApiWorkflowInstanceDetail.class, ApiShadowResult.class);
    private static final String  ADMIN          = EssentialsSecurityRoles.ESSENTIALS_ADMIN.getRoleName();
    /** Schema keywords about a value rather than its type, left out when a schema is compared with its Java type */
    private static final Set<String> VALUE_KEYWORDS = Set.of("description", "nullable", "enum", "minimum", "maximum", "default", "required");
    /** Wrapper types: a record component of one of these exists to be null, so it is never listed in {@link #NON_NULL_REFERENCES} */
    private static final Set<Class<?>> BOXED = Set.of(Integer.class, Long.class, Boolean.class, Short.class, Byte.class, Double.class, Float.class, Character.class);
    /**
     * Per DTO schema, the reference-typed (non-primitive) record components that are never null: the ones the SPI always
     * sets in a response, and the ones a request must carry (the SPI answers 400 without them). Each is required and not
     * nullable; every other reference-typed component is nullable and not required. Every DTO schema has an entry, so a
     * new schema or record component forces a decision here.
     */
    private static final Map<String, Set<String>> NON_NULL_REFERENCES = Map.ofEntries(
            Map.entry("ApiWorkflowInstance", Set.of("type", "workflowId", "status")),
            Map.entry("ApiWorkflowInstancesPage", Set.of("instances")),
            Map.entry("ApiTimelineEntry", Set.of("kind", "event")),
            Map.entry("ApiStepAttempt", Set.of()),
            Map.entry("ApiWorkflowStep", Set.of("step", "state", "attempts")),
            Map.entry("ApiWorkflowInstanceDetail", Set.of("instance", "timeline", "steps")),
            Map.entry("ApiWorkflowDeadLetters", Set.of()),
            Map.entry("ApiSignalRequest", Set.of("payloadType", "payload")),
            Map.entry("ApiReasonRequest", Set.of()),
            Map.entry("DurableWorkflowsActionResult", Set.of()),
            Map.entry("ApiUpgradeResult", Set.of("type")),
            Map.entry("ApiUpgradeAllResult", Set.of("type", "upgraded", "refused", "retryLater")),
            Map.entry("ApiUpgradeCheckResult", Set.of("type", "wouldUpgrade", "wouldRefuse", "retryLater")),
            Map.entry("ApiRunningVersionCount", Set.of("type")),
            Map.entry("ApiWorkflowUpgrade", Set.of("type", "upgradeClass", "renamed", "dropped", "payloadConversions")),
            Map.entry("ApiShadowStub", Set.of("requestType")),
            Map.entry("ApiShadowSignal", Set.of("after", "payloadType", "payload")),
            Map.entry("ApiShadowRequest", Set.of()),
            Map.entry("ApiShadowTraceEntry", Set.of("fact", "effects")),
            Map.entry("ApiShadowResult", Set.of("outcome", "trace", "unstubbed")));

    private static JsonNode fragment;

    @BeforeAll
    static void load() throws Exception {
        try (var in = DurableWorkflowsAdminOpenApiFragmentTest.class.getResourceAsStream(FRAGMENT)) {
            assertThat(in).as(FRAGMENT + " on the class path").isNotNull();
            fragment = JsonMapper.builder().build().readTree(in);
        }
    }

    /** "GET /workflows/instances" etc., from the controller's mappings; the class-level base path is left out. */
    private static Map<String, String> controllerOperations() {
        var operations = new TreeMap<String, String>();
        for (var method : DurableWorkflowsController.class.getDeclaredMethods()) {
            var get  = method.getAnnotation(GetMapping.class);
            var post = method.getAnnotation(PostMapping.class);
            if (get != null) {
                assertThat(get.value()).as(method.getName()).hasSize(1);
                assertThat(operations.put("GET " + get.value()[0], method.getName())).as("duplicate mapping " + method).isNull();
            } else if (post != null) {
                assertThat(post.value()).as(method.getName()).hasSize(1);
                assertThat(operations.put("POST " + post.value()[0], method.getName())).as("duplicate mapping " + method).isNull();
            }
        }
        return operations;
    }

    private static Map<String, JsonNode> fragmentOperations() {
        var operations = new TreeMap<String, JsonNode>();
        fragment.get("paths").properties().forEach(path -> path.getValue().properties().forEach(op -> {
            assertThat(op.getKey()).as("HTTP method under " + path.getKey()).isIn("get", "post", "put", "delete", "patch");
            operations.put(op.getKey().toUpperCase(Locale.ROOT) + " " + path.getKey(), op.getValue());
        }));
        return operations;
    }

    @Test
    void the_class_level_mapping_is_the_admin_base_path() {
        assertThat(DurableWorkflowsController.class.getAnnotation(RequestMapping.class).value())
                .containsExactly(dk.trustworks.essentials.components.adminapi.rest.AdminApiPaths.BASE_PATH_PLACEHOLDER);
    }

    @Test
    void every_controller_mapping_is_in_the_fragment_and_nothing_else_is() {
        assertThat(fragmentOperations().keySet()).containsExactlyInAnyOrderElementsOf(controllerOperations().keySet());
    }

    @Test
    void every_operation_lists_its_roles() {
        fragmentOperations().forEach((key, operation) -> {
            var roles = new ArrayList<String>();
            var node = operation.get("x-required-roles");
            assertThat(node).as(key + " x-required-roles").isNotNull();
            node.forEach(r -> roles.add(r.asString()));
            var expected = key.startsWith("GET ") || key.endsWith("/shadow") ? READER : WRITER;
            assertThat(roles).as(key).containsExactly(expected, ADMIN);
        });
    }

    @Test
    void exactly_the_operations_returning_payloads_list_the_payload_roles() {
        var payloadOperations = new TreeSet<String>();
        for (var method : DurableWorkflowsController.class.getDeclaredMethods()) {
            if (!PAYLOAD_RESPONSES.contains(method.getReturnType())) {
                continue;
            }
            var get  = method.getAnnotation(GetMapping.class);
            var post = method.getAnnotation(PostMapping.class);
            if (get == null && post == null) {
                continue;
            }
            payloadOperations.add(get != null ? "GET " + get.value()[0] : "POST " + post.value()[0]);
        }
        assertThat(payloadOperations).hasSize(PAYLOAD_RESPONSES.size());
        fragmentOperations().forEach((key, operation) -> {
            var node = operation.get("x-payload-roles");
            if (payloadOperations.contains(key)) {
                assertThat(node).as(key + " x-payload-roles").isNotNull();
                var roles = new ArrayList<String>();
                node.forEach(r -> roles.add(r.asString()));
                assertThat(roles).as(key).containsExactly(PAYLOADS, ADMIN);
            } else {
                assertThat(node).as(key + " has no payloads").isNull();
            }
        });
    }

    @Test
    void every_operation_is_tagged_and_has_a_unique_operation_id() {
        var ids = new HashSet<String>();
        fragmentOperations().forEach((key, operation) -> {
            assertThat(operation.get("tags").get(0).asString()).as(key).isEqualTo("durable-workflows");
            assertThat(ids.add(operation.get("operationId").asString())).as(key + " operationId unique").isTrue();
            assertThat(operation.get("responses").has("200")).as(key + " 200").isTrue();
            for (var status : List.of("400", "401", "403", "500")) {
                assertThat(operation.get("responses").get(status).get("content").get("application/json").get("schema").get("$ref").asString())
                        .as(key + " " + status).isEqualTo("#/components/schemas/Error");
            }
        });
    }

    @Test
    void every_path_parameter_is_declared() {
        fragmentOperations().forEach((key, operation) -> {
            var path = key.substring(key.indexOf(' ') + 1);
            var declared = new HashSet<String>();
            if (operation.has("parameters")) {
                operation.get("parameters").forEach(p -> {
                    if ("path".equals(p.get("in").asString())) {
                        declared.add(p.get("name").asString());
                    }
                });
            }
            var inTemplate = new HashSet<String>();
            PATH_PARAMETER.matcher(path).results().forEach(m -> inTemplate.add(m.group(1)));
            assertThat(declared).as(key).isEqualTo(inTemplate);
        });
    }

    /**
     * Every {@code @RequestParam} of a handler is an {@code in: query} parameter of its operation with the same name,
     * {@code required} flag and schema {@code default}, the operation has no other query parameter, and it has a
     * {@code requestBody} exactly when the handler takes a {@code @RequestBody}, with the same {@code required} flag.
     */
    @Test
    void every_query_parameter_and_request_body_matches_the_controller() {
        var fragmentOperations = fragmentOperations();
        for (var method : DurableWorkflowsController.class.getDeclaredMethods()) {
            var get  = method.getAnnotation(GetMapping.class);
            var post = method.getAnnotation(PostMapping.class);
            if (get == null && post == null) {
                continue;
            }
            var key       = get != null ? "GET " + get.value()[0] : "POST " + post.value()[0];
            var operation = fragmentOperations.get(key);
            assertThat(operation).as(key).isNotNull();

            var expectedQuery = new TreeMap<String, String>();
            RequestBody body  = null;
            for (var parameter : method.getParameters()) {
                var requestParam = parameter.getAnnotation(RequestParam.class);
                if (requestParam != null) {
                    var name = declaredName(parameter, requestParam.name(), requestParam.value());
                    var hasDefault = !ValueConstants.DEFAULT_NONE.equals(requestParam.defaultValue());
                    var required   = requestParam.required() && !hasDefault;
                    expectedQuery.put(name, "required=" + required + " default=" + (hasDefault ? requestParam.defaultValue() : null));
                }
                if (parameter.getAnnotation(RequestBody.class) != null) {
                    body = parameter.getAnnotation(RequestBody.class);
                }
            }

            var declaredQuery = new TreeMap<String, String>();
            if (operation.has("parameters")) {
                operation.get("parameters").forEach(p -> {
                    if ("query".equals(p.get("in").asString())) {
                        var defaultNode = p.path("schema").get("default");
                        var defaultValue = defaultNode == null ? null : defaultNode.isString() ? defaultNode.asString() : defaultNode.toString();
                        declaredQuery.put(p.get("name").asString(), "required=" + p.path("required").asBoolean(false) + " default=" + defaultValue);
                    }
                });
            }
            assertThat(declaredQuery).as(key + " query parameters").isEqualTo(expectedQuery);

            if (body == null) {
                assertThat(operation.has("requestBody")).as(key + " has no request body").isFalse();
            } else {
                assertThat(operation.has("requestBody")).as(key + " requestBody").isTrue();
                assertThat(operation.get("requestBody").path("required").asBoolean(false)).as(key + " requestBody required").isEqualTo(body.required());
            }
        }
    }

    @Test
    void every_limit_description_states_the_spi_page_size_bound() {
        var limits = new TreeMap<String, String>();
        fragmentOperations().forEach((key, operation) -> operation.path("parameters").forEach(p -> {
            if ("limit".equals(p.get("name").asString())) {
                limits.put(key, p.get("description").asString());
            }
        }));
        assertThat(limits).containsOnlyKeys("GET /workflows/instances",
                                            "GET /workflows/instances/{type}/{workflowId}",
                                            "GET /workflows/types/{type}/versions/{version}/upgrade-check",
                                            "POST /workflows/types/{type}/versions/{version}/upgrade");
        assertThat(limits.values()).allSatisfy(description -> assertThat(description).contains("at most " + DefaultDurableWorkflowsApi.MAX_PAGE_SIZE));
    }

    @Test
    void the_upgrade_result_lists_state_how_many_ids_they_hold() {
        var schemas = fragment.get("components").get("schemas");
        for (var list : List.of("ApiUpgradeAllResult/upgraded", "ApiUpgradeAllResult/refused", "ApiUpgradeAllResult/retryLater",
                                "ApiUpgradeCheckResult/wouldUpgrade", "ApiUpgradeCheckResult/wouldRefuse", "ApiUpgradeCheckResult/retryLater")) {
            var description = schemas.at("/" + list.replace("/", "/properties/") + "/description").asString();
            assertThat(description).as(list).endsWith("the first " + UpgradeSummary.MAX_LISTED_IDS + ".");
        }
    }

    @Test
    void every_schema_reference_resolves() {
        var schemas = fragment.get("components").get("schemas");
        var refs = new ArrayList<String>();
        collectRefs(fragment, refs);
        assertThat(refs).isNotEmpty();
        refs.forEach(ref -> {
            assertThat(ref).startsWith("#/components/schemas/");
            assertThat(schemas.has(ref.substring("#/components/schemas/".length()))).as(ref).isTrue();
        });
    }

    @Test
    void every_dto_schema_has_exactly_the_record_components() throws Exception {
        var schemas = fragment.get("components").get("schemas");
        var names = new ArrayList<String>();
        schemas.propertyNames().forEach(names::add);
        assertThat(NON_NULL_REFERENCES.keySet()).as("every DTO schema, and only those, has a NON_NULL_REFERENCES entry")
                                                .containsExactlyInAnyOrderElementsOf(names.stream().filter(n -> !"Error".equals(n)).toList());
        for (var name : names) {
            if ("Error".equals(name)) {
                continue;
            }
            var type = name.startsWith("Api") ? Class.forName(DurableWorkflowsRoles.class.getPackageName() + "." + name) : Class.forName(getClass().getPackageName() + "." + name);
            assertThat(type.isRecord()).as(name).isTrue();
            var components = Arrays.stream(type.getRecordComponents()).map(java.lang.reflect.RecordComponent::getName).toList();
            var schema = schemas.get(name);
            assertThat(schema.has("properties")).as(name + " has properties").isTrue();
            var properties = new ArrayList<String>();
            schema.get("properties").propertyNames().forEach(properties::add);
            assertThat(properties).as(name).containsExactlyInAnyOrderElementsOf(components);

            var required = new TreeSet<String>();
            schema.path("required").forEach(r -> required.add(r.asString()));
            assertThat(required).as(name + " required lists only its properties").isSubsetOf(components);
            var nonNull = NON_NULL_REFERENCES.get(name);
            assertThat(nonNull).as(name + " NON_NULL_REFERENCES names only its record components").isSubsetOf(components);
            var expectedRequired = new TreeSet<>(nonNull);
            for (var component : type.getRecordComponents()) {
                var where    = name + "." + component.getName();
                var property = schema.get("properties").get(component.getName());
                assertThat(typeOf(property)).as(where + " schema").isEqualTo(expectedSchema(component.getGenericType(), where));
                var nullable = property.path("nullable").asBoolean(false);
                if (component.getType().isPrimitive()) {
                    assertThat(nonNull).as(where + " is primitive, so not listed in NON_NULL_REFERENCES").doesNotContain(component.getName());
                    expectedRequired.add(component.getName());
                    assertThat(nullable).as(where + " is primitive, so not nullable").isFalse();
                } else if (nonNull.contains(component.getName())) {
                    assertThat(BOXED).as(where + " is boxed, so it exists to be null and is not in NON_NULL_REFERENCES").doesNotContain(component.getType());
                    assertThat(nullable).as(where + " is never null (NON_NULL_REFERENCES), so not nullable").isFalse();
                } else {
                    assertThat(nullable).as(where + " may be null (not in NON_NULL_REFERENCES), so nullable").isTrue();
                }
            }
            assertThat(required).as(name + " required = its primitive components plus its NON_NULL_REFERENCES").isEqualTo(expectedRequired);
        }
    }

    /**
     * Every handler's {@code 200} response schema is its return type's schema, its {@code requestBody} schema is its
     * {@code @RequestBody} parameter's, and every {@code @RequestParam} and {@code @PathVariable} has the schema of its
     * Java type (the same mapping as the DTO properties: {@code int} to {@code integer}/{@code int32}, a {@code List}
     * of records to an array of {@code $ref}s and so on).
     */
    @Test
    void every_operation_schema_matches_the_controller_signature() {
        var fragmentOperations = fragmentOperations();
        for (var method : DurableWorkflowsController.class.getDeclaredMethods()) {
            var get  = method.getAnnotation(GetMapping.class);
            var post = method.getAnnotation(PostMapping.class);
            if (get == null && post == null) {
                continue;
            }
            var key       = get != null ? "GET " + get.value()[0] : "POST " + post.value()[0];
            var operation = fragmentOperations.get(key);
            assertThat(operation).as(key).isNotNull();

            assertThat(typeOf(operation.path("responses").path("200").path("content").path("application/json").path("schema")))
                    .as(key + " 200 schema").isEqualTo(expectedSchema(method.getGenericReturnType(), key + " return type"));
            for (var parameter : method.getParameters()) {
                var expected     = expectedSchema(parameter.getParameterizedType(), key + " parameter " + parameter.getName());
                var requestParam = parameter.getAnnotation(RequestParam.class);
                var pathVariable = parameter.getAnnotation(PathVariable.class);
                if (parameter.getAnnotation(RequestBody.class) != null) {
                    assertThat(typeOf(operation.path("requestBody").path("content").path("application/json").path("schema")))
                            .as(key + " requestBody schema").isEqualTo(expected);
                } else if (requestParam != null) {
                    var name = declaredName(parameter, requestParam.name(), requestParam.value());
                    assertThat(typeOf(fragmentParameter(operation, "query", name, key))).as(key + " query parameter " + name).isEqualTo(expected);
                } else if (pathVariable != null) {
                    var name = declaredName(parameter, pathVariable.name(), pathVariable.value());
                    assertThat(typeOf(fragmentParameter(operation, "path", name, key))).as(key + " path parameter " + name).isEqualTo(expected);
                }
            }
        }
    }

    /** A Spring binding annotation's {@code name}, else its {@code value}, else the compiled-in parameter name. */
    private static String declaredName(java.lang.reflect.Parameter parameter, String name, String value) {
        if (!name.isEmpty()) {
            return name;
        }
        if (!value.isEmpty()) {
            return value;
        }
        assertThat(parameter.isNamePresent()).as(parameter + " name compiled in (-parameters)").isTrue();
        return parameter.getName();
    }

    /** The schema of the operation's parameter {@code name} declared {@code in} query or path. */
    private static JsonNode fragmentParameter(JsonNode operation, String in, String name, String key) {
        var found = new ArrayList<JsonNode>();
        operation.path("parameters").forEach(p -> {
            if (in.equals(p.path("in").asString(null)) && name.equals(p.path("name").asString(null))) {
                found.add(p.get("schema"));
            }
        });
        assertThat(found).as(key + " " + in + " parameter " + name).hasSize(1);
        return found.getFirst();
    }

    /**
     * The schema a value of the Java {@code type} is written as by the admin API's mapper, keywords that describe
     * its values rather than its type ({@link #VALUE_KEYWORDS}) left out: {@code int}/{@code Integer} as
     * {@code integer}/{@code int32}, {@code long}/{@code Long} as {@code integer}/{@code int64}, {@code boolean} as
     * {@code boolean}, {@code String}, an enum and a {@code Duration} (ISO-8601) as {@code string}, an {@code Instant}
     * as {@code string}/{@code date-time}, a collection as an {@code array} of its element's schema, a {@code Map} as
     * an {@code object} whose {@code additionalProperties} is its value's schema, a record as a {@code $ref} to the
     * schema of its simple name, and a {@code JsonNode} (any JSON value) as an empty schema.
     */
    private static ObjectNode expectedSchema(Type type, String where) {
        var schema = JsonNodeFactory.instance.objectNode();
        if (type instanceof ParameterizedType parameterized && parameterized.getRawType() instanceof Class<?> raw) {
            if (Collection.class.isAssignableFrom(raw)) {
                schema.put("type", "array");
                schema.set("items", expectedSchema(parameterized.getActualTypeArguments()[0], where));
                return schema;
            }
            if (Map.class.isAssignableFrom(raw)) {
                schema.put("type", "object");
                schema.set("additionalProperties", expectedSchema(parameterized.getActualTypeArguments()[1], where));
                return schema;
            }
        }
        assertThat(type).as(where + ": no schema mapping for " + type).isInstanceOf(Class.class);
        var c = (Class<?>) type;
        if (c == int.class || c == Integer.class) {
            schema.put("type", "integer");
            schema.put("format", "int32");
        } else if (c == long.class || c == Long.class) {
            schema.put("type", "integer");
            schema.put("format", "int64");
        } else if (c == boolean.class || c == Boolean.class) {
            schema.put("type", "boolean");
        } else if (c == String.class || c.isEnum() || c == Duration.class) {
            schema.put("type", "string");
        } else if (c == Instant.class) {
            schema.put("type", "string");
            schema.put("format", "date-time");
        } else if (c.isRecord()) {
            schema.put("$ref", "#/components/schemas/" + c.getSimpleName());
        } else {
            assertThat(JsonNode.class.isAssignableFrom(c)).as(where + ": no schema mapping for " + c.getName()).isTrue();
        }
        return schema;
    }

    /** {@code schema} without its {@link #VALUE_KEYWORDS}, at every level, for comparing with {@link #expectedSchema}. */
    private static ObjectNode typeOf(JsonNode schema) {
        var type = JsonNodeFactory.instance.objectNode();
        schema.properties().forEach(e -> {
            if (!VALUE_KEYWORDS.contains(e.getKey())) {
                type.set(e.getKey(), e.getValue().isObject() ? typeOf(e.getValue()) : e.getValue());
            }
        });
        return type;
    }

    @Test
    void every_status_enum_lists_exactly_the_workflow_instance_statuses() {
        var expected = Arrays.stream(dk.trustworks.essentials.components.workflows.WorkflowInstanceStatus.values()).map(Enum::name).toList();
        var enums = new ArrayList<JsonNode>();
        collectStatusEnums(fragment, enums);
        // The status query parameter of GET /workflows/instances and ApiWorkflowInstance.status
        assertThat(enums).hasSize(2);
        enums.forEach(e -> {
            var values = new ArrayList<String>();
            e.forEach(v -> values.add(v.asString()));
            assertThat(values).containsExactlyElementsOf(expected);
        });
    }

    /** Every string enum of a property or parameter named {@code status}, directly or as its array's items. */
    private static void collectStatusEnums(JsonNode node, List<JsonNode> enums) {
        if (node.isObject()) {
            if ("status".equals(node.path("name").asString(null)) && node.has("schema")) {
                addStringEnum(node.get("schema"), enums);
            }
            var properties = node.get("properties");
            if (properties != null && properties.isObject() && properties.has("status")) {
                addStringEnum(properties.get("status"), enums);
            }
            node.properties().forEach(e -> collectStatusEnums(e.getValue(), enums));
        } else if (node.isArray()) {
            node.forEach(child -> collectStatusEnums(child, enums));
        }
    }

    private static void addStringEnum(JsonNode schema, List<JsonNode> enums) {
        var s = "array".equals(schema.path("type").asString(null)) ? schema.path("items") : schema;
        if ("string".equals(s.path("type").asString(null)) && s.has("enum")) {
            enums.add(s.get("enum"));
        }
    }

    private static void collectRefs(JsonNode node, List<String> refs) {
        if (node.isObject()) {
            node.properties().forEach(e -> {
                if ("$ref".equals(e.getKey())) {
                    refs.add(e.getValue().asString());
                } else {
                    collectRefs(e.getValue(), refs);
                }
            });
        } else if (node.isArray()) {
            node.forEach(child -> collectRefs(child, refs));
        }
    }
}
