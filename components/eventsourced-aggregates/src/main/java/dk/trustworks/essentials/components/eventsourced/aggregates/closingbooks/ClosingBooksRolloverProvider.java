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

package dk.trustworks.essentials.components.eventsourced.aggregates.closingbooks;

/**
 * Something that rolls an aggregate implementation type over to its next generation and carries its state forward, the
 * way a {@link TypedClosingBooksNextGenerationFactory} does for a {@code StatefulAggregate}. The Spring Boot starter's
 * lifecycle validator accepts a bean of this type in place of a next-generation factory for
 * {@link #aggregateImplementationType()}. {@link ClosingBooksDeciderCommandHandler} implements it.
 */
@FunctionalInterface
public interface ClosingBooksRolloverProvider {
    /**
     * @return the aggregate implementation type this rolls over - for a decider, the class its {@link ClosingBooksSetup}
     * was built for (normally the decider's state class)
     */
    Class<?> aggregateImplementationType();
}
