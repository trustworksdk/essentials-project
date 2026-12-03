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
package dk.trustworks.essentials.components.queue.postgresql;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The epoch guard of {@link OrderedClaimSkip}: a local commit that queues an ordered message never lets a skip hide
 * that message, whether the commit lands while the existence check runs or after the skip was granted
 */
class OrderedClaimSkipTest {
    private static final long NOW      = 1_000_000_000L;
    private static final long INTERVAL = 1_000_000_000L;

    @Test
    void a_check_that_finds_no_ordered_message_grants_a_skip_for_one_interval() {
        var skip = new OrderedClaimSkip();

        skip.checked(skip.epoch(), false, NOW, INTERVAL);

        assertThat(skip.shouldSkip(NOW)).isTrue();
        assertThat(skip.shouldSkip(NOW + INTERVAL - 1)).isTrue();
        assertThat(skip.skipGranted()).isTrue();
    }

    @Test
    void a_local_commit_during_the_check_grants_no_skip() {
        var skip             = new OrderedClaimSkip();
        var epochBeforeCheck = skip.epoch();

        // The ordered message commits after the check statement took its snapshot, before the check is recorded
        skip.orderedMessageMayHaveArrived();
        skip.checked(epochBeforeCheck, false, NOW, INTERVAL);

        assertThat(skip.shouldSkip(NOW)).isFalse();
        assertThat(skip.skipGranted()).isFalse();
    }

    @Test
    void a_local_commit_after_the_skip_was_granted_ends_the_skip() {
        var skip = new OrderedClaimSkip();
        skip.checked(skip.epoch(), false, NOW, INTERVAL);
        assertThat(skip.shouldSkip(NOW)).isTrue();

        skip.orderedMessageMayHaveArrived();

        assertThat(skip.shouldSkip(NOW)).isFalse();
        assertThat(skip.skipGranted()).isFalse();
    }

    /**
     * Two threads, replayed in order: a poller's {@code checked(...)} has compared the epochs and written
     * {@code skipEpoch} and {@code skipUntilNanos}; a local commit then runs {@code orderedMessageMayHaveArrived()};
     * only then does the poller's last write, {@code skipping = true}, land. Only the live-epoch comparison in
     * {@code shouldSkip}/{@code skipGranted} can refuse that grant.
     */
    @Test
    void a_grant_whose_last_write_lands_after_a_local_commit_is_refused() throws ReflectiveOperationException {
        var skip = new OrderedClaimSkip();
        skip.checked(skip.epoch(), false, NOW, INTERVAL);

        skip.orderedMessageMayHaveArrived();
        var skipping = OrderedClaimSkip.class.getDeclaredField("skipping");
        skipping.setAccessible(true);
        skipping.setBoolean(skip, true);

        assertThat(skip.shouldSkip(NOW)).isFalse();
        assertThat(skip.skipGranted()).isFalse();
    }

    @Test
    void an_expired_skip_is_no_longer_applied_but_stays_granted_so_the_next_poll_checks_instead_of_claiming() {
        var skip = new OrderedClaimSkip();
        skip.checked(skip.epoch(), false, NOW, INTERVAL);

        assertThat(skip.shouldSkip(NOW + INTERVAL)).isFalse();
        assertThat(skip.skipGranted()).isTrue();
    }

    @Test
    void a_check_that_finds_an_ordered_message_grants_no_skip() {
        var skip = new OrderedClaimSkip();

        skip.checked(skip.epoch(), true, NOW, INTERVAL);

        assertThat(skip.shouldSkip(NOW)).isFalse();
        assertThat(skip.skipGranted()).isFalse();
    }

    @Test
    void an_ordered_claim_that_returned_messages_ends_the_skip() {
        var skip = new OrderedClaimSkip();
        skip.checked(skip.epoch(), false, NOW, INTERVAL);

        skip.orderedMessagesClaimed();

        assertThat(skip.shouldSkip(NOW)).isFalse();
        assertThat(skip.skipGranted()).isFalse();
    }

    @Test
    void the_existence_check_after_an_empty_ordered_claim_runs_at_most_once_per_interval() {
        var skip = new OrderedClaimSkip();
        assertThat(skip.checkDue(NOW, INTERVAL)).isTrue();

        skip.checked(skip.epoch(), true, NOW, INTERVAL);

        assertThat(skip.checkDue(NOW + INTERVAL - 1, INTERVAL)).isFalse();
        assertThat(skip.checkDue(NOW + INTERVAL, INTERVAL)).isTrue();
    }
}
