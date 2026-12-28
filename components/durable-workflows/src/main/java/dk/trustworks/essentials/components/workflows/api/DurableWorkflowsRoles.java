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
 * {@link #WORKFLOW_PAYLOAD_READER} gates no operation. Like the queues' {@code QUEUE_PAYLOAD_READER}, it decides whether
 * a read returns application payloads: without it (or {@code ESSENTIALS_ADMIN}) the instance detail's timeline and a
 * shadow run's result and trace come back with the payload redacted, and the payload type name kept; the error text of the
 * instance's dead letters is left out, and its exception type kept, which is {@code null} unless the text starts with a
 * package-qualified class name ending in {@code Exception} or {@code Error} ({@link ApiWorkflowDeadLetters}).
 * <p>
 * Plain role names rather than {@code EssentialsSecurityRoles} entries, because the durable workflows admin surface
 * lives in unreleased modules until durable workflows ship (maintainer decision QP-0ce9f12906). Folding it into the
 * published admin modules moves these names into {@code EssentialsSecurityRoles} unchanged.
 */
public final class DurableWorkflowsRoles {
    public static final String WORKFLOW_READER = "essentials_workflow_reader";
    public static final String WORKFLOW_WRITER = "essentials_workflow_writer";
    public static final String WORKFLOW_PAYLOAD_READER = "essentials_workflow_payload_reader";

    private DurableWorkflowsRoles() {
    }
}
