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

package dk.trustworks.essentials.examples.trading.orders.external_systems.exchange;

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.Fact.*;
import dk.trustworks.essentials.examples.trading.orders.events.*;
import dk.trustworks.essentials.examples.trading.orders.types.*;

import java.time.*;
import java.util.*;

import static dk.trustworks.essentials.components.workflows.Effects.*;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * One real order's life at the exchange and on its account, as a durable workflow: submit it, cancel it at the exchange
 * when asked, book every fill and release what is left of the hold or reservation once the order has closed. Started
 * by {@link OrderExecutionFeed} for every placed order when {@code trading-demo.orders.execution=workflow} (profiles
 * {@code event-log,workflows}); it then replaces {@link ExchangeOrderRouter} and {@code apply_order_to_account}.
 * <p>
 * The {@code Order} aggregate stays the record of what happened: every exchange report still goes through the
 * {@code Orders:ExchangeReports} inbox, and the workflow learns the order's outcome from the order's own events, which
 * the feed hands it as signals ({@link OrderFilled}, {@link OrderClosed}, {@link OrderCancelRequested},
 * {@link OrderExpiryRequested}), in the order they were persisted. The hold or reservation is placed by
 * {@code place_order} in the order's own unit of work (design Q-1), so there is no reserve step.
 * <ul>
 *     <li>{@value #SUBMIT}: an unreachable exchange is retried on the input's {@link ExecuteOrder#submitBudget() budget
 *     for the order's type}; when it gives up, step {@value #REJECT} rejects the order
 *     {@value ExchangeOrderRouter#EXCHANGE_UNAVAILABLE}. Any other failure fails the workflow. A {@code MARKET} order
 *     gets a short budget (seconds, as {@link ExchangeOrderRouter}'s), a {@code LIMIT} order a long one (minutes): a
 *     limit order caps its own price, so submitting it late is harmless, but a market order submitted late fills at a
 *     price the customer never saw. Rejecting it lets the customer decide again at the current price, as the router's
 *     short budget did. A retried {@code LIMIT} order that reaches the exchange after its session closed is rejected
 *     {@code MARKET_CLOSED} by the exchange, like any order placed then; the workflow does not hold it for the next
 *     session.</li>
 *     <li>{@value #CANCEL}, at most once: on the customer's cancel, the brokerage's expiry, a cancel of the instance
 *     from the admin console, or the {@value #SAFETY_NET} timer of a {@code DAY} order. Never before the submission
 *     has finished, never once the order has closed. The order is cancelled when the exchange says so. A cancel that
 *     runs out of retries is given up, not failed: the order's close still releases its hold.</li>
 *     <li>{@value #BOOK_PREFIX}{@code <executionId>} per fill, also a fill that arrives after the order closed.</li>
 *     <li>{@value #RELEASE}, once the order has closed and none of its bookings is still open: a release never
 *     overtakes a booking. The workflow completes when nothing is left open. A booking or the release that runs out of
 *     retries fails the workflow ({@code FAILED}): nothing is released behind a booking that did not happen.</li>
 * </ul>
 * Pure: no services, no clock, no configuration. The timings it needs come in its input, built by the feed.
 */
public class OrderExecution implements WorkflowDefinition<OrderExecution.ExecuteOrder, OrderExecution.State> {
    public static final WorkflowName NAME = WorkflowName.of("OrderExecution");

    public static final String SUBMIT      = "submit";
    public static final String REJECT      = "reject-unreachable";
    public static final String CANCEL      = "cancel";
    public static final String BOOK_PREFIX = "book#";
    public static final String RELEASE     = "release";
    public static final String SAFETY_NET  = "day-safety-net";

    static final String EXCHANGE_UNAVAILABLE_EXCEPTION = ExchangeUnavailableException.class.getName();

    /**
     * @param submission     the order as the exchange is told about it
     * @param safetyNetAfter for a {@code DAY} order, how long after the start the workflow cancels it at the exchange
     *                       should it still be open (the exchange expires its own {@code DAY} orders; this only catches
     *                       one it never reported)
     * @param limitSubmit    how long a {@code LIMIT} order is resubmitted to an unreachable exchange
     * @param marketSubmit   how long a {@code MARKET} order is resubmitted to an unreachable exchange: short, see the
     *                       class documentation
     */
    public record ExecuteOrder(OrderSubmission submission, Duration safetyNetAfter, SubmitBudget limitSubmit, SubmitBudget marketSubmit) {
        public ExecuteOrder {
            requireNonNull(submission, "No submission provided");
            requireNonNull(safetyNetAfter, "No safetyNetAfter provided");
            requireNonNull(limitSubmit, "No limitSubmit provided");
            requireNonNull(marketSubmit, "No marketSubmit provided");
        }

        public OrderId orderId() {
            return submission.orderId();
        }

        /** @return the submit budget for this order's type */
        public SubmitBudget submitBudget() {
            return submission.type() == OrderType.MARKET ? marketSubmit : limitSubmit;
        }
    }

    /**
     * How long step {@value #SUBMIT} keeps resubmitting to an unreachable exchange: the wait doubles from
     * {@code initialBackoff} up to {@code maxBackoff}, and after {@code attempts} submissions in total the order is
     * rejected.
     *
     * @param initialBackoff the wait before the first resubmission
     * @param maxBackoff     the longest wait between two submissions
     * @param attempts       submissions in total, the first included
     */
    public record SubmitBudget(Duration initialBackoff, Duration maxBackoff, int attempts) {
        public SubmitBudget {
            requireNonNull(initialBackoff, "No initialBackoff provided");
            requireNonNull(maxBackoff, "No maxBackoff provided");
        }

        RetrySchedule retrySchedule() {
            return new RetrySchedule(initialBackoff, 2.0, maxBackoff, attempts, Set.of());
        }
    }

    /** Step {@value #SUBMIT}'s request */
    public record SubmitOrder(OrderSubmission submission) {}

    /** Step {@value #REJECT}'s request: the submission gave up */
    public record RejectUnreachable(OrderId orderId) {}

    /** Step {@value #CANCEL}'s request */
    public record CancelAtExchange(OrderId orderId) {}

    /** A {@value #BOOK_PREFIX} step's request */
    public record BookFill(OrderFilled fill) {}

    /** Step {@value #RELEASE}'s request */
    public record ReleaseRemainder(OrderClosed closed) {}

    /** Every step's result */
    public record Done() {}

    /** The workflow's result */
    public record Executed(OrderStatus finalStatus, long filledQuantity, int bookings) {}

    /**
     * What the workflow knows. Evolve does the bookkeeping and marks what the fact just made due ({@code cancelDue},
     * {@code releaseDue}, {@code bookDue}); decide turns those marks into effects, so the two never disagree.
     *
     * @param submitOpen      the submission (or its rejection) has not finished yet
     * @param cancelWanted    a cancel was asked for
     * @param cancelScheduled step {@value #CANCEL} was scheduled
     * @param openBookings    executions whose booking has not finished
     * @param booked          executions booked
     * @param closed          the order's {@link OrderClosed}, once it arrived
     * @param releaseOpen     step {@value #RELEASE} was scheduled and has not finished
     * @param released        step {@value #RELEASE} finished
     * @param safetyNetOpen   the {@value #SAFETY_NET} timer is pending
     * @param cancelDue       the last fact made step {@value #CANCEL} due
     * @param releaseDue      the last fact made step {@value #RELEASE} due
     * @param bookDue         the fill whose booking the last fact made due, or null
     */
    public record State(ExecuteOrder order, boolean submitOpen, boolean cancelWanted, boolean cancelScheduled,
                        Set<String> openBookings, Set<String> booked, OrderClosed closed, boolean releaseOpen,
                        boolean released, boolean safetyNetOpen, boolean cancelDue, boolean releaseDue, OrderFilled bookDue) {
        boolean knows(String executionId) {
            return openBookings.contains(executionId) || booked.contains(executionId);
        }

        boolean isClosed() {
            return closed != null;
        }

        boolean done() {
            return released && !releaseOpen && !submitOpen && openBookings.isEmpty();
        }
    }

    /** A mutable copy of {@link State} for one evolve */
    private static final class Next {
        final ExecuteOrder order;
        boolean     submitOpen, cancelWanted, cancelScheduled, releaseOpen, released, safetyNetOpen, cancelDue, releaseDue;
        Set<String> openBookings, booked;
        OrderClosed closed;
        OrderFilled bookDue;

        Next(State s) {
            order = s.order();
            submitOpen = s.submitOpen();
            cancelWanted = s.cancelWanted();
            cancelScheduled = s.cancelScheduled();
            openBookings = new TreeSet<>(s.openBookings());
            booked = new TreeSet<>(s.booked());
            closed = s.closed();
            releaseOpen = s.releaseOpen();
            released = s.released();
            safetyNetOpen = s.safetyNetOpen();
        }

        /** Cancel at the exchange once it was asked for, the submission has finished and the order is still open */
        Next cancelIfDue() {
            if (cancelWanted && !cancelScheduled && !submitOpen && closed == null) {
                cancelScheduled = true;
                cancelDue = true;
            }
            return this;
        }

        /** Release once the order has closed and none of its bookings is open: never ahead of a booking */
        Next releaseIfDue() {
            if (closed != null && openBookings.isEmpty() && !releaseOpen && !released) {
                releaseOpen = true;
                releaseDue = true;
            }
            return this;
        }

        State state() {
            return new State(order, submitOpen, cancelWanted, cancelScheduled, Set.copyOf(openBookings), Set.copyOf(booked), closed, releaseOpen,
                             released, safetyNetOpen, cancelDue, releaseDue, bookDue);
        }
    }

    @Override
    public WorkflowType type() {
        return new WorkflowType(NAME, 1);
    }

    @Override
    public State initialState(ExecuteOrder order) {
        return new State(order, true, false, false, Set.of(), Set.of(), null, false, false, false, false, false, null);
    }

    @Override
    public Set<Class<?>> signalTypes() {
        return Set.of(OrderFilled.class, OrderClosed.class, OrderCancelRequested.class, OrderExpiryRequested.class);
    }

    @Override
    public State evolve(State s, Fact fact, Instant at) {
        var n = new Next(s);
        switch (fact) {
            case Started _ -> n.safetyNetOpen = s.order().submission().timeInForce() == TimeInForce.DAY;
            case ActivityCompleted(var step, var _) when step.is(SUBMIT) || step.is(REJECT) -> {
                n.submitOpen = false;
                n.cancelIfDue();
            }
            case ActivityCompleted(var step, var _) when step.toString().startsWith(BOOK_PREFIX) -> {
                var executionId = step.toString().substring(BOOK_PREFIX.length());
                n.openBookings.remove(executionId);
                n.booked.add(executionId);
                n.releaseIfDue();
            }
            case ActivityCompleted(var step, var _) when step.is(RELEASE) -> {
                n.releaseOpen = false;
                n.released = true;
            }
            case SignalReceived(OrderFilled f) when !s.knows(f.executionId().toString()) -> {
                n.openBookings.add(f.executionId().toString());
                n.bookDue = f;
            }
            case SignalReceived(OrderClosed c) when !s.isClosed() -> {
                n.closed = c;
                n.releaseIfDue();
            }
            case SignalReceived(OrderCancelRequested _), SignalReceived(OrderExpiryRequested _), CancelRequested _ -> {
                n.cancelWanted = true;
                n.cancelIfDue();
            }
            case TimerFired(var timer) when timer.is(SAFETY_NET) -> {
                n.safetyNetOpen = false;
                n.cancelWanted = true;
                n.cancelIfDue();
            }
            default -> {
            }
        }
        return n.state();
    }

    /**
     * {@code s} is the state after {@code fact}: the marks evolve set say what is due.
     */
    @Override
    public List<Effect> decide(State s, Fact fact, Instant at) {
        var orderId = s.order().orderId();
        if (fact instanceof ActivityFailed(var step, var failure)) {
            if (step.is(SUBMIT) && EXCHANGE_UNAVAILABLE_EXCEPTION.equals(failure.exceptionType())) {
                return List.of(schedule(REJECT, new RejectUnreachable(orderId)));
            }
            if (step.is(CANCEL)) {
                // As the router's cancel gave up: the order stays open at the exchange until it fills or expires there,
                // and its close still releases the hold. Failing here would strand the hold.
                return List.of();
            }
            return List.of(fail("step " + step + " failed: " + failure.message()));
        }
        var effects = new ArrayList<Effect>();
        if (fact instanceof Started) {
            effects.add(schedule(SUBMIT, new SubmitOrder(s.order().submission()), submitOptions(s.order())));
            if (s.safetyNetOpen()) {
                effects.add(startTimer(SAFETY_NET, s.order().safetyNetAfter()));
            }
            return effects;
        }
        if (s.bookDue() != null) {
            effects.add(schedule(BOOK_PREFIX + s.bookDue().executionId(), new BookFill(s.bookDue())));
        }
        if (s.cancelDue()) {
            effects.add(schedule(CANCEL, new CancelAtExchange(orderId)));
        }
        if (fact instanceof SignalReceived(OrderClosed _) && s.safetyNetOpen()) {
            effects.add(cancelTimer(SAFETY_NET));
        }
        if (s.releaseDue()) {
            effects.add(schedule(RELEASE, new ReleaseRemainder(s.closed())));
        }
        if (s.done() && effects.isEmpty()) {
            effects.add(complete(new Executed(s.closed().finalStatus(), s.closed().filledQuantity().longValue(), s.booked().size())));
        }
        return effects;
    }

    /** The submission's retries follow the budget for the order's type: short for a {@code MARKET} order */
    static ActivityOptions submitOptions(ExecuteOrder order) {
        return ActivityOptions.defaults().withRetry(order.submitBudget().retrySchedule());
    }
}
