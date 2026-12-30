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
package dk.trustworks.essentials.components.boot.autoconfigure.admin.workflows.ui;

import dk.trustworks.essentials.components.boot.autoconfigure.admin.ui.ContributedAdminView;
import dk.trustworks.essentials.components.workflows.api.DurableWorkflowsRoles;

import java.util.*;

/**
 * The <em>Workflows</em> view of the Essentials admin console, contributed through {@link ContributedAdminView}.
 * <p>
 * Shown to a viewer holding {@link DurableWorkflowsRoles#WORKFLOW_READER} (or {@code essentials_admin}): every view of
 * the page starts with a read, and the payload role or the writer role alone reads nothing. The {@link #WRITE}
 * capability ({@link DurableWorkflowsRoles#WORKFLOW_WRITER}) enables the operator actions in the browser. Both only
 * decide what the page offers; the durable workflows admin API authorizes every request itself.
 */
public class WorkflowsAdminView implements ContributedAdminView {

    /** The view id; also the folder the assets are served from, {@code static/essentials-admin/contrib/workflows/}. */
    public static final String ID    = "workflows";
    /** Capability the browser reads with {@code ctx.can('write')} for signal, retry, resume, upgrade, cancel and terminate. */
    public static final String WRITE = "write";

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String navLabel() {
        return "Workflows";
    }

    @Override
    public Set<String> requiredRoles() {
        return Set.of(DurableWorkflowsRoles.WORKFLOW_READER);
    }

    @Override
    public List<String> scriptUrls() {
        return List.of(ASSET_PATH_PREFIX + ID + "/workflows.js");
    }

    @Override
    public List<String> stylesheetUrls() {
        return List.of(ASSET_PATH_PREFIX + ID + "/workflows.css");
    }

    @Override
    public Map<String, Set<String>> capabilities() {
        return Map.of(WRITE, Set.of(DurableWorkflowsRoles.WORKFLOW_WRITER));
    }
}
