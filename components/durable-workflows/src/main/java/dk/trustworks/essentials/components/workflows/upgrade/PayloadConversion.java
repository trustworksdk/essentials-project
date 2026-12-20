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

package dk.trustworks.essentials.components.workflows.upgrade;

import dk.trustworks.essentials.components.workflows.StepId;
import dk.trustworks.essentials.components.workflows.upgrade.ConvertedPayload.Field;

import java.util.*;
import java.util.function.Function;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * How an upgrade converts the values an instance's history holds into the types the newer version expects (design
 * *Versioning* point 3b, decisions G142-G144): the workflow input, activity requests and results, and signals.
 * <p>
 * The conversion runs once, inside the upgrade transition, on the history read through the upgrade's
 * {@link StepIdMap}, so a step is named by its id in the <b>newer</b> version. Every value it changes is recorded in
 * {@code WorkflowUpgraded} and the history is read through the recorded values from then on; the conversion is never
 * run again, so editing it later does not change how an upgraded history reads.
 * <p>
 * A conversion must be pure: no I/O, the same output for the same input. Data the older version never held is
 * fetched by a step of the newer version, not here (G145). A conversion that throws or returns {@code null} refuses the
 * upgrade, and nothing is appended.
 * <p>
 * Which conversion applies to a value: one registered for the value's step (requests and results only) before one
 * registered for any step; within each, one for the value's exact class before the first registered one whose type the
 * value is an instance of. A value no conversion applies to is kept as it is.
 *
 * <pre>{@code
 * PayloadConversion.builder()
 *     .input(PlaceOrderV1.class, v1 -> new PlaceOrder(v1.orderId(), v1.lines(), Currency.DKK))
 *     .result("reserve", ReservationV1.class, v1 -> new Reservation(v1.reservationId(), v1.lines(), null))
 *     .signal(AddressChangedV1.class, v1 -> new AddressChanged(v1.address(), null))
 *     .build();
 * }</pre>
 */
public final class PayloadConversion {
    private static final PayloadConversion NONE = new PayloadConversion(List.of());

    private final List<Rule> rules;

    private PayloadConversion(List<Rule> rules) {
        this.rules = List.copyOf(rules);
    }

    /** @return a conversion that changes nothing */
    public static PayloadConversion none() {
        return NONE;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** @return true when no conversion is registered */
    public boolean isNone() {
        return rules.isEmpty();
    }

    /**
     * @param field which payload {@code value} is
     * @param step  the step it belongs to, by its id in the newer version; {@code null} for an input or a signal
     * @param value the stored value; {@code null} is never converted
     * @return the conversion that applies to {@code value}; empty when none does
     */
    public Optional<Function<Object, ?>> conversionFor(Field field, StepId step, Object value) {
        requireNonNull(field, "No field provided");
        if (value == null || rules.isEmpty()) {
            return Optional.empty();
        }
        var type = value.getClass();
        return find(field, step, type, true).or(() -> find(field, step, type, false))
                                            .or(() -> find(field, null, type, true))
                                            .or(() -> find(field, null, type, false));
    }

    private Optional<Function<Object, ?>> find(Field field, StepId step, Class<?> type, boolean exact) {
        return rules.stream()
                    .filter(r -> r.field == field && Objects.equals(r.step, step))
                    .filter(r -> exact ? r.type == type : r.type.isAssignableFrom(type))
                    .<Function<Object, ?>>map(r -> r.convert)
                    .findFirst();
    }

    /**
     * @return one human-readable line per registered conversion, in registration order, e.g.
     *         {@code "result of step reserve: com.acme.ReservationV1"}; empty when {@link #isNone()}
     */
    public List<String> describe() {
        return rules.stream().map(Rule::describe).toList();
    }

    @Override
    public String toString() {
        return "PayloadConversion" + rules.stream().map(Rule::toString).toList();
    }

    private record Rule(Field field, StepId step, Class<?> type, Function<Object, ?> convert) {
        @Override
        public String toString() {
            return field + (step == null ? "" : "[" + step + "]") + ":" + type.getName();
        }

        String describe() {
            var what = switch (field) {
                case INPUT -> "input";
                case SIGNAL -> "signal";
                case REQUEST -> step == null ? "request of every step" : "request of step " + step;
                case RESULT -> step == null ? "result of every step" : "result of step " + step;
            };
            return what + ": " + type.getName();
        }
    }

    public static final class Builder {
        private final List<Rule> rules = new ArrayList<>();

        /** Converts the workflow's input when it is a {@code type} */
        public <T> Builder input(Class<T> type, Function<? super T, ?> convert) {
            return add(Field.INPUT, null, type, convert);
        }

        /** Converts a signal when it is a {@code type} */
        public <T> Builder signal(Class<T> type, Function<? super T, ?> convert) {
            return add(Field.SIGNAL, null, type, convert);
        }

        /** Converts every activity request that is a {@code type} */
        public <T> Builder request(Class<T> type, Function<? super T, ?> convert) {
            return add(Field.REQUEST, null, type, convert);
        }

        /** Converts the request of step {@code step} (its id in the newer version) when it is a {@code type} */
        public <T> Builder request(String step, Class<T> type, Function<? super T, ?> convert) {
            return add(Field.REQUEST, StepId.of(requireNonNull(step, "No step provided")), type, convert);
        }

        /** Converts every activity result that is a {@code type} */
        public <T> Builder result(Class<T> type, Function<? super T, ?> convert) {
            return add(Field.RESULT, null, type, convert);
        }

        /** Converts the result of step {@code step} (its id in the newer version) when it is a {@code type} */
        public <T> Builder result(String step, Class<T> type, Function<? super T, ?> convert) {
            return add(Field.RESULT, StepId.of(requireNonNull(step, "No step provided")), type, convert);
        }

        @SuppressWarnings("unchecked")
        private <T> Builder add(Field field, StepId step, Class<T> type, Function<? super T, ?> convert) {
            requireNonNull(type, "No type provided");
            requireNonNull(convert, "No conversion provided");
            if (rules.stream().anyMatch(r -> r.field == field && Objects.equals(r.step, step) && r.type == type)) {
                throw new IllegalArgumentException("A conversion of " + field + (step == null ? "" : " of step '" + step + "'") + " for " +
                                                   type.getName() + " is already registered");
            }
            rules.add(new Rule(field, step, type, (Function<Object, ?>) convert));
            return this;
        }

        public PayloadConversion build() {
            return rules.isEmpty() ? NONE : new PayloadConversion(rules);
        }
    }
}
