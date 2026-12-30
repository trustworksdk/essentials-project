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

package dk.trustworks.essentials.components.workflows;

import java.time.Duration;

/**
 * Static factories for {@link Effect}s, meant for a static import in a definition.
 */
public final class Effects {
    private Effects() {
    }

    public static Effect.ScheduleActivity schedule(String step, Object request) {
        return new Effect.ScheduleActivity(StepId.of(step), request, ActivityOptions.defaults());
    }

    public static Effect.ScheduleActivity schedule(String step, Object request, ActivityOptions options) {
        return new Effect.ScheduleActivity(StepId.of(step), request, options);
    }

    public static Effect.StartTimer startTimer(String timer, Duration after) {
        return new Effect.StartTimer(TimerId.of(timer), after);
    }

    public static Effect.CancelTimer cancelTimer(String timer) {
        return new Effect.CancelTimer(TimerId.of(timer));
    }

    public static Effect.Complete complete(Object result) {
        return new Effect.Complete(result);
    }

    public static Effect.Fail fail(String reason) {
        return new Effect.Fail(reason);
    }
}
