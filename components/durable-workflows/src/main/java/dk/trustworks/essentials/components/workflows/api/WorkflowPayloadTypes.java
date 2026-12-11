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

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.activity.Activity;

import java.lang.reflect.*;
import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The allow-list of payload types the admin API reads from JSON by name. A type name sent by a caller is looked up
 * here by exact class name and nothing else; {@code Class.forName} is never called on it, so a caller can never make
 * the server load or instantiate a class the application did not register:
 * <ul>
 *     <li>signal types: those a registered version of the workflow type lists in {@link WorkflowDefinition#signalTypes()};</li>
 *     <li>stub request types: the request types of registered activities;</li>
 *     <li>stub result types: the {@code RES} of registered {@link Activity} implementations (an {@code AsyncActivity}
 *     declares none);</li>
 *     <li>a shadow input: the {@code INPUT} of the chosen definition;</li>
 *     <li>plus, for signals and results, any type the application allows explicitly.</li>
 * </ul>
 * Computed from the registry on each call, so a type registered later is known.
 */
public final class WorkflowPayloadTypes {
    private final WorkflowRegistry registry;
    private final Set<Class<?>>    additional;

    public WorkflowPayloadTypes(WorkflowRegistry registry, Set<Class<?>> additional) {
        this.registry = requireNonNull(registry, "No registry provided");
        this.additional = Set.copyOf(requireNonNull(additional, "No additional provided"));
    }

    /** A signal type the workflow type accepts */
    public Class<?> signalType(WorkflowName type, String typeName) {
        var allowed = new LinkedHashSet<Class<?>>();
        registry.types().stream().filter(t -> t.name().equals(type))
                .forEach(t -> registry.definition(t).ifPresent(d -> allowed.addAll(d.signalTypes())));
        allowed.addAll(additional);
        return find(allowed, typeName, "signal type of workflow type '" + type + "'");
    }

    /** The request type of a registered activity */
    public Class<?> requestType(String typeName) {
        var allowed = new LinkedHashSet<Class<?>>();
        registry.activities().forEach(a -> allowed.add(a.requestType()));
        return find(allowed, typeName, "request type of a registered activity");
    }

    /** The result type of a registered activity, or an explicitly allowed type */
    public Class<?> resultType(String typeName) {
        var allowed = new LinkedHashSet<Class<?>>();
        registry.activities().forEach(a -> {
            var result = typeArgument(a.activity().getClass(), Activity.class, 1);
            if (result != null) {
                allowed.add(result);
            }
        });
        allowed.addAll(additional);
        return find(allowed, typeName, "result type of a registered activity");
    }

    /** The {@code INPUT} of a definition, or empty when it cannot be resolved from its class */
    public static Optional<Class<?>> inputType(WorkflowDefinition<?, ?> definition) {
        return Optional.ofNullable(typeArgument(definition.getClass(), WorkflowDefinition.class, 0));
    }

    private static Class<?> find(Set<Class<?>> allowed, String typeName, String what) {
        if (typeName == null || typeName.isBlank()) {
            throw new IllegalArgumentException("No payload type given; expected a " + what);
        }
        return allowed.stream().filter(c -> c.getName().equals(typeName)).findFirst()
                      .orElseThrow(() -> new IllegalArgumentException("'" + typeName + "' is not a " + what + " (allowed: " +
                                                                      allowed.stream().map(Class::getName).sorted().toList() + ")"));
    }

    /**
     * The class bound to type parameter {@code index} of {@code target} by {@code type} or one of its supertypes;
     * null when it is not a concrete class
     */
    static Class<?> typeArgument(Class<?> type, Class<?> target, int index) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            var supertypes = new ArrayList<Type>(Arrays.asList(c.getGenericInterfaces()));
            supertypes.add(c.getGenericSuperclass());
            for (var supertype : supertypes) {
                if (supertype instanceof ParameterizedType p && p.getRawType() == target) {
                    return p.getActualTypeArguments()[index] instanceof Class<?> bound ? bound : null;
                }
                if (supertype instanceof ParameterizedType p && p.getRawType() instanceof Class<?> raw && raw.isInterface() && target.isAssignableFrom(raw)) {
                    var nested = typeArgument(raw, target, index);
                    if (nested != null) {
                        return nested;
                    }
                }
            }
        }
        return null;
    }
}
