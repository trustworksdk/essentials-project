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

import dk.trustworks.essentials.components.workflows.activity.*;
import dk.trustworks.essentials.components.workflows.engine.ActivityTypeResolver;

import dk.trustworks.essentials.components.workflows.upgrade.WorkflowUpgrade;
import java.lang.reflect.*;
import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Registers workflow definitions and activities, and refuses what breaks the rules a definition must keep
 * (enforcement layer 1, always on). A definition has nothing to call if it holds no reference to anything:
 * <ul>
 *     <li>every instance field, in the class and its superclasses, is {@code final}</li>
 *     <li>every instance field's declared type is an allowed value type: primitives and their boxes, {@code String},
 *     enums, records of allowed types, the {@code types} module's single-value types, {@code Duration}, and
 *     {@code List}/{@code Set}/{@code Collection}/{@code Map} of those; a collection's value must be unmodifiable
 *     ({@code List.of}, {@code copyOf}, {@code Collections.unmodifiable*})</li>
 *     <li>every constructor takes only such values</li>
 *     <li>it is not a non-static inner class (which holds its outer instance)</li>
 *     <li>one definition per (type name, version), and one (type name, version) per definition class</li>
 * </ul>
 * Static fields are not checked here; static access (a singleton, {@code Instant.now()}) is for the static rule
 * (layer 2, phase 2) and the double run (layer 3, phase 2).
 * <p>
 * An activity is a class implementing {@link Activity} or {@link AsyncActivity}, annotated {@link WorkflowActivity}.
 * Its request type is resolved from the generic interface. One activity per request type (matched by exact class), and
 * one per activity type name.
 * <p>
 * As an {@link ActivityTypeResolver}, an unregistered request type resolves to nothing, which the transition loop
 * turns into a divergence (decision G5).
 */
public final class WorkflowRegistry implements ActivityTypeResolver {
    private final Map<WorkflowType, WorkflowDefinition<?, ?>> definitions        = new HashMap<>();
    private final Map<Class<?>, RegisteredActivity>          activitiesByRequest = new HashMap<>();
    private final Map<String, RegisteredActivity>            activitiesByType    = new HashMap<>();
    private final Map<WorkflowType, Map<Integer, WorkflowUpgrade>> upgrades      = new HashMap<>();

    /**
     * Instantiates the definition through its no-argument constructor and registers it. The class is checked before
     * it is instantiated.
     *
     * @throws WorkflowRegistrationException when the class breaks a rule or has no usable no-argument constructor
     */
    public WorkflowRegistry register(Class<? extends WorkflowDefinition<?, ?>> definitionClass) {
        requireNonNull(definitionClass, "No definitionClass provided");
        checkDefinitionClass(definitionClass);
        WorkflowDefinition<?, ?> definition;
        try {
            var constructor = definitionClass.getDeclaredConstructor();
            constructor.setAccessible(true);
            definition = constructor.newInstance();
        } catch (NoSuchMethodException e) {
            throw new WorkflowRegistrationException("Workflow definition " + definitionClass.getName() +
                                                    " has no no-argument constructor; register an instance instead", e);
        } catch (InvocationTargetException e) {
            throw new WorkflowRegistrationException("Workflow definition " + definitionClass.getName() + " could not be instantiated: " +
                                                    e.getCause(), e.getCause());
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new WorkflowRegistrationException("Workflow definition " + definitionClass.getName() + " could not be instantiated: " + e, e);
        }
        return register(definition);
    }

    /**
     * @throws WorkflowRegistrationException when the definition breaks a rule, or its (type name, version) is already
     *                                       registered
     */
    public synchronized WorkflowRegistry register(WorkflowDefinition<?, ?> definition) {
        requireNonNull(definition, "No definition provided");
        var definitionClass = definition.getClass();
        checkDefinitionClass(definitionClass);
        checkFieldValues(definition);
        var type = definition.type();
        if (type == null) {
            throw new WorkflowRegistrationException("Workflow definition " + definitionClass.getName() + " returned no type()");
        }
        var existing = definitions.get(type);
        if (existing != null) {
            throw new WorkflowRegistrationException("Workflow type " + type.name() + " version " + type.version() + " is already registered by " +
                                                    existing.getClass().getName() + "; " + definitionClass.getName() +
                                                    " cannot register it again. Each version is its own class with its own version number");
        }
        var sameClass = definitions.entrySet().stream().filter(e -> e.getValue().getClass() == definitionClass).map(Map.Entry::getKey).findFirst();
        if (sameClass.isPresent()) {
            throw new WorkflowRegistrationException("Workflow definition " + definitionClass.getName() + " is already registered as " + sameClass.get().name() +
                                                    " version " + sameClass.get().version() + "; it cannot also be " + type.name() + " version " + type.version() +
                                                    ". Each version is its own class, so start(Class) and the upgrade checks can tell the versions apart");
        }
        definitions.put(type, definition);
        return this;
    }

