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

package dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.subscription.notify;

import dk.trustworks.essentials.components.foundation.postgresql.*;
import org.junit.jupiter.api.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/**
 * The filter shares the {@link MultiTableChangeListener} with the durable queues: it must key only the event-stream tables
 * registered through {@link EventStreamTableNotificationDuplicationFilter#listenTo(String)}, and leave every other
 * notification to the filters before it.
 */
class EventStreamTableNotificationDuplicationFilterTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private MultiTableChangeListener<TableChangeNotification> listener;
    private EventStreamTableNotificationDuplicationFilter      filter;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        listener = mock(MultiTableChangeListener.class);
        when(listener.isFilterDuplicateNotifications()).thenReturn(true);
        filter = EventStreamTableNotificationDuplicationFilter.registerWith(listener);
    }

    @Test
    void is_added_as_the_last_filter_so_earlier_filters_keep_deciding_for_their_own_notifications() {
        verify(listener).addDuplicationFilterAsLast(filter);
        verify(listener, never()).addDuplicationFilterAsFirst(any());
    }

    @Test
    void a_registered_table_is_keyed_by_its_lower_case_name_whatever_case_it_was_registered_or_notified_in() {
        filter.listenTo("Orders_Events");

        verify(listener).listenToNotificationsFor("Orders_Events", EventStreamTableChangeNotification.class);
        assertThat(filter.extractDuplicationKey(payload("orders_events"))).contains("orders_events");
        assertThat(filter.extractDuplicationKey(payload("ORDERS_EVENTS"))).contains("orders_events");
    }

    @Test
    void a_table_that_was_not_registered_gets_no_key_so_its_notifications_are_published_as_before() {
        filter.listenTo("orders_events");

        assertThat(filter.extractDuplicationKey(payload("durable_queues"))).isEmpty();
        assertThat(filter.extractDuplicationKey(payload("products_events"))).isEmpty();
    }

    @Test
    void a_payload_without_a_string_table_name_gets_no_key() {
        filter.listenTo("orders_events");

        assertThat(filter.extractDuplicationKey(JSON.readTree("{\"sql_operation\":\"INSERT\"}"))).isEmpty();
        assertThat(filter.extractDuplicationKey(JSON.readTree("{\"" + ListenNotify.TABLE_NAME + "\":42}"))).isEmpty();
    }

    private static JsonNode payload(String tableName) {
        return JSON.readTree("{\"" + ListenNotify.TABLE_NAME + "\":\"" + tableName + "\",\"sql_operation\":\"INSERT\"}");
    }
}
