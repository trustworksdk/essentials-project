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

import dk.trustworks.essentials.components.adminapi.rest.*;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.api.*;
import org.springframework.web.bind.annotation.*;

import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * HTTP surface for {@link DurableWorkflowsApi}, the {@code durable-workflows} area of the admin API: workflow instances
 * listed and inspected, the operator actions on one instance, version upgrades and their dry run, running counts per version and shadow
 * runs.
 * <p>
 * Lives in a subpackage of {@link AdminApiPaths} so the admin API's {@link AdminApiExceptionHandler} covers it
 * ({@code 400}/{@code 401}/{@code 403}/{@code 404}); {@link DurableWorkflowsExceptionHandler} adds {@code 409} for a
 * refused upgrade. Role checks happen in the SPI: the controller only passes the caller's principal. So does payload
 * redaction: without {@code essentials_workflow_payload_reader} the instance detail and a shadow run come back with their
 * payload JSON null (redacted in a shadow trace) and the payload type names kept. The error text of the instance's
 * dead letters is null as well and its exception type kept, which is null unless the text starts with a package-qualified
 * class name ending in {@code Exception} or {@code Error}.
 * <p>
 * The contract is the hand-written OpenAPI fragment {@code META-INF/essentials/durable-workflows-admin-openapi.json},
 * kept in step with this class by {@code DurableWorkflowsAdminOpenApiFragmentTest}.
 */
@RestController
@RequestMapping(AdminApiPaths.BASE_PATH_PLACEHOLDER)
public class DurableWorkflowsController {
    private static final String INSTANCE = "/workflows/instances/{type}/{workflowId}";

    private final DurableWorkflowsApi       durableWorkflowsApi;
    private final AdminApiPrincipalResolver principalResolver;

    public DurableWorkflowsController(DurableWorkflowsApi durableWorkflowsApi, AdminApiPrincipalResolver principalResolver) {
        this.durableWorkflowsApi = requireNonNull(durableWorkflowsApi, "No durableWorkflowsApi provided");
        this.principalResolver = requireNonNull(principalResolver, "No principalResolver provided");
    }

    @GetMapping("/workflows/instances")
    public ApiWorkflowInstancesPage getInstances(@RequestParam(required = false) String type,
                                                 @RequestParam(required = false) Integer version,
                                                 @RequestParam(name = "status", required = false) List<WorkflowInstanceStatus> statuses,
                                                 @RequestParam(defaultValue = "0") long offset,
                                                 @RequestParam(defaultValue = "100") int limit) {
        return durableWorkflowsApi.getInstances(principal(),
                                                Optional.ofNullable(type).filter(t -> !t.isBlank()).map(WorkflowName::of),
                                                Optional.ofNullable(version),
                                                statuses == null ? Set.of() : Set.copyOf(statuses),
                                                offset,
                                                limit);
    }

    /** {@code offset} and {@code limit} page the timeline; an absent or blank offset is the last page */
    @GetMapping(INSTANCE)
    public ApiWorkflowInstanceDetail getInstance(@PathVariable String type, @PathVariable String workflowId,
                                                 @RequestParam(required = false) Long offset,
                                                 @RequestParam(defaultValue = "100") int limit) {
        return durableWorkflowsApi.getInstance(principal(), WorkflowName.of(type), WorkflowId.of(workflowId), offset, limit)
                                  .orElseThrow(() -> notFound(type, workflowId));
    }

    @PostMapping(INSTANCE + "/signal")
    public DurableWorkflowsActionResult signal(@PathVariable String type, @PathVariable String workflowId, @RequestBody ApiSignalRequest signal) {
        return accepted(durableWorkflowsApi.signal(principal(), WorkflowName.of(type), WorkflowId.of(workflowId), signal), type, workflowId);
    }

    @PostMapping(INSTANCE + "/cancel")
    public DurableWorkflowsActionResult cancel(@PathVariable String type, @PathVariable String workflowId,
                                               @RequestBody(required = false) ApiReasonRequest reason) {
        return accepted(durableWorkflowsApi.cancel(principal(), WorkflowName.of(type), WorkflowId.of(workflowId), reason(reason)), type, workflowId);
    }

