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

package dk.trustworks.essentials.components.workflows.persistence;

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryView;
import dk.trustworks.essentials.components.workflows.activity.*;

import java.time.*;
import java.util.*;

/**
 * The pure rules of an activity attempt, shared by the transactional and the external path: which failures are not
 * retried, the backoff, an attempt's deadline and when a result belongs to an attempt that is no longer current.
 */
final class ActivityAttempts {
    /**
     * Decision G43: a completion transaction that fails is retried in-process after each of these delays, then left to
     * the attempt's deadline.
     */
    static final List<Duration> COMPLETION_RETRY_DELAYS = List.of(Duration.ofMillis(100), Duration.ofMillis(400), Duration.ofMillis(1600));

    private ActivityAttempts() {
    }

    /**
     * @return true when {@code failure} is an instance of one of the schedule's non-retryable types, a
     * {@link WorkflowLimitExceededException} or a {@link RollbackOnlyAppendRefusedException}
     */
    static boolean isNonRetryable(RetrySchedule retry, Throwable failure) {
        if (failure instanceof WorkflowLimitExceededException || failure instanceof RollbackOnlyAppendRefusedException) {
            return true;                                                         // G49, G50: retrying cannot help
        }
        return retry.nonRetryable().stream().anyMatch(t -> t.isInstance(failure));
    }

    /**
     * For a {@link Failure} reported by {@code failActivity}, which carries only the exception's class name: true when
     * the name is one of the schedule's non-retryable types, or names a subclass of one that is loadable. A timeout is
     * always retryable.
     */
    static boolean isNonRetryable(RetrySchedule retry, Failure failure) {
        var exceptionType = failure.exceptionType();
        if (failure.timedOut() || exceptionType == null) {
            return false;
        }
        for (var type : retry.nonRetryable()) {
            if (type.getName().equals(exceptionType)) {
                return true;
            }
            try {
                if (type.isAssignableFrom(Class.forName(exceptionType, false, type.getClassLoader()))) {
                    return true;
                }
            } catch (ClassNotFoundException | LinkageError e) {
                // an exception type this application does not know cannot be one of its non-retryable types' subclasses
            }
        }
        return false;
    }

    /**
     * @return the delay before the attempt after {@code failedAttempt}: the initial delay grown by the multiplier per
     * failed attempt, at most the schedule's max delay
     */
    static Duration backoff(RetrySchedule retry, int failedAttempt) {
        var millis = retry.initialDelay().toMillis() * Math.pow(retry.multiplier(), failedAttempt - 1);
        var max = retry.maxDelay().toMillis();
        return Duration.ofMillis((long) Math.min(millis, max));
    }

    /**
     * @param leaseUntil the attempt's lease; {@code null} for a fenced lease, which is due at once
     * @param startedAt  when the attempt was claimed
     * @return the earlier of the lease and the start-to-close timeout
     */
    static Instant deadline(Instant leaseUntil, Instant startedAt, Duration startToCloseTimeout) {
        var startToClose = startedAt.plus(startToCloseTimeout);
        if (leaseUntil == null) {
            return startedAt;
        }
        return leaseUntil.isBefore(startToClose) ? leaseUntil : startToClose;
    }

    /**
     * The cheap check of a due {@code ActivityDeadline}, from the step's lease row read without a lock. The transition
     * that closes the step closes the row; a later attempt's claim takes the row over; a failed attempt's row is fenced
     * together with its recorded failure. So a closed row, a row of another attempt or a fenced row each mean the
     * attempt has closed, and its deadline has nothing to do. No row at all, or a row of {@code attempt} with a lease,
     * goes on to the full, locked deadline check (G39), which still decides a completion racing the deadline and still
     * times out a current attempt whose row is missing.
     *
     * @return true when the deadline of {@code attempt} can be acknowledged without a transition
     */
    static boolean attemptClosed(Optional<ActivityLeases.Lease> lease, int attempt) {
        return lease.isPresent() && (lease.get().closed() || lease.get().attempt() != attempt || lease.get().leaseUntil() == null);
    }

    /**
     * Fencing by attempt (decision G37) for an open step of a running instance.
     *
     * @return why a result of {@code attempt} is ignored: it is not the current attempt, or the current attempt has not
     * been claimed; empty when the result belongs to the current, claimed attempt
     */
    static Optional<String> staleAttempt(HistoryView view, StepId step, int attempt) {
        var current = view.currentAttempt(step);
        if (current != attempt) {
            return Optional.of("attempt " + attempt + " of step '" + step + "' is no longer current; the current attempt is " + current);
        }
        if (view.started(step).filter(s -> s.attempt() == attempt).isEmpty()) {
            return Optional.of("attempt " + attempt + " of step '" + step + "' has not been started");
        }
        return Optional.empty();
    }

    /**
     * Fencing by generation (decision G105): a result of an older generation must not reach the current one, which may
     * have scheduled the same step id and attempt again after a {@code continueAsNew}.
     *
     * @return why a result named by {@code token} is ignored when the instance is at {@code currentGeneration}; empty
     * when the token names the current generation (its attempt is then fenced by {@link #staleAttempt})
     */
    static Optional<String> staleGeneration(ActivityToken token, int currentGeneration) {
        if (token.generation() >= currentGeneration) {
            return Optional.empty();
        }
        return Optional.of("generation " + token.generation() + " continued as new; attempt " + token.attempt() + " of its step '" + token.stepId() +
                           "' is no longer current; the current generation is " + currentGeneration);
    }
}
