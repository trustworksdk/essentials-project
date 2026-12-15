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
package dk.trustworks.essentials.components.eventlog.processor;

import dk.trustworks.essentials.components.foundation.causation.CausationContext;
import dk.trustworks.essentials.components.eventlog.*;
import dk.trustworks.essentials.components.foundation.Lifecycle;
import dk.trustworks.essentials.components.foundation.messaging.MessageHandler;
import org.slf4j.*;

import java.sql.SQLException;
import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.*;

/**
 * Side effects (notifications, commands, forwarding to a queue) run by {@link MessageHandler} methods: a thin shell
 * over one {@link EventReactor} per aggregate type - {@code FRESH}, exclusive, periodic, at least
 * once - so every engine rule is the reactor's. Porting an old {@code EventProcessor} is a superclass swap.
 * <pre>{@code
 * public class OrderNotifier extends EventLogReactor {
 *     public OrderNotifier(EventLogProcessorDependencies dependencies, Mailer mailer) {
 *         super("order-notifier", List.of("Orders"), dependencies);
 *         this.mailer = mailer;
 *     }
 *
 *     @MessageHandler
 *     void on(OrderPlaced placed, DeliveredEvent event) {
 *         mailer.orderConfirmation(placed.orderId(), event.eventId());
 *     }
 * }
 * }</pre>
 * <ul>
 *     <li>A handler takes the payload, optionally a {@link DeliveredEvent} second parameter; the most specific payload type
 *     wins. A payload with no handler counts as handled; when every handled payload type is final, the subscription
 *     selects only those event types in SQL ({@link #eventTypeFilter()}).</li>
 *     <li>No transaction surrounds a handler, and an event may be delivered more than once (after a retry or a crash):
 *     make the side effect idempotent.</li>
 *     <li>A handler's exception is the engine's: retried, the page shrunk, the event parked ({@link ParkEventException}
 *     parks at once). Nothing is caught here.</li>
 *     <li>The {@code MessageHandlerInterceptor}s of the {@link EventLogProcessorDependencies} run around each handler call,
 *     as on the old processors; the handler's exception still reaches the engine unchanged.</li>
 *     <li>{@link MessageHandler#unitOfWork()} as on the old {@code EventProcessor}: with a {@code UnitOfWorkFactory} in the
 *     {@link EventLogProcessorDependencies} (the starter's), a {@code REQUIRED} handler (the default) runs in a unit of work
 *     of its own, a {@code NONE} handler - one that calls an external system - in none. Without a factory none does.</li>
 *     <li>Not carried over from the old processors: the built-in permanent-error list, inbox redelivery, Reactor and the {@code FencedLock}.</li>
 *     <li>An aggregate type not yet registered with the {@link EventLog} is registered (default tables) at {@link #start()}.</li>
 * </ul>
 * Started and stopped as a foundation {@link Lifecycle} - by the Spring Boot starter's lifecycle manager, or by hand.
 */
public abstract class EventLogReactor implements Lifecycle {
    private static final Logger log = LoggerFactory.getLogger(EventLogReactor.class);

    private final String                        name;
    private final List<String>                  aggregateTypes;
    private final EventLogProcessorDependencies dependencies;
    private final MessageHandlerDispatch        dispatch;
    private ProcessorSeams                      seams = ProcessorSeams.NONE;
    private final LifecycleGate                 gate = new LifecycleGate();
    private volatile List<EventReactor>         reactors;
    private volatile boolean                    started;

    /**
     * @param name           the processor (subscriber) name, the same for each aggregate type's subscription
     * @param aggregateTypes the aggregate types to follow: one subscription each, with the same handlers, started and stopped together
     * @param dependencies   the event log and serializer (its page transactions are not used)
     */
    protected EventLogReactor(String name, List<String> aggregateTypes, EventLogProcessorDependencies dependencies) {
        this.name = requireNonBlank(name, "No name provided");
        this.aggregateTypes = List.copyOf(requireNonEmpty(aggregateTypes, "No aggregateTypes provided"));
        this.dependencies = requireNonNull(dependencies, "No dependencies provided");
        this.dispatch = new MessageHandlerDispatch(this, dependencies.messageHandlerInterceptors(), dependencies.unitOfWorkFactory());
    }

    /** {@link ConsistencyMode#FRESH} unless overridden */
    protected ConsistencyMode consistency() {
        return ConsistencyMode.FRESH;
    }

    /**
     * Where each aggregate type's subscription starts reading when it has no progress row yet: {@link StartFrom#beginning()}
     * (every event already in the log) unless overridden. Return {@link StartFrom#head()} for a processor that must not
     * handle the events appended before its first start - the counterpart of the classic {@code EventProcessor}'s
     * {@code isStartSubscriptionFromLatestEvent()} - or {@link StartFrom#globalOrder(long)} for a fixed position.
     * <p>
     * Applies only when the progress row is created, at the first start against this database: once the subscription has
     * a progress row its position wins, so changing the value later moves nothing. Read once, at the first
     * {@link #start()}.
     */
    protected StartFrom startFrom() {
        return StartFrom.beginning();
    }