    @PostMapping(INSTANCE + "/terminate")
    public DurableWorkflowsActionResult terminate(@PathVariable String type, @PathVariable String workflowId,
                                                  @RequestBody(required = false) ApiReasonRequest reason) {
        return accepted(durableWorkflowsApi.terminate(principal(), WorkflowName.of(type), WorkflowId.of(workflowId), reason(reason)), type, workflowId);
    }

    @PostMapping(INSTANCE + "/retry")
    public DurableWorkflowsActionResult retryNow(@PathVariable String type, @PathVariable String workflowId) {
        return accepted(durableWorkflowsApi.retryNow(principal(), WorkflowName.of(type), WorkflowId.of(workflowId)), type, workflowId);
    }

    @PostMapping(INSTANCE + "/resume")
    public DurableWorkflowsActionResult resumeDiverged(@PathVariable String type, @PathVariable String workflowId) {
        return accepted(durableWorkflowsApi.resumeDiverged(principal(), WorkflowName.of(type), WorkflowId.of(workflowId)), type, workflowId);
    }

    @PostMapping(INSTANCE + "/upgrade")
    public ApiUpgradeResult upgrade(@PathVariable String type, @PathVariable String workflowId, @RequestParam int toVersion) {
        return durableWorkflowsApi.upgrade(principal(), WorkflowName.of(type), WorkflowId.of(workflowId), toVersion)
                                  .orElseThrow(() -> notFound(type, workflowId));
    }

    @PostMapping("/workflows/types/{type}/versions/{version}/upgrade")
    public ApiUpgradeAllResult upgradeAll(@PathVariable String type, @PathVariable int version, @RequestParam int toVersion,
                                          @RequestParam(required = false) String startAfter,
                                          @RequestParam(defaultValue = "500") int limit) {
        return durableWorkflowsApi.upgradeAll(principal(), WorkflowType.of(type, version), toVersion, startAfter(startAfter), limit);
    }

    @GetMapping("/workflows/types/{type}/versions/{version}/upgrade-check")
    public ApiUpgradeCheckResult checkUpgradeAll(@PathVariable String type, @PathVariable int version, @RequestParam int toVersion,
                                                 @RequestParam(required = false) String startAfter,
                                                 @RequestParam(defaultValue = "500") int limit) {
        return durableWorkflowsApi.checkUpgradeAll(principal(), WorkflowType.of(type, version), toVersion, startAfter(startAfter), limit);
    }

    /** Blank means absent, as for the other optional parameters */
    private static WorkflowId startAfter(String workflowId) {
        return workflowId == null || workflowId.isBlank() ? null : WorkflowId.of(workflowId);
    }

    @GetMapping("/workflows/running-per-version")
    public List<ApiRunningVersionCount> countRunningPerVersion(@RequestParam(required = false) String type) {
        return durableWorkflowsApi.countRunningPerVersion(principal(), Optional.ofNullable(type).filter(t -> !t.isBlank()).map(WorkflowName::of));
    }

    @GetMapping("/workflows/upgrades")
    public List<ApiWorkflowUpgrade> getUpgrades(@RequestParam(required = false) String type) {
        return durableWorkflowsApi.getUpgrades(principal(), Optional.ofNullable(type).filter(t -> !t.isBlank()).map(WorkflowName::of));
    }

    @PostMapping("/workflows/{type}/shadow")
    public ApiShadowResult shadow(@PathVariable String type, @RequestBody ApiShadowRequest request) {
        return durableWorkflowsApi.shadow(principal(), WorkflowName.of(type), request);
    }

    private Object principal() {
        return principalResolver.requireAuthenticatedPrincipal();
    }

    private static String reason(ApiReasonRequest request) {
        return request == null ? null : request.reason();
    }

    private static DurableWorkflowsActionResult accepted(boolean found, String type, String workflowId) {
        if (!found) {
            throw notFound(type, workflowId);
        }
        return new DurableWorkflowsActionResult(true);
    }

    private static AdminApiResourceNotFoundException notFound(String type, String workflowId) {
        return new AdminApiResourceNotFoundException("No workflow instance '" + workflowId + "' of type '" + type + "'.");
    }
}
