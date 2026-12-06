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

package dk.trustworks.essentials.components.foundation.postgresql;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.postgresql.core.*;

import java.sql.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * The upgrade guard of {@link PostgresqlNotificationDrain.Mode#PINNED_PEEK}'s reflection: a pgjdbc rename or retype of
 * either field fails the build here, instead of silently dropping every listener to the slower query poll.
 */
class PostgresqlNotificationDrainTest {
    @Test
    void pgjdbc_still_has_the_fields_the_pinned_peek_writes() throws Exception {
        assertThat(QueryExecutorBase.class.getDeclaredField("pgStream").getType()).isEqualTo(PGStream.class);
        assertThat(PostgresqlNotificationDrain.nextCheckField().getType()).isEqualTo(long.class);
        assertThat(PostgresqlNotificationDrain.nextCheckField().getName()).isEqualTo("nextStreamAvailableCheckTime");
    }

    /**
     * {@code next} documents a positive timeout. pgjdbc treats 0 as "block until a notification arrives" in
     * {@link PostgresqlNotificationDrain.Mode#PINNED_PEEK}, while {@link PostgresqlNotificationDrain.Mode#QUERY_POLL}
     * would return after one poll - both modes must reject it the same way instead
     */
    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void next_rejects_a_timeout_that_is_not_positive(int timeoutMillis) throws Exception {
        var connection    = mock(Connection.class);
        var base          = mock(BaseConnection.class);
        var queryExecutor = mock(QueryExecutor.class);
        when(connection.unwrap(PGConnection.class)).thenReturn(mock(PGConnection.class));
        when(connection.unwrap(BaseConnection.class)).thenReturn(base);
        when(connection.prepareStatement("SELECT 1")).thenReturn(mock(PreparedStatement.class));
        when(base.getQueryExecutor()).thenReturn(queryExecutor);
        when(queryExecutor.getNotifications()).thenReturn(new PGNotification[0]);

        try (var drain = PostgresqlNotificationDrain.openQueryPoll(connection)) {
            assertThatThrownBy(() -> drain.next(timeoutMillis))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("timeoutMillis must be positive");
        }
    }
}