    /**
     * Registers an activity, reading its {@link WorkflowActivity @WorkflowActivity} annotation and its request type
     * from the activity's own class.
     *
     * @throws WorkflowRegistrationException when the activity breaks a rule, or its request type or activity type is
     *                                       already registered
     */
    public synchronized WorkflowRegistry registerActivity(Object activity) {
        requireNonNull(activity, "No activity provided");
        var activityClass = activity.getClass();
        var annotation = activityClass.getAnnotation(WorkflowActivity.class);
        if (annotation == null) {
            throw new WorkflowRegistrationException("Activity " + activityClass.getName() + " is not annotated @" + WorkflowActivity.class.getSimpleName());
        }
        var isSync = activity instanceof Activity<?, ?>;
        var requestType = requestTypeOf(activityClass, isSync ? Activity.class : AsyncActivity.class);
        return registerActivity(activity, activityClass, annotation, requestType);
    }

    /**
     * Registers an activity whose annotation and request type are not readable from {@code activity.getClass()},
     * typically an activity behind an AOP proxy (a CGLIB subclass or a JDK proxy) that must be invoked through the
     * proxy so its advice ({@code @Transactional} and the like) applies. The caller reads {@code annotation} and
     * {@code requestType} from the proxy's target class; the engine invokes {@code activity}, the proxy. The same
     * rules apply as for {@link #registerActivity(Object)}.
     *
     * @param activity    the object the engine invokes; must implement exactly one of {@link Activity} and
     *                    {@link AsyncActivity}
     * @param annotation  the activity's {@link WorkflowActivity @WorkflowActivity}
     * @param requestType the request type the activity handles ({@code REQ} of {@code Activity<REQ, RES>} or
     *                    {@code AsyncActivity<REQ>})
     * @throws WorkflowRegistrationException when the activity breaks a rule, or its request type or activity type is
     *                                       already registered
     */
    public synchronized WorkflowRegistry registerActivity(Object activity, WorkflowActivity annotation, Class<?> requestType) {
        requireNonNull(activity, "No activity provided");
        requireNonNull(annotation, "No @WorkflowActivity annotation provided");
        return registerActivity(activity, activity.getClass(), annotation, requestType);
    }

    private WorkflowRegistry registerActivity(Object activity, Class<?> activityClass, WorkflowActivity annotation, Class<?> requestType) {
        if (annotation.value() == null || annotation.value().isBlank()) {
            throw new WorkflowRegistrationException("Activity " + activityClass.getName() + " has a blank @WorkflowActivity value (the activity type)");
        }
        if (annotation.rollbackOnly() && !annotation.transactional()) {
            throw new WorkflowRegistrationException("Activity " + activityClass.getName() + " is rollbackOnly but not transactional");
        }
        if (annotation.maxConcurrent() < 1) {
            throw new WorkflowRegistrationException("Activity " + activityClass.getName() + " has maxConcurrent " + annotation.maxConcurrent() + "; it must be 1 or higher");
        }
        var isSync = activity instanceof Activity<?, ?>;
        var isAsync = activity instanceof AsyncActivity<?>;
        if (isSync == isAsync) {
            throw new WorkflowRegistrationException("Activity " + activityClass.getName() + (isSync ? " implements both " : " implements neither ") +
                                                    Activity.class.getSimpleName() + " nor " + AsyncActivity.class.getSimpleName() + "; it must implement exactly one");
        }
        if (requestType == null || requestType == Object.class) {
            throw new WorkflowRegistrationException("Activity " + activityClass.getName() + ": its request type cannot be resolved from " +
                                                    (isSync ? "Activity<REQ, RES>" : "AsyncActivity<REQ>") +
                                                    "; implement the interface with a concrete request type");
        }
        var byRequest = activitiesByRequest.get(requestType);
        if (byRequest != null) {
            throw new WorkflowRegistrationException("Request type " + requestType.getName() + " is already handled by activity " +
                                                    byRequest.activity().getClass().getName() + "; " + activityClass.getName() +
                                                    " cannot handle it too. One activity per request type");
        }
        var byType = activitiesByType.get(annotation.value());
        if (byType != null) {
            throw new WorkflowRegistrationException("Activity type '" + annotation.value() + "' is already registered by " +
                                                    byType.activity().getClass().getName() + "; " + activityClass.getName() + " cannot use it too");
        }
        var registered = new RegisteredActivity(annotation.value(), requestType, activity, annotation);
        activitiesByRequest.put(requestType, registered);
        activitiesByType.put(annotation.value(), registered);
        return this;
    }

