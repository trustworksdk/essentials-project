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

package dk.trustworks.essentials.components.workflows.api;

/**
 * The roles of the durable workflows admin API (phase 9). Reads, a shadow run included, need {@link #WORKFLOW_READER};
 * every change needs {@link #WORKFLOW_WRITER}; {@code ESSENTIALS_ADMIN} may do both.
 * <p>
 * Plain role names rather than {@code EssentialsSecurityRoles} entries, because the durable workflows admin surface
 * lives in unreleased modules until durable workflows ship (maintainer decision QP-0ce9f12906). Folding it into the
 * published admin modules moves these two names into {@code EssentialsSecurityRoles} unchanged.
 */
public final class DurableWorkflowsRoles {
    public static final String WORKFLOW_READER = "essentials_workflow_reader";
    public static final String WORKFLOW_WRITER = "essentials_workflow_writer";

    private DurableWorkflowsRoles() {
    }
}
