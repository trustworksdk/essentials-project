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
package dk.trustworks.essentials.components.eventlog.processor;

import dk.trustworks.essentials.components.foundation.messaging.*;
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.MessageHandlerInterceptor;
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.operation.InvokeMessageHandlerMethod;
import dk.trustworks.essentials.components.foundation.messaging.queue.OrderedMessage;
import dk.trustworks.essentials.components.foundation.transaction.*;
import dk.trustworks.essentials.shared.Exceptions;
import dk.trustworks.essentials.shared.interceptor.InterceptorChain;
import dk.trustworks.essentials.shared.reflection.invocation.*;

import java.lang.reflect.*;
import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;
import static dk.trustworks.essentials.shared.interceptor.DefaultInterceptorChain.sortInterceptorsByOrder;

/**
 * The {@link MessageHandler} dispatch of {@link EventLogViewProcessor} and {@link EventLogReactor}: a handler method
 * takes the payload, optionally a {@link DeliveredEvent} second parameter; the most specific payload type wins; a
 * payload with no handler is ignored (counted handled).
 * <p>
 * Built on the {@link PatternMatchingMethodInvoker} that foundation's {@code PatternMatchingMessageHandler} uses, with
 * this module's method pattern, because {@code PatternMatchingMessageHandler} itself fits neither half of the contract:
 * it accepts only a {@code Message} as the second parameter, and wraps a handler's exception in a
 * {@code ReflectionException}, which would hide a {@code ParkEventException} and the failure's class from the engine.
 * Here the handler's own exception reaches the engine unchanged, also through the interceptors.
 * <p>
 * <b>Interceptors.</b> The {@link MessageHandlerInterceptor}s run around each handler call, as in
 * {@code PatternMatchingMessageHandler}: the operation is an {@link InvokeMessageHandlerMethod} whose message is the
 * event as the old engine's processors present it - an {@link OrderedMessage} keyed by the aggregate id, ordered by
 * the event order, with the event's metadata plus its event id ({@link #messageOf(DeliveredEvent)}). An interceptor
 * that replaces the message through {@link InvokeMessageHandlerMethod#setMessage} replaces the payload the handler
 * gets; the handler method is not re-resolved, and a {@link DeliveredEvent} second parameter is still the event as
 * delivered. With no interceptors no chain is built.
 * <p>
 * <b>Unit of work.</b> Given a {@link UnitOfWorkFactory} ({@link EventLogReactor}), a handler whose
 * {@link MessageHandler#unitOfWork()} is {@link UnitOfWorkMode#REQUIRED} (the default) runs, with its interceptors,
 * in a unit of work of its own, committed when it returns and rolled back when it throws, as the old engine's
 * {@code EventProcessor} does; a {@link UnitOfWorkMode#NONE} handler runs in none. The handler's own exception is
 * rethrown as thrown, not as the {@link UnitOfWorkException} {@code usingUnitOfWork} wraps it in; a failing commit
 * stays a {@link UnitOfWorkException}. Without a factory ({@link EventLogViewProcessor}, whose handlers run in the
 * page's transaction) no unit of work is opened.
 */
final class MessageHandlerDispatch {
    private final PatternMatchingMethodInvoker<Object> invoker;

    /**
     * @param handlers          the object whose {@link MessageHandler} methods are called
     * @param interceptors      run around each handler call
     * @param unitOfWorkFactory where a {@link UnitOfWorkMode#REQUIRED} handler gets its unit of work; {@code null} for none
     */
    MessageHandlerDispatch(Object handlers, List<MessageHandlerInterceptor> interceptors, UnitOfWorkFactory<? extends UnitOfWork> unitOfWorkFactory) {
        requireNonNull(handlers, "No handlers provided");
        var sorted = new ArrayList<>(requireNonNull(interceptors, "No interceptors provided"));
        sortInterceptorsByOrder(sorted);
        this.invoker = new PatternMatchingMethodInvoker<>(handlers, new HandlerMethodPattern(List.copyOf(sorted), unitOfWorkFactory), InvocationStrategy.InvokeMostSpecificTypeMatched);
    }

    MessageHandlerDispatch(Object handlers, List<MessageHandlerInterceptor> interceptors) {
        this(handlers, interceptors, null);
    }

    /**
     * @return {@code event} as the message a {@link MessageHandlerInterceptor} sees: the payload keyed by the aggregate id
     * (as stored), ordered by the event order, with the event's metadata plus its event id, as the inbox processor forwards it
     */
    static OrderedMessage messageOf(DeliveredEvent event) {
        return OrderedMessage.of(event.payload(), event.raw().aggregateId(), event.raw().eventOrder(), EventLogInboxProcessor.messageMetaData(event));
    }

    /** Invoke the handler for {@code event}'s payload; nothing if there is none. A handler's exception propagates as thrown */
    void dispatch(DeliveredEvent event) {
        invoker.invoke(requireNonNull(event, "No event provided"));
    }

    boolean handles(Class<?> payloadType) {
        return invoker.hasMatchingMethod(payloadType);
    }

