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

package dk.trustworks.essentials.components.foundation.transaction;

import java.util.*;

/**
 * What the {@link UnitOfWork} implementations share for taking resource registrations back at a rollback to a savepoint
 *
 * @see SavepointJournal
 */
public final class LifecycleCallbackResources {
    private LifecycleCallbackResources() {
    }

    /**
     * One {@link UnitOfWork#registerLifecycleCallbackForResource(Object, UnitOfWorkLifecycleCallback)} call
     *
     * @param callback the callback the resource was registered with
     * @param resource the resource
     */
    public record Registration(UnitOfWorkLifecycleCallback<Object> callback, Object resource) {
    }

    /**
     * Remove registrations from a {@link UnitOfWork}'s resources. A resource is matched by identity, and one registration
     * removes one occurrence (the latest), so a resource that was also registered before the savepoint stays registered
     *
     * @param resources     the resources of the {@link UnitOfWork}, per callback
     * @param registrations the registrations to remove
     */
    public static void unregister(Map<UnitOfWorkLifecycleCallback<Object>, List<Object>> resources, List<Registration> registrations) {
        for (var registration : registrations) {
            var registered = resources.get(registration.callback());
            if (registered == null) {
                continue;
            }
            for (var iterator = registered.listIterator(registered.size()); iterator.hasPrevious(); ) {
                if (iterator.previous() == registration.resource()) {
                    iterator.remove();
                    break;
                }
            }
            if (registered.isEmpty()) {
                resources.remove(registration.callback());
            }
        }
    }
}