    /** Empty: the engine's defaults ({@link ErrorSettings#defaults(EventLogSettings)}) */
    protected Optional<ErrorSettings> errorSettings() {
        return Optional.empty();
    }

    /** Empty: every tenant */
    protected Optional<String> tenant() {
        return Optional.empty();
    }

    /**
     * The event types this processor subscribes to. The engine selects only events of these types in SQL; an event of any
     * other type advances the subscription's position without being read, deserialized or delivered.
     * <p>
     * By default derived once, when the subscriptions are built, from the payload parameter types of the
     * {@link MessageHandler} methods: when every one is a final class (a record, an enum, a final class) the filter holds
     * exactly their event type names ({@code FQCN:} + class name); when any is an interface, an abstract or other
     * non-final class, {@code Object} or a JDK type such as {@code String}, it is {@link EventTypeFilter#all()}, because a
     * handler for such a type also receives events of other classes. The choice and its reason are logged at INFO.
     * <p>
     * Override it to widen the filter, for example return {@link EventTypeFilter#all()} when the event serializer maps
     * stored event type names to classes other than the named ones, or to add names. Changing the filter of an existing
     * subscription keeps its position: events behind it are not delivered again.
     *
     * @return the filter; never {@code null}
     */
    protected EventTypeFilter eventTypeFilter() {
        return HandledEventTypes.derive(name, getClass());
    }

    /**
     * Register any unregistered aggregate type, then subscribe once per aggregate type. Idempotent. Start, stop and
     * {@code seams} run one at a time through a {@link LifecycleGate}, with no monitor held while a stop joins the
     * delivery threads, so a handler that reads this processor ({@link #reactors()}, {@link #isStarted()}) never waits behind a stop joining its own thread
     */
    @Override
    public void start() {
        try (var ignored = gate.enter()) {
            if (started) {
                return;
            }
            startAll();
            started = true;
        }
        log.info("[{}] Started on aggregate types {}", name, aggregateTypes);
    }

    private void startAll() {
        try {
            if (reactors == null) {
                reactors = build();
            }
            for (var aggregateType : aggregateTypes) {
                dependencies.eventLog().registerAggregateType(aggregateType);
            }
            for (var reactor : reactors) {
                reactor.start();
            }
        } catch (SQLException | RuntimeException e) {
            stopAll();
            throw new IllegalStateException("Failed to start " + this, e);
        }
    }

    @Override
    public void stop() {
        try (var ignored = gate.enter()) {
            if (!started) {
                return;
            }
            stopAll();
            started = false;
        }
        log.info("[{}] Stopped", name);
    }

    @Override
    public boolean isStarted() {
        return started;
    }

    public String name() {
        return name;
    }

    public List<String> aggregateTypes() {
        return aggregateTypes;
    }

    /** @return one reactor per aggregate type, in {@link #aggregateTypes()} order (for keys, handles, reset); empty before the first start */
    public List<EventReactor> reactors() {
        return reactors == null ? List.of() : reactors;
    }

    /** Test-only: mutants and subscribe path, before the first {@link #start()} */
    void seams(ProcessorSeams seams) {
        try (var ignored = gate.enter()) {
            requireTrue(reactors == null, "Seams must be set before the first start");
            this.seams = requireNonNull(seams, "No seams provided");
        }
    }

    private List<EventReactor> build() {
        var built      = new ArrayList<EventReactor>(aggregateTypes.size());
        var eventTypes = requireNonNull(eventTypeFilter(), "eventTypeFilter() returned null");
        for (var aggregateType : aggregateTypes) {
            var builder = EventReactor.builder(name, aggregateType)
                                        .on(Object.class, this::handle)
                                        .eventTypes(eventTypes)
                                        .consistency(consistency())
                                        .startFrom(startFrom())
                                        .seams(seams);
            errorSettings().ifPresent(builder::errors);
            tenant().ifPresent(builder::tenant);
            built.add(builder.build(dependencies.eventLog(), dependencies.deserializerFor(aggregateType)));
        }
        return List.copyOf(built);
    }

    private void handle(DeliveredEvent event) {
        try {
            // What a handler appends or sends records this event as its cause, as the inbox and partitioned processors do
            CausationContext.where(event.eventId()).run(() -> dispatch.dispatch(event));
        } catch (Exception e) {
            // A handler's checked exception arrives here too (thrown sneakily); precise rethrow keeps it unchanged
            if (!seams.has(ProcessorMutant.ANNOTATED_DISPATCH_SWALLOWS_FAILURE)) {
                throw e;
            }
            log.warn("[{}] MUTANT ANNOTATED_DISPATCH_SWALLOWS_FAILURE: failure of {} swallowed", name, event.globalOrder(), e);
        }
    }

    private void stopAll() {
        if (reactors == null) {
            return;
        }
        for (var reactor : reactors) {
            try {
                reactor.stop();
            } catch (RuntimeException e) {
                log.warn("[{}] Failed to stop {}", name, reactor, e);
            }
        }
    }

    @Override
    public String toString() {
        return getClass().getSimpleName() + "[" + name + " on " + aggregateTypes + "]";
    }
}