    private static final class HandlerMethodPattern implements MethodPatternMatcher<Object> {
        private final List<MessageHandlerInterceptor>           interceptors;
        private final UnitOfWorkFactory<? extends UnitOfWork> unitOfWorkFactory;

        HandlerMethodPattern(List<MessageHandlerInterceptor> interceptors, UnitOfWorkFactory<? extends UnitOfWork> unitOfWorkFactory) {
            this.interceptors = interceptors;
            this.unitOfWorkFactory = unitOfWorkFactory;
        }

        @Override
        public boolean isInvokableMethod(Method method) {
            if (!method.isAnnotationPresent(MessageHandler.class) || Modifier.isStatic(method.getModifiers())) {
                return false;
            }
            var parameters = method.getParameterTypes();
            var matches = parameters.length == 1 || (parameters.length == 2 && parameters[1] == DeliveredEvent.class);
            if (!matches) {
                throw new IllegalArgumentException("@MessageHandler method " + method.toGenericString() +
                                                           " must take the payload, optionally followed by a DeliveredEvent");
            }
            method.setAccessible(true);
            return true;
        }

        @Override
        public Class<?> resolveInvocationArgumentTypeFromMethodDefinition(Method method) {
            return method.getParameterTypes()[0];
        }

        @Override
        public Class<?> resolveInvocationArgumentTypeFromObject(Object argument) {
            return ((DeliveredEvent) argument).payload().getClass();
        }

        @Override
        public void invokeMethod(Method methodToInvoke, Object argument, Object invokeMethodOn, Class<?> resolvedInvokeMethodWithArgumentOfType) throws Exception {
            var event = (DeliveredEvent) argument;
            if (unitOfWorkFactory == null || MessageHandlerMethods.resolveUnitOfWorkMode(methodToInvoke) == UnitOfWorkMode.NONE) {
                intercepted(methodToInvoke, invokeMethodOn, resolvedInvokeMethodWithArgumentOfType, event);
                return;
            }
            var handlerFailure = new Throwable[1];
            try {
                unitOfWorkFactory.usingUnitOfWork(() -> {
                    try {
                        intercepted(methodToInvoke, invokeMethodOn, resolvedInvokeMethodWithArgumentOfType, event);
                    } catch (Throwable t) {
                        handlerFailure[0] = t;
                        Exceptions.sneakyThrow(t);
                    }
                });
            } catch (UnitOfWorkException e) {
                // The handler's own exception, not usingUnitOfWork's wrapper: the engine classifies it (ParkEventException parks at once)
                if (handlerFailure[0] != null && e.getCause() == handlerFailure[0]) {
                    Exceptions.sneakyThrow(handlerFailure[0]);
                }
                throw e;
            }
        }

        private void intercepted(Method methodToInvoke, Object invokeMethodOn, Class<?> resolvedInvokeMethodWithArgumentOfType, DeliveredEvent event) throws Exception {
            if (interceptors.isEmpty()) {
                invoke(methodToInvoke, invokeMethodOn, event.payload(), event);
                return;
            }
            var operation = new InvokeMessageHandlerMethod(methodToInvoke, messageOf(event), event.payload(), invokeMethodOn, resolvedInvokeMethodWithArgumentOfType);
            InterceptorChain.<InvokeMessageHandlerMethod, Void, MessageHandlerInterceptor>newInterceptorChainForOperation(operation,
                                            interceptors,
                                            (interceptor, chain) -> {
                                                interceptor.intercept(chain.operation(), chain);
                                                return null;
                                            },
                                            () -> {
                                                // Read from the operation: an interceptor may have replaced the message
                                                try {
                                                    invoke(methodToInvoke, invokeMethodOn, operation.getPayload(), event);
                                                    return null;
                                                } catch (Exception e) {
                                                    // Unwrapped, through every interceptor: the engine classifies the handler's own exception
                                                    return Exceptions.<RuntimeException, Void>sneakyThrow(e);
                                                }
                                            }).proceed();
        }

        private static void invoke(Method methodToInvoke, Object invokeMethodOn, Object payload, DeliveredEvent event) throws Exception {
            var payloadType = methodToInvoke.getParameterTypes()[0];
            if (!payloadType.isInstance(payload)) {
                throw new IllegalArgumentException("@MessageHandler method " + methodToInvoke.toGenericString() + " cannot take the payload " +
                                                           (payload == null ? "null" : payload.getClass().getName()) +
                                                           " a MessageHandlerInterceptor replaced the message with");
            }
            try {
                if (methodToInvoke.getParameterCount() == 1) {
                    methodToInvoke.invoke(invokeMethodOn, payload);
                } else {
                    methodToInvoke.invoke(invokeMethodOn, payload, event);
                }
            } catch (InvocationTargetException e) {
                // The handler's own exception, unwrapped: the engine classifies it (ParkEventException parks at once)
                if (e.getCause() instanceof Exception cause) {
                    throw cause;
                }
                if (e.getCause() instanceof Error error) {
                    throw error;
                }
                throw e;
            }
        }
    }
}
