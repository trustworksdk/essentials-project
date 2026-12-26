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

package dk.trustworks.essentials.components.workflows.engine;

import java.util.Optional;

/**
 * Resolves the activity type that handles a request type, at the transition that schedules it. No activity for the
 * request is a divergence (decision G5): the definition asks for something this deployment cannot do.
 */
@FunctionalInterface
public interface ActivityTypeResolver {
    Optional<String> activityTypeFor(Class<?> requestType);

    /**
     * Accepts every request, naming the activity type after the request class. For shadow runs, where stubs stand in
     * for activities and an unstubbed request is handled by the shadow run's strict or lenient mode instead.
     */
    static ActivityTypeResolver anyRequest() {
        return requestType -> Optional.of(requestType.getName());
    }
}
