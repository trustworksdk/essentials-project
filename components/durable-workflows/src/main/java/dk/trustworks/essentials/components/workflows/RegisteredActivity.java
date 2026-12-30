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

package dk.trustworks.essentials.components.workflows;

import dk.trustworks.essentials.components.workflows.activity.WorkflowActivity;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * An activity accepted by {@link WorkflowRegistry}.
 *
 * @param activityType the stable activity type, {@link WorkflowActivity#value()}
 * @param requestType  the request type resolved from the {@code Activity<REQ, RES>} or {@code AsyncActivity<REQ>}
 *                     interface
 * @param activity     the {@code Activity} or {@code AsyncActivity} instance
 * @param annotation   the class's {@link WorkflowActivity} annotation
 */
public record RegisteredActivity(String activityType, Class<?> requestType, Object activity, WorkflowActivity annotation) {
    public RegisteredActivity {
        requireNonNull(activityType, "No activityType provided");
        requireNonNull(requestType, "No requestType provided");
        requireNonNull(activity, "No activity provided");
        requireNonNull(annotation, "No annotation provided");
    }
}
