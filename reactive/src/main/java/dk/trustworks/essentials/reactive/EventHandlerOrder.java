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

package dk.trustworks.essentials.reactive;

import java.lang.annotation.*;

/**
 * Annotation that can be applied to {@link EventHandler}s to control the order in which an {@link EventBus} calls its
 * synchronous subscribers ({@link EventBus#addSyncSubscriber(EventHandler)})<br>
 * The lower the number the higher the priority.<br>
 * An event handler with order 1 will be invoked before an event handler with order 10.<br>
 * Event handlers with the same order are invoked in the order they were added to the {@link EventBus}. An event handler
 * without this annotation, such as a lambda, has the default order 10.
 * <p>
 * The annotation is read from the class of the subscriber that is added to the {@link EventBus}. It's inherited by subclasses, so it's
 * also found on a class based (CGLIB) Spring proxy of an annotated class.
 * <p>
 * It has no effect on asynchronous subscribers ({@link EventBus#addAsyncSubscriber(EventHandler)}), which run independently of each other.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Inherited
@Documented
public @interface EventHandlerOrder {
    /**
     * The order of an {@link EventHandler} that isn't annotated with {@link EventHandlerOrder}
     */
    int DEFAULT_ORDER = 10;

    /**
     * The event handler order. The lower the number the higher the priority.<br>
     * An event handler with order 1 will be invoked before an event handler with order 10.
     *
     * @return the order of the event handler
     */
    int value() default DEFAULT_ORDER;
}
