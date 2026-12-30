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

import dk.trustworks.essentials.components.foundation.transaction.jdbi.*;
import dk.trustworks.essentials.components.foundation.transaction.spring.jdbi.SpringTransactionAwareJdbiUnitOfWorkFactory;
import dk.trustworks.essentials.components.foundation.transaction.spring.jdbi.SpringTransactionAwareJdbiUnitOfWorkFactory.SpringTransactionAwareHandleAwareUnitOfWork;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.transaction.*;

import java.sql.Connection;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * A rollback to a savepoint takes back a {@link UnitOfWork#markAsRollbackOnly(Throwable)} made after that savepoint, and
 * only such a one. The mark used to stay, so the commit of a unit of work whose failed part had been rolled back to a
 * savepoint silently rolled everything back. A mocked {@link Connection} is all the handle needs.
 */
class RollbackOnlyMarkAndSavepointsTest {
    private static final RuntimeException CAUSE = new IllegalStateException("the nested call failed");

    enum Implementation {
        JDBI {
            @Override
            HandleAwareUnitOfWork start() {
                return new JdbiUnitOfWorkFactory(jdbi()).getOrCreateNewUnitOfWork();
            }
        },
        SPRING {
            @Override
            HandleAwareUnitOfWork start() {
                var factory    = new SpringTransactionAwareJdbiUnitOfWorkFactory(jdbi(), mock(PlatformTransactionManager.class));
                var unitOfWork = new SpringTransactionAwareHandleAwareUnitOfWork(factory, mock(TransactionStatus.class));
                unitOfWork.start();
                return unitOfWork;
            }
        };

        abstract HandleAwareUnitOfWork start();
    }

    private static Jdbi jdbi() {
        // RETURNS_MOCKS: the handle keeps the java.sql.Savepoint the connection returns
        return Jdbi.create(() -> mock(Connection.class, RETURNS_MOCKS));
    }

    @ParameterizedTest
    @EnumSource
    void a_mark_made_after_the_savepoint_is_taken_back(Implementation implementation) {
        var unitOfWork = implementation.start();
        unitOfWork.savepoint("a");
        unitOfWork.markAsRollbackOnly(CAUSE);

        unitOfWork.rollbackToSavepoint("a");

        assertThat(unitOfWork.status()).isEqualTo(UnitOfWorkStatus.Started);
        assertThat(unitOfWork.getCauseOfRollback()).isNull();
    }

    @ParameterizedTest
    @EnumSource
    void a_mark_made_before_the_savepoint_stays(Implementation implementation) {
        var unitOfWork = implementation.start();
        unitOfWork.markAsRollbackOnly(CAUSE);
        unitOfWork.savepoint("a");

        unitOfWork.rollbackToSavepoint("a");

        assertThat(unitOfWork.status()).isEqualTo(UnitOfWorkStatus.MarkedForRollbackOnly);
        assertThat(unitOfWork.getCauseOfRollback()).isSameAs(CAUSE);
    }

    @ParameterizedTest
    @EnumSource
    void a_mark_made_between_two_savepoints_is_taken_back_by_the_outer_one_only(Implementation implementation) {
        var unitOfWork = implementation.start();
        unitOfWork.savepoint("outer");
        unitOfWork.markAsRollbackOnly(CAUSE);
        unitOfWork.savepoint("inner");

        unitOfWork.rollbackToSavepoint("inner");
        assertThat(unitOfWork.status()).isEqualTo(UnitOfWorkStatus.MarkedForRollbackOnly);

        unitOfWork.rollbackToSavepoint("outer");
        assertThat(unitOfWork.status()).isEqualTo(UnitOfWorkStatus.Started);
    }

    @ParameterizedTest
    @EnumSource
    void a_mark_whose_savepoint_was_released_is_not_taken_back_by_a_later_savepoint(Implementation implementation) {
        var unitOfWork = implementation.start();
        unitOfWork.savepoint("released");
        unitOfWork.markAsRollbackOnly(CAUSE);
        unitOfWork.releaseSavepoint("released");
        unitOfWork.savepoint("later");

        unitOfWork.rollbackToSavepoint("later");

        assertThat(unitOfWork.status()).isEqualTo(UnitOfWorkStatus.MarkedForRollbackOnly);
        assertThat(unitOfWork.getCauseOfRollback()).isSameAs(CAUSE);
    }

    @Test
    void a_unit_of_work_whose_nested_call_failed_commits_after_the_rollback_to_the_savepoint() {
        var factory    = new JdbiUnitOfWorkFactory(jdbi());
        var unitOfWork = factory.getOrCreateNewUnitOfWork();
        unitOfWork.savepoint("a");
        assertThatThrownBy(() -> factory.usingUnitOfWork(() -> {
            throw CAUSE;
        })).hasCause(CAUSE);
        unitOfWork.rollbackToSavepoint("a");

        unitOfWork.commit();

        assertThat(unitOfWork.status()).isEqualTo(UnitOfWorkStatus.Committed);
    }
}
