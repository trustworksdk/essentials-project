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

package dk.trustworks.essentials.components.foundation.transaction;

import dk.trustworks.essentials.components.foundation.transaction.LifecycleCallbackResources.Registration;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * {@link SavepointJournal} and {@link LifecycleCallbackResources#unregister(Map, List)}: what a unit of work takes back
 * when its transaction is rolled back to a savepoint
 */
class SavepointJournalTest {
    private final SavepointJournal<String> journal = new SavepointJournal<>();

    @Test
    void nothing_is_kept_without_an_open_savepoint() {
        journal.record("before");

        journal.savepoint("a");

        assertThat(journal.rollbackTo("a")).isEmpty();
    }

    @Test
    void a_rollback_returns_what_was_recorded_since_the_savepoint_and_closes_it() {
        journal.record("before");
        journal.savepoint("a");
        journal.record("first");
        journal.record("second");

        assertThat(journal.rollbackTo("a")).containsExactly("first", "second");
        assertThat(journal.hasOpenSavepoints()).isFalse();
        assertThat(journal.rollbackTo("a")).as("a savepoint is forgotten once rolled back to").isEmpty();
    }

    @Test
    void a_rollback_to_an_outer_savepoint_includes_the_inner_ones_and_closes_them() {
        journal.savepoint("outer");
        journal.record("in outer");
        journal.savepoint("inner");
        journal.record("in inner");

        assertThat(journal.rollbackTo("outer")).containsExactly("in outer", "in inner");
        assertThat(journal.hasOpenSavepoints()).isFalse();
    }

    @Test
    void a_rollback_to_an_inner_savepoint_leaves_the_outer_one_open_with_what_it_had_before() {
        journal.savepoint("outer");
        journal.record("in outer");
        journal.savepoint("inner");
        journal.record("in inner");

        assertThat(journal.rollbackTo("inner")).containsExactly("in inner");

        // The outer savepoint still covers both: the database rolls both back when it is rolled back to
        assertThat(journal.rollbackTo("outer")).containsExactly("in outer", "in inner");
    }

    @Test
    void what_a_released_savepoint_recorded_stays_with_the_outer_savepoint() {
        journal.savepoint("outer");
        journal.savepoint("inner");
        journal.record("in inner");

        journal.release("inner");

        assertThat(journal.rollbackTo("outer")).containsExactly("in inner");
    }

    @Test
    void releasing_an_outer_savepoint_closes_the_inner_ones() {
        journal.savepoint("outer");
        journal.savepoint("inner");

        journal.release("outer");

        assertThat(journal.hasOpenSavepoints()).isFalse();
    }

    @Test
    void a_name_that_is_reused_refers_to_the_latest_savepoint() {
        journal.savepoint("a");
        journal.record("first");
        journal.savepoint("a");
        journal.record("second");

        assertThat(journal.rollbackTo("a")).containsExactly("second");
        assertThat(journal.rollbackTo("a")).containsExactly("first", "second");
    }

    @Test
    void an_unknown_savepoint_closes_nothing() {
        journal.savepoint("a");
        journal.record("first");

        assertThat(journal.rollbackTo("unknown")).isEmpty();
        journal.release("unknown");

        assertThat(journal.rollbackTo("a")).containsExactly("first");
    }

    @Test
    @SuppressWarnings("unchecked")
    void unregistering_removes_one_registration_by_identity_and_drops_a_callback_left_without_resources() {
        UnitOfWorkLifecycleCallback<Object> kept    = mock(UnitOfWorkLifecycleCallback.class);
        UnitOfWorkLifecycleCallback<Object> emptied = mock(UnitOfWorkLifecycleCallback.class);
        var before = new String("order");
        var since  = new String("order");
        var resources = new HashMap<UnitOfWorkLifecycleCallback<Object>, List<Object>>();
        resources.put(kept, new LinkedList<>(List.of(before, since, before)));
        resources.put(emptied, new LinkedList<>(List.of(since)));

        LifecycleCallbackResources.unregister(resources, List.of(new Registration(kept, since), new Registration(kept, before), new Registration(emptied, since)));

        assertThat(resources).containsOnlyKeys(kept);
        assertThat(resources.get(kept)).hasSize(1);
        assertThat(resources.get(kept).getFirst()).isSameAs(before);
    }
}
