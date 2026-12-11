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

package dk.trustworks.essentials.components.foundation.test.architecture;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.*;
import com.tngtech.archunit.lang.*;

import java.util.*;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

/**
 * Enforcement layer 2 of durable workflows: a workflow definition is pure, so it must not reach a clock, randomness,
 * threads, I/O, Essentials persistence or Spring's context. Classes implementing
 * {@code dk.trustworks.essentials.components.workflows.WorkflowDefinition} (which includes every
 * {@code dsl.StepWorkflow}), their nested and anonymous classes and their lambdas (compiled into the class) are
 * checked. Matched by class name, so this module does not depend on {@code durable-workflows}.
 * <p>
 * Use it in the application's tests:
 * <pre>{@code
 * @AnalyzeClasses(packages = "com.example")
 * class WorkflowRulesTest {
 *     @ArchTest
 *     static final ArchRule definitions_are_deterministic = DurableWorkflowRules.definitionsAreDeterministic();
 * }
 * }</pre>
 * ArchUnit sees the definition's own bytecode only, one level deep: a call through a helper class outside the
 * definition is not seen unless the helper is checked too. The double run (layer 3) catches what this misses, where a
 * test exercises it. Calls on the {@code Random} that {@code StepContext.random()} returns are allowed; creating one
 * is not.
 */
public final class DurableWorkflowRules {
    public static final String WORKFLOW_DEFINITION = "dk.trustworks.essentials.components.workflows.WorkflowDefinition";
    public static final String STEP_WORKFLOW       = "dk.trustworks.essentials.components.workflows.dsl.StepWorkflow";

    private static final Set<String> TIME_TYPES = Set.of("java.time.Instant", "java.time.LocalDate", "java.time.LocalDateTime",
                                                         "java.time.LocalTime", "java.time.ZonedDateTime", "java.time.OffsetDateTime",
                                                         "java.time.OffsetTime", "java.time.Year", "java.time.YearMonth",
                                                         "java.time.MonthDay", "java.time.chrono.HijrahDate", "java.time.chrono.JapaneseDate",
                                                         "java.time.chrono.MinguoDate", "java.time.chrono.ThaiBuddhistDate");

    private static final Set<String> CONCURRENCY_TYPES = Set.of("java.lang.Thread", "java.lang.Thread$Builder", "java.lang.ThreadGroup",
                                                                "java.util.concurrent.Executor", "java.util.concurrent.Executors",
                                                                "java.util.concurrent.ExecutorService", "java.util.concurrent.ScheduledExecutorService",
                                                                "java.util.concurrent.CompletableFuture", "java.util.concurrent.CompletionStage",
                                                                "java.util.concurrent.Future", "java.util.concurrent.ForkJoinPool",
                                                                "java.util.concurrent.ForkJoinTask", "java.util.Timer");

    private static final Set<String> PERSISTENCE_TYPES = Set.of("dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.EventStore",
                                                                "dk.trustworks.essentials.components.eventlog.processor.EventLogEventStore",
                                                                "dk.trustworks.essentials.components.foundation.messaging.queue.DurableQueues",
                                                                "dk.trustworks.essentials.components.foundation.transaction.UnitOfWorkFactory",
                                                                "dk.trustworks.essentials.components.foundation.transaction.UnitOfWork",
                                                                "dk.trustworks.essentials.reactive.command.CommandBus",
                                                                "org.springframework.context.ApplicationContext",
                                                                "org.springframework.beans.factory.BeanFactory");

    private DurableWorkflowRules() {
    }

    /**
     * @return the rule: workflow definitions, and the classes nested in them, access no clock, randomness, concurrency,
     * I/O, Essentials persistence or Spring context
     */
    public static ArchRule definitionsAreDeterministic() {
        return classes().that(areWorkflowDefinitionsOrNestedInOne())
                        .should(new ArchCondition<>("access no clock, randomness, concurrency, I/O, persistence or Spring context") {
                            @Override
                            public void check(JavaClass javaClass, ConditionEvents events) {
                                for (var access : javaClass.getAccessesFromSelf()) {
                                    var reason = bannedReason(access);
                                    if (reason != null) {
                                        events.add(SimpleConditionEvent.violated(access, access.getDescription() + ": " + reason));
                                    }
                                }
                            }
                        })
                        .allowEmptyShould(true)
                        .because("a workflow definition is replayed on every transition and must decide the same effects every time; " +
                                 "read time with ctx.now() or the 'at' parameter, randomness with ctx.random()/ctx.uuid(), " +
                                 "and do everything else in an activity");
    }

