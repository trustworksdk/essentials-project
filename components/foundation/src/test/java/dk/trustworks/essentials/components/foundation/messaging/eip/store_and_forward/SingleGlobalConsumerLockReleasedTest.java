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

package dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward;

import dk.trustworks.essentials.components.foundation.fencedlock.*;
import dk.trustworks.essentials.components.foundation.messaging.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * When the {@link FencedLock} of a {@link MessageConsumptionMode#SingleGlobalConsumer} {@link Inbox}/{@link Outbox} is
 * released, the exclusive {@link DurableQueueConsumer} is cancelled - and must also be forgotten, so that
 * {@code isConsumingMessages()} reports {@code false} and a later {@code lockReleased} doesn't cancel the stale consumer again
 */
class SingleGlobalConsumerLockReleasedTest {

    @Test
    void inbox_is_no_longer_consuming_after_its_lock_is_released() {
        var fencedLockManager = mock(FencedLockManager.class);
        var durableQueues     = durableQueues();
        var consumer          = mock(DurableQueueConsumer.class);
        when(durableQueues.consumeFromQueue(any(QueueName.class), any(RedeliveryPolicy.class), anyInt(), any(QueuedMessageHandler.class))).thenReturn(consumer);

        var inbox = Inboxes.durableQueueBasedInboxes(durableQueues, fencedLockManager)
                           .getOrCreateInbox(InboxConfig.builder()
                                                        .inboxName(InboxName.of("TestInbox"))
                                                        .messageConsumptionMode(MessageConsumptionMode.SingleGlobalConsumer)
                                                        .numberOfParallelMessageConsumers(1)
                                                        .redeliveryPolicy(RedeliveryPolicy.fixedBackoff(Duration.ofMillis(10), 3))
                                                        .build(),
                                             message -> {
                                             });

        var callback = capturedLockCallback(fencedLockManager);
        var lock     = lockedLock();
        callback.lockAcquired(lock);
        assertThat(inbox.isConsumingMessages()).isTrue();

        callback.lockReleased(lock);
        assertThat(inbox.isConsumingMessages()).isFalse();
        verify(consumer, times(1)).cancel();

        // A second release (e.g. overlapping a shutdown) must not cancel the already cancelled consumer again
        callback.lockReleased(lock);
        verify(consumer, times(1)).cancel();
    }

    @Test
    void outbox_is_no_longer_consuming_after_its_lock_is_released() {
        var fencedLockManager = mock(FencedLockManager.class);
        var durableQueues     = durableQueues();
        var consumer          = mock(DurableQueueConsumer.class);
        when(durableQueues.consumeFromQueue(any(QueueName.class), any(RedeliveryPolicy.class), anyInt(), any(QueuedMessageHandler.class))).thenReturn(consumer);

        var outbox = Outboxes.durableQueueBasedOutboxes(durableQueues, fencedLockManager)
                             .getOrCreateOutbox(OutboxConfig.builder()
                                                            .setOutboxName(OutboxName.of("TestOutbox"))
                                                            .setMessageConsumptionMode(MessageConsumptionMode.SingleGlobalConsumer)
                                                            .setNumberOfParallelMessageConsumers(1)
                                                            .setRedeliveryPolicy(RedeliveryPolicy.fixedBackoff(Duration.ofMillis(10), 3))
                                                            .build(),
                                                message -> {
                                                });

        var callback = capturedLockCallback(fencedLockManager);
        var lock     = lockedLock();
        callback.lockAcquired(lock);
        assertThat(outbox.isConsumingMessages()).isTrue();

        callback.lockReleased(lock);
        assertThat(outbox.isConsumingMessages()).isFalse();
        verify(consumer, times(1)).cancel();

        callback.lockReleased(lock);
        verify(consumer, times(1)).cancel();
    }

    private static DurableQueues durableQueues() {
        var durableQueues = mock(DurableQueues.class);
        when(durableQueues.getUnitOfWorkFactory()).thenReturn(Optional.empty());
        return durableQueues;
    }

    private static LockCallback capturedLockCallback(FencedLockManager fencedLockManager) {
        var captor = ArgumentCaptor.forClass(LockCallback.class);
        verify(fencedLockManager).acquireLockAsync(any(LockName.class), captor.capture());
        return captor.getValue();
    }

    private static FencedLock lockedLock() {
        var lock = mock(FencedLock.class);
        when(lock.isLocked()).thenReturn(true);
        return lock;
    }
}
