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

import dk.trustworks.essentials.types.SingleValueType;

import java.lang.reflect.*;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.*;

/**
 * The allowed value types for a definition's fields and constructor parameters (enforcement layer 1): primitives and
 * their boxes, {@code String}, enums, records of allowed types, the {@code types} module's single-value types,
 * {@code Duration}, and immutable {@code List}/{@code Set}/{@code Collection}/{@code Map} of those.
 * <p>
 * Each check returns {@code null} when allowed, or the reason it is not.
 */
final class DefinitionValueTypes {
    private static final Set<Class<?>> SCALARS = Set.of(Boolean.class, Byte.class, Short.class, Integer.class, Long.class, Float.class, Double.class,
                                                        Character.class, String.class, Duration.class,
                                                        // Config-like values that cannot capture "now". Instant, LocalDate and LocalDateTime stay
                                                        // refused: a definition is built once at start-up, so such a field could hold the start-up
                                                        // time and differ between instances and restarts.
                                                        BigDecimal.class, LocalTime.class);

    private static final Set<Class<?>> COLLECTIONS = Set.of(List.class, Set.class, Collection.class, Map.class);

    private DefinitionValueTypes() {
    }

    /**
     * The declared (static) type check.
     */
    static String checkType(Type type) {
        return checkType(type, Map.of(), new HashSet<>());
    }

    private static String checkType(Type type, Map<TypeVariable<?>, Type> bindings, Set<Class<?>> visiting) {
        return switch (type) {
            case Class<?> c -> checkClass(c, visiting);
            case ParameterizedType p -> checkParameterized(p, bindings, visiting);
            case TypeVariable<?> v when bindings.containsKey(v) -> checkType(bindings.get(v), Map.of(), visiting);
            case TypeVariable<?> v -> "type variable " + v.getName() + " cannot be checked; use a concrete type";
            case WildcardType w -> "wildcard " + w + " cannot be checked; use a concrete type";
            case GenericArrayType a -> "arrays are mutable";
            default -> "type " + type + " is not an allowed value type";
        };
    }

    private static String checkClass(Class<?> c, Set<Class<?>> visiting) {
        if (c.isPrimitive() || SCALARS.contains(c) || isEnum(c) || SingleValueType.class.isAssignableFrom(c) || ZoneId.class.isAssignableFrom(c)) {
            return null;
        }
        if (c.isArray()) {
            return "arrays are mutable";
        }
        if (COLLECTIONS.contains(c)) {
            return "raw " + c.getSimpleName() + ": declare its element types";
        }
        if (c.isRecord()) {
            if (c.getTypeParameters().length > 0) {
                return "raw generic record " + c.getName() + ": declare its type arguments";
            }
            return checkRecord(c, Map.of(), visiting);
        }
        return c.getName() + " is not an allowed value type (primitives, String, enums, records of allowed types, single-value types, " +
               "Duration, immutable collections of those)";
    }

    private static String checkParameterized(ParameterizedType p, Map<TypeVariable<?>, Type> bindings, Set<Class<?>> visiting) {
        var raw = (Class<?>) p.getRawType();
        if (COLLECTIONS.contains(raw)) {
            for (var argument : p.getActualTypeArguments()) {
                var reason = checkType(argument, bindings, visiting);
                if (reason != null) {
                    return raw.getSimpleName() + " element: " + reason;
                }
            }
            return null;
        }
        if (raw.isRecord()) {
            var recordBindings = new HashMap<TypeVariable<?>, Type>();
            var parameters = raw.getTypeParameters();
            var arguments = p.getActualTypeArguments();
            for (int i = 0; i < parameters.length; i++) {
                var argument = arguments[i] instanceof TypeVariable<?> v && bindings.containsKey(v) ? bindings.get(v) : arguments[i];
                recordBindings.put(parameters[i], argument);
            }
            return checkRecord(raw, recordBindings, visiting);
        }
        if (SingleValueType.class.isAssignableFrom(raw)) {
            return null;
        }
        return checkClass(raw, visiting);
    }

    private static String checkRecord(Class<?> record, Map<TypeVariable<?>, Type> bindings, Set<Class<?>> visiting) {
        if (!visiting.add(record)) {
            return null;
        }
        try {
            for (var component : record.getRecordComponents()) {
                var reason = checkType(component.getGenericType(), bindings, visiting);
                if (reason != null) {
                    return "record " + record.getSimpleName() + "." + component.getName() + ": " + reason;
                }
            }
            return null;
        } finally {
            visiting.remove(record);
        }
    }

    private static boolean isEnum(Class<?> c) {
        return c.isEnum() || (c.getSuperclass() != null && c.getSuperclass().isEnum());
    }

    /**
     * The runtime check of a field's value: every collection in it, at any depth inside records and collections, must
     * be unmodifiable ({@code List.of}, {@code List.copyOf}, {@code Collections.unmodifiable*} and the like). A
     * {@code List<String>} field holding an {@code ArrayList} is refused.
     */
    static String checkValue(Object value) {
        return checkValue(value, Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private static String checkValue(Object value, Set<Object> visiting) {
        if (value == null || !visiting.add(value)) {
            return null;
        }
        if (value instanceof Collection<?> collection) {
            if (!isUnmodifiable(collection.getClass())) {
                return "holds a modifiable " + collection.getClass().getName() + "; use List.of/Set.of/copyOf";
            }
            for (var element : collection) {
                var reason = checkValue(element, visiting);
                if (reason != null) {
                    return reason;
                }
            }
            return null;
        }
        if (value instanceof Map<?, ?> map) {
            if (!isUnmodifiable(map.getClass())) {
                return "holds a modifiable " + map.getClass().getName() + "; use Map.of/Map.copyOf";
            }
            for (var entry : map.entrySet()) {
                var reason = checkValue(entry.getKey(), visiting);
                if (reason == null) {
                    reason = checkValue(entry.getValue(), visiting);
                }
                if (reason != null) {
                    return reason;
                }
            }
            return null;
        }
        if (value instanceof Record record) {
            for (var component : record.getClass().getRecordComponents()) {
                try {
                    var accessor = component.getAccessor();
                    if (!accessor.trySetAccessible()) {
                        continue;
                    }
                    var reason = checkValue(accessor.invoke(record), visiting);
                    if (reason != null) {
                        return record.getClass().getSimpleName() + "." + component.getName() + " " + reason;
                    }
                } catch (ReflectiveOperationException e) {
                    return "record component " + component.getName() + " could not be read: " + e.getMessage();
                }
            }
        }
        return null;
    }

    private static boolean isUnmodifiable(Class<?> c) {
        var name = c.getName();
        return name.startsWith("java.util.ImmutableCollections$") ||
               name.startsWith("java.util.Collections$Unmodifiable") ||
               name.startsWith("java.util.Collections$Empty") ||
               name.startsWith("java.util.Collections$Singleton");
    }
}
