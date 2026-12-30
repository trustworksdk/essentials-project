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

package dk.trustworks.essentials.components.foundation.transaction.jdbi;

import dk.trustworks.essentials.components.foundation.transaction.*;
import org.jdbi.v3.core.Handle;

/**
 * Version of UnitOfWork that's aware of the {@link Handle} associated with the current {@link UnitOfWork}
 */
public interface HandleAwareUnitOfWork extends UnitOfWork {
    /**
     * Get the {@link org.jdbi.v3.core.Jdbi} handle associated with the current {@link UnitOfWork}<br>
     * @return the {@link org.jdbi.v3.core.Jdbi} handle associated with the current {@link UnitOfWork}
     * @throws UnitOfWorkException If the transaction isn't active
     */
    Handle handle();

    /**
     * Take a savepoint in the transaction of this {@link UnitOfWork}.<br>
     * Use this, and never {@link Handle#savepoint(String)}, when the code between the savepoint and a
     * {@link #rollbackToSavepoint(String)} may register resources
     * ({@link #registerLifecycleCallbackForResource(Object, UnitOfWorkLifecycleCallback)}, as the aggregate repositories do)
     * or persist events: the {@link Handle} only rolls the database back, and the {@link UnitOfWork} would still write
     * those resources and publish those events at commit.
     *
     * @param name the name of the savepoint; it is used as an SQL identifier, so pass a constant
     * @throws UnsupportedOperationException if this {@link UnitOfWork} doesn't support savepoints
     */
    default void savepoint(String name) {
        throw new UnsupportedOperationException(getClass().getName() + " doesn't support savepoints");
    }

    /**
     * Roll the transaction back to a savepoint taken with {@link #savepoint(String)}, and take back what this
     * {@link UnitOfWork} was handed since: resources registered since the savepoint are no longer part of the
     * {@link UnitOfWork} (none of their lifecycle callbacks run for them), and events persisted since are not published.<br>
     * A {@link #markAsRollbackOnly(Throwable)} since the savepoint, as a nested {@code usingUnitOfWork}/{@code withUnitOfWork}
     * that throws makes, is taken back too: the status is {@link UnitOfWorkStatus#Started} again. A mark made before the
     * savepoint stays, and so does a rollback-only flag set on a Spring transaction itself, as a failing inner
     * {@code @Transactional} method sets.<br>
     * The savepoint, and every savepoint taken after it, is gone afterwards: don't release it.<br>
     * A resource that was registered <b>before</b> the savepoint and changed after it is not restored - e.g. an aggregate
     * loaded before the savepoint keeps the events applied to it, and they are persisted at commit.
     *
     * @param name the name of the savepoint
     * @throws UnsupportedOperationException if this {@link UnitOfWork} doesn't support savepoints
     */
    default void rollbackToSavepoint(String name) {
        throw new UnsupportedOperationException(getClass().getName() + " doesn't support savepoints");
    }

    /**
     * Release a savepoint taken with {@link #savepoint(String)}, and every savepoint taken after it. What was done since
     * stays part of the {@link UnitOfWork}
     *
     * @param name the name of the savepoint
     * @throws UnsupportedOperationException if this {@link UnitOfWork} doesn't support savepoints
     */
    default void releaseSavepoint(String name) {
        throw new UnsupportedOperationException(getClass().getName() + " doesn't support savepoints");
    }
}