    /**
     * Registers an upgrade from one version of a workflow type to a newer one (phase 7). Register both versions
     * first.
     *
     * @throws WorkflowRegistrationException when {@code from} or {@code to} is not registered, they name different
     *                                       types, {@code from} is not older than {@code to}, or an upgrade between the
     *                                       two is already registered
     */
    public synchronized WorkflowRegistry registerUpgrade(WorkflowUpgrade upgrade) {
        requireNonNull(upgrade, "No upgrade provided");
        var name = upgrade.getClass().getName();
        var from = upgrade.from();
        var to = upgrade.to();
        if (from == null || to == null || upgrade.stepIds() == null) {
            throw new WorkflowRegistrationException("Upgrade " + name + " returned no from(), to() or stepIds()");
        }
        if (!from.name().equals(to.name())) {
            throw new WorkflowRegistrationException("Upgrade " + name + " goes from type " + from.name() + " to another type " + to.name());
        }
        if (from.version() >= to.version()) {
            throw new WorkflowRegistrationException("Upgrade " + name + " goes from version " + from.version() + " to version " + to.version() +
                                                    "; it must go to a newer version");
        }
        if (!definitions.containsKey(from)) {
            throw new WorkflowRegistrationException("Upgrade " + name + " goes from " + from.name() + " version " + from.version() + ", which is not registered");
        }
        if (!definitions.containsKey(to)) {
            throw new WorkflowRegistrationException("Upgrade " + name + " goes to " + to.name() + " version " + to.version() + ", which is not registered");
        }
        var existing = upgrades.computeIfAbsent(from, k -> new HashMap<>()).putIfAbsent(to.version(), upgrade);
        if (existing != null) {
            throw new WorkflowRegistrationException("An upgrade of " + from.name() + " from version " + from.version() + " to " + to.version() +
                                                    " is already registered by " + existing.getClass().getName());
        }
        return this;
    }

    /** @return the registered upgrade from {@code from} to version {@code toVersion} of the same type */
    public synchronized Optional<WorkflowUpgrade> upgrade(WorkflowType from, int toVersion) {
        requireNonNull(from, "No from provided");
        return Optional.ofNullable(upgrades.getOrDefault(from, Map.of()).get(toVersion));
    }

    /** @return every registered upgrade */
    public synchronized List<WorkflowUpgrade> upgrades() {
        return upgrades.values().stream().flatMap(m -> m.values().stream())
                       .sorted(Comparator.comparing((WorkflowUpgrade u) -> u.from().name().toString()).thenComparingInt(u -> u.from().version())
                                         .thenComparingInt(u -> u.to().version()))
                       .toList();
    }

    public synchronized Optional<WorkflowDefinition<?, ?>> definition(WorkflowType type) {
        return Optional.ofNullable(definitions.get(requireNonNull(type, "No type provided")));
    }

    /**
     * @return the definition with the highest registered version of {@code name}
     */
    public synchronized Optional<WorkflowDefinition<?, ?>> latest(WorkflowName name) {
        requireNonNull(name, "No name provided");
        return definitions.entrySet().stream()
                          .filter(e -> e.getKey().name().equals(name))
                          .max(Comparator.comparingInt(e -> e.getKey().version()))
                          .map(Map.Entry::getValue);
    }

    public synchronized List<WorkflowType> types() {
        return definitions.keySet().stream()
                          .sorted(Comparator.comparing((WorkflowType t) -> t.name().toString()).thenComparingInt(WorkflowType::version))
                          .toList();
    }

    /**
     * @return the activity registered for exactly this request class
     */
    public synchronized Optional<RegisteredActivity> activityFor(Class<?> requestType) {
        return Optional.ofNullable(activitiesByRequest.get(requireNonNull(requestType, "No requestType provided")));
    }

    /**
     * @return every registered activity, ordered by activity type
     */
    public synchronized List<RegisteredActivity> activities() {
        return activitiesByType.values().stream().sorted(Comparator.comparing(RegisteredActivity::activityType)).toList();
    }

    public synchronized Optional<RegisteredActivity> activity(String activityType) {
        return Optional.ofNullable(activitiesByType.get(requireNonNull(activityType, "No activityType provided")));
    }

    @Override
    public Optional<String> activityTypeFor(Class<?> requestType) {
        return activityFor(requestType).map(RegisteredActivity::activityType);
    }

