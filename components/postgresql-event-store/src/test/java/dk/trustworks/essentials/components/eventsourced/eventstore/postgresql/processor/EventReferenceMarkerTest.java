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

package dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.processor;

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.AggregateType;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.types.EventOrder;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.api.ApiQueuedMessage;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The admin API recognises an event processor's event-reference message by its metadata marker, and has to repeat the
 * marker's key rather than reference it - naming this module's types from {@code foundation} is a package cycle. This
 * is what keeps the two from drifting apart.
 */
class EventReferenceMarkerTest {

    @Test
    void the_admin_api_recognises_the_marker_the_event_processor_writes() {
        assertThat(ApiQueuedMessage.EVENT_REFERENCE_METADATA_KEY)
                .isEqualTo(AbstractEventProcessor.EventReferenceOrderedMessage.EVENT_REFERENCE_METADATA_KEY);

        var reference = new AbstractEventProcessor.EventReferenceOrderedMessage(AggregateType.of("Payments"),
                                                                                "payment-1042",
                                                                                EventOrder.of(2));
        var api = ApiQueuedMessage.from(DefaultQueuedMessage.builder()
                                                            .setId(QueueEntryId.random())
                                                            .setQueueName(QueueName.of("Inbox:CaptureFlow"))
                                                            .setMessage(reference)
                                                            .setAddedTimestamp(OffsetDateTime.now())
                                                            .setNextDeliveryTimestamp(OffsetDateTime.now())
                                                            .setDeliveryTimestamp(OffsetDateTime.now())
                                                            .setTotalDeliveryAttempts(1)
                                                            .setRedeliveryAttempts(0)
                                                            .build());

        assertThat(api.referencedAggregateType()).isEqualTo("Payments");
        assertThat(api.orderedMessageKey()).as("the aggregate id, not the key in the queue").isEqualTo("payment-1042");
        assertThat(api.orderedMessageOrder()).isEqualTo(2L);
    }

    @Test
    void events_of_two_aggregate_types_sharing_an_id_and_event_order_have_different_keys() {
        var payment = new AbstractEventProcessor.EventReferenceOrderedMessage(AggregateType.of("Payments"), "1042", EventOrder.of(2));
        var refund  = new EventProcessor.EventReferenceOrderedMessage(AggregateType.of("Refunds"), "1042", EventOrder.of(2));

        assertThat(payment.getKey()).isEqualTo("Payments|1042");
        assertThat(refund.getKey()).isEqualTo("Refunds|1042");
    }

    @Test
    void the_aggregate_id_is_read_from_the_key_of_this_and_of_an_earlier_version() {
        var payments = AggregateType.of("Payments");

        assertThat(AbstractEventProcessor.EventReferenceOrderedMessage.serializedAggregateId(payments, OrderedMessage.of(payments, "Payments|1042", 2))).isEqualTo("1042");
        assertThat(AbstractEventProcessor.EventReferenceOrderedMessage.serializedAggregateId(payments, OrderedMessage.of(payments, "1042", 2))).isEqualTo("1042");
        assertThat(AbstractEventProcessor.EventReferenceOrderedMessage.serializedAggregateId(payments, OrderedMessage.of(payments, "Payments|Payments|1042", 2)))
                .as("only the first prefix is the key's").isEqualTo("Payments|1042");
    }
}
