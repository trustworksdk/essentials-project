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

package dk.trustworks.essentials.components.foundation.test.fencedlock;

import dk.trustworks.essentials.components.foundation.fencedlock.*;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

/**
 * {@link ShutdownOverlapFencedLockManager} must behave like {@link DBFencedLockManager} where a component test relies on it:
 * {@link FencedLockManager#cancelAsyncLockAcquiring(LockName)} removes the registration for good
 */
class ShutdownOverlapFencedLockManagerTest {
    private static final LockName LOCK_NAME = LockName.of("shutdown-overlap-lock");

    @Test
    void a_second_cancel_does_not_call_lock_released_again_and_the_late_lock_acquired_is_still_delivered() {
        var lockManager = new ShutdownOverlapFencedLockManager();
        var acquired    = new AtomicInteger();
        var released    = new AtomicInteger();
        lockManager.acquireLockAsync(LOCK_NAME, LockCallback.builder()
                                                            .onLockAcquired(lock -> acquired.incrementAndGet())
                                                            .onLockReleased(lock -> released.incrementAndGet())
                                                            .build());

        lockManager.cancelAsyncLockAcquiring(LOCK_NAME);
        lockManager.cancelAsyncLockAcquiring(LOCK_NAME);
        assertThat(released.get()).isEqualTo(1);

        assertThatThrownBy(() -> lockManager.deliverLockAcquired(LOCK_NAME)).isInstanceOf(IllegalArgumentException.class);
        lockManager.deliverLateLockAcquired(LOCK_NAME);
        assertThat(acquired.get()).isEqualTo(1);
        assertThat(lockManager.isLockAcquired(LOCK_NAME)).isFalse();
    }
}