    // ------------------------------------------------------------------------------------------------ definition checks

    private static void checkDefinitionClass(Class<?> definitionClass) {
        if (definitionClass.isMemberClass() && !Modifier.isStatic(definitionClass.getModifiers())) {
            throw refused(definitionClass, "is a non-static inner class, which holds a reference to its outer instance; make it static or top-level");
        }
        for (Class<?> c = definitionClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (var field : c.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                var where = field.getDeclaringClass() == definitionClass ? "" : " (declared in " + field.getDeclaringClass().getName() + ")";
                if (!Modifier.isFinal(field.getModifiers())) {
                    throw refused(definitionClass, "has a non-final instance field '" + field.getName() + "'" + where + "; a definition holds only final values");
                }
                var reason = DefinitionValueTypes.checkType(field.getGenericType());
                if (reason != null) {
                    throw refused(definitionClass, "has field '" + field.getName() + "'" + where + " of type " + field.getGenericType().getTypeName() + ": " + reason);
                }
            }
        }
        for (var constructor : definitionClass.getDeclaredConstructors()) {
            var parameters = constructor.getParameters();
            var types = constructor.getGenericParameterTypes();
            // getGenericParameterTypes may omit synthetic/implicit parameters; check the generic ones when they line up
            for (int i = 0; i < parameters.length; i++) {
                var type = types.length == parameters.length ? types[i] : parameters[i].getType();
                var reason = DefinitionValueTypes.checkType(type);
                if (reason != null) {
                    throw refused(definitionClass, "has a constructor parameter '" + parameters[i].getName() + "' of type " + type.getTypeName() + ": " + reason +
                                                   ". A definition is constructed from values only, never from services");
                }
            }
        }
    }

    private static void checkFieldValues(Object definition) {
        var definitionClass = definition.getClass();
        for (Class<?> c = definitionClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (var field : c.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || !field.trySetAccessible()) {
                    continue;
                }
                Object value;
                try {
                    value = field.get(definition);
                } catch (IllegalAccessException e) {
                    continue;
                }
                var reason = DefinitionValueTypes.checkValue(value);
                if (reason != null) {
                    throw refused(definitionClass, "field '" + field.getName() + "' " + reason);
                }
            }
        }
    }

    private static WorkflowRegistrationException refused(Class<?> definitionClass, String reason) {
        return new WorkflowRegistrationException("Workflow definition " + definitionClass.getName() + " " + reason);
    }

    // ------------------------------------------------------------------------------------------------ request type resolution

    /**
     * Resolves {@code iface}'s first type argument as bound by {@code activityClass}, following superclasses and
     * superinterfaces and substituting type variables bound along the way.
     *
     * @return the request class, or null when it is not bound to a concrete type
     */
    static Class<?> requestTypeOf(Class<?> activityClass, Class<?> iface) {
        var resolved = resolve(activityClass, iface, Map.of(), new HashSet<>());
        return switch (resolved) {
            case Class<?> c -> c;
            case ParameterizedType p -> (Class<?>) p.getRawType();
            case null, default -> null;
        };
    }

    private static Type resolve(Type type, Class<?> iface, Map<TypeVariable<?>, Type> bindings, Set<Class<?>> visited) {
        Class<?> raw;
        Map<TypeVariable<?>, Type> own = new HashMap<>();
        if (type instanceof ParameterizedType p) {
            raw = (Class<?>) p.getRawType();
            var parameters = raw.getTypeParameters();
            var arguments = p.getActualTypeArguments();
            for (int i = 0; i < parameters.length; i++) {
                own.put(parameters[i], substitute(arguments[i], bindings));
            }
        } else if (type instanceof Class<?> c) {
            raw = c;
        } else {
            return null;
        }
        if (!visited.add(raw)) {
            return null;
        }
        if (raw == iface) {
            if (type instanceof ParameterizedType p) {
                return substitute(p.getActualTypeArguments()[0], bindings);
            }
            return null;
        }
        var supertypes = new ArrayList<Type>(Arrays.asList(raw.getGenericInterfaces()));
        if (raw.getGenericSuperclass() != null) {
            supertypes.add(raw.getGenericSuperclass());
        }
        for (var supertype : supertypes) {
            var result = resolve(supertype, iface, own, visited);
            if (result != null) {
                return result;
            }
        }
        return null;
    }

    private static Type substitute(Type type, Map<TypeVariable<?>, Type> bindings) {
        if (type instanceof TypeVariable<?> v) {
            return bindings.get(v);
        }
        return type;
    }
}
