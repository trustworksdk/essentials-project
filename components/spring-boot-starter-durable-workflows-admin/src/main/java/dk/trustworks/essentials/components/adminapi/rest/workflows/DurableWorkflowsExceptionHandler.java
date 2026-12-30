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

import dk.trustworks.essentials.components.adminapi.rest.AdminApiExceptionHandler;
import dk.trustworks.essentials.components.adminapi.rest.dto.ApiError;
import dk.trustworks.essentials.components.workflows.upgrade.WorkflowUpgradeRefusedException;
import org.slf4j.*;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

/**
 * Maps {@link WorkflowUpgradeRefusedException} to {@code 409 Conflict} with the admin API's {@code Error} body.
 * <p>
 * The exception is an {@link IllegalStateException}, which {@link AdminApiExceptionHandler} would answer as {@code 500};
 * this advice is ordered first and scoped to {@link DurableWorkflowsController} so it wins for that one exception and
 * leaves every other mapping to the shared handler.
 */
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(assignableTypes = DurableWorkflowsController.class)
public class DurableWorkflowsExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(DurableWorkflowsExceptionHandler.class);

    /** The upgrade cannot be applied to the instance now (or ever); the message says which and why. */
    @ExceptionHandler(WorkflowUpgradeRefusedException.class)
    public ResponseEntity<ApiError> handleUpgradeRefused(WorkflowUpgradeRefusedException e) {
        log.debug("Admin API workflow upgrade refused: {}", e.getMessage());
        var status = HttpStatus.CONFLICT;
        return ResponseEntity.status(status)
                             .contentType(MediaType.APPLICATION_JSON)
                             .body(new ApiError(status.value(), status.getReasonPhrase(), e.getMessage()));
    }
}
