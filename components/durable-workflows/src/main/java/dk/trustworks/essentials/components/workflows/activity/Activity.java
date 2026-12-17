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

package dk.trustworks.essentials.components.workflows.activity;

/**
 * An activity: the only way a workflow does work. Registered under a stable activity type with
 * {@link WorkflowActivity}; the engine routes a step's request to the one activity registered for its request type.
 * <p>
 * An external activity (the default) runs at least once: a crash after its call and before its result commits runs
 * it again, so it must be idempotent, typically by passing {@link ActivityContext#idempotencyKey()} on.
 *
 * @param <REQ> the request type, unique per activity
 * @param <RES> the result type
 */
public interface Activity<REQ, RES> {
    RES execute(REQ request, ActivityContext ctx) throws Exception;
}