    /**
     * @return true for a class implementing {@code WorkflowDefinition}, or one nested (at any depth) in such a class
     */
    public static DescribedPredicate<JavaClass> areWorkflowDefinitionsOrNestedInOne() {
        return new DescribedPredicate<>("are workflow definitions or nested in one") {
            @Override
            public boolean test(JavaClass javaClass) {
                for (Optional<JavaClass> current = Optional.of(javaClass); current.isPresent(); current = current.get().getEnclosingClass()) {
                    if (current.get().isAssignableTo(WORKFLOW_DEFINITION)) {
                        return true;
                    }
                }
                return false;
            }
        };
    }

    /**
     * @return why the access is banned in a workflow definition, or null when it is allowed
     */
    static String bannedReason(JavaAccess<?> access) {
        var owner  = access.getTargetOwner();
        var type   = owner.getName();
        var member = access.getName();
        boolean constructor = access instanceof JavaConstructorCall || access instanceof JavaConstructorReference;

        // Clocks and time sources
        if (TIME_TYPES.contains(type) && member.equals("now")) {
            return "reads the clock; use ctx.now() or the transition's 'at'";
        }
        if (isOrExtends(owner, "java.time.Clock") || isOrExtends(owner, "java.time.InstantSource")) {
            return "uses a clock; use ctx.now() or the transition's 'at'";
        }
        if (type.equals("java.lang.System") && (member.equals("currentTimeMillis") || member.equals("nanoTime"))) {
            return "reads the clock; use ctx.now() or the transition's 'at'";
        }
        // Randomness
        if (constructor && (isOrExtends(owner, "java.util.Random") || type.equals("java.util.SplittableRandom"))) {
            return "creates a random number generator; use ctx.random()";
        }
        if (type.equals("java.util.UUID") && member.equals("randomUUID")) {
            return "creates a random UUID; use ctx.uuid()";
        }
        if (type.equals("java.util.concurrent.ThreadLocalRandom") || type.equals("java.security.SecureRandom")) {
            return "uses randomness; use ctx.random()";
        }
        if ((type.equals("java.lang.Math") || type.equals("java.lang.StrictMath")) && member.equals("random")) {
            return "uses randomness; use ctx.random()";
        }
        if (type.equals("java.util.random.RandomGenerator") && (member.equals("getDefault") || member.equals("of"))) {
            return "creates a random number generator; use ctx.random()";
        }
        // Concurrency
        if (CONCURRENCY_TYPES.contains(type) || isOrExtends(owner, "java.lang.Thread")) {
            return "uses threads or executors; a workflow runs one transition at a time, use async/all/any for parallel steps";
        }
        // I/O
        if (type.startsWith("java.io.") || type.startsWith("java.nio.file.") || type.startsWith("java.nio.channels.")
                || (type.startsWith("java.net.") && !type.equals("java.net.URI"))
                || type.startsWith("java.sql.") || type.startsWith("javax.sql.") || type.startsWith("org.jdbi.")) {
            return "does I/O; do it in an activity";
        }
        if (type.equals("java.lang.System") && (member.equals("out") || member.equals("err") || member.equals("in") || member.equals("getenv"))) {
            return "does I/O or reads the environment; do it in an activity";
        }
        // Essentials persistence and Spring
        for (var persistence : PERSISTENCE_TYPES) {
            if (isOrExtends(owner, persistence)) {
                return "uses " + persistence.substring(persistence.lastIndexOf('.') + 1) + "; side effects belong in an activity";
            }
        }
        if (owner.getSimpleName().endsWith("Repository") && (type.startsWith("dk.trustworks.essentials.") || type.startsWith("org.springframework."))) {
            return "uses a repository; side effects belong in an activity";
        }
        return null;
    }

    private static boolean isOrExtends(JavaClass owner, String typeName) {
        return owner.getName().equals(typeName) || owner.isAssignableTo(typeName);
    }
}
