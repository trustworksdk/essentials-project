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
import dk.trustworks.essentials.shared.security.EssentialsSecurityRoles;
import org.junit.jupiter.api.*;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The hand-written OpenAPI fragment {@value #FRAGMENT} against {@link DurableWorkflowsController}: every handler method
 * has exactly one path and method in the fragment and the fragment has nothing else, every operation lists its roles
 * under {@code x-required-roles} (the extension the generated admin API contract uses), exactly the operations whose
 * response carries application payloads list the payload roles under {@code x-payload-roles}, every path parameter is
 * declared, every query parameter and request body matches the handler's {@code @RequestParam}s and {@code @RequestBody}
 * (name, required flag, default) and every schema reference resolves. Parsed with Jackson 3 only: swagger-core (Jackson 2) is banned here.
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
                    var name = !requestParam.name().isEmpty() ? requestParam.name() : !requestParam.value().isEmpty() ? requestParam.value() : parameter.getName();
                    assertThat(parameter.isNamePresent() || !requestParam.name().isEmpty() || !requestParam.value().isEmpty())
                            .as(key + " parameter name compiled in (-parameters)").isTrue();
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
    void the_limit_description_states_the_spi_page_size_bound() {
        var limit = new ArrayList<JsonNode>();
        fragment.get("paths").get("/workflows/instances").get("get").get("parameters").forEach(p -> {
            if ("limit".equals(p.get("name").asString())) {
                limit.add(p);
            }
        });
        assertThat(limit).hasSize(1);
        assertThat(limit.getFirst().get("description").asString()).contains("at most " + DefaultDurableWorkflowsApi.MAX_PAGE_SIZE);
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
        for (var name : names) {
            if ("Error".equals(name)) {
                continue;
            }
            var type = name.startsWith("Api") ? Class.forName(DurableWorkflowsRoles.class.getPackageName() + "." + name) : Class.forName(getClass().getPackageName() + "." + name);
            assertThat(type.isRecord()).as(name).isTrue();
            var components = Arrays.stream(type.getRecordComponents()).map(java.lang.reflect.RecordComponent::getName).toList();
            var properties = new ArrayList<String>();
            schemas.get(name).get("properties").propertyNames().forEach(properties::add);
            assertThat(properties).as(name).containsExactlyInAnyOrderElementsOf(components);
        }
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
