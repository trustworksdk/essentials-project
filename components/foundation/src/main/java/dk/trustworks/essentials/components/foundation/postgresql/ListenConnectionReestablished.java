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

package dk.trustworks.essentials.components.foundation.postgresql;

import java.util.Set;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Published by a {@link MultiTableChangeListener} on its {@link dk.trustworks.essentials.reactive.EventBus} when it has
 * opened a new LISTEN connection after losing the previous one - before it publishes any notification received on the
 * new connection.<br>
 * Notifications sent while no connection was listening are lost, so a consumer that waits for a notification before it
 * looks for new rows - such as a notify-polling event store subscription - should look once for every table in
 * {@link #channelNames()} when it receives this, instead of waiting for a notification that will never come.<br>
 * It is published once per re-established connection, never per poll or per notification, and not when the listener
 * opens its first connection. A consumer must tolerate an extra one (a stop and start while the connection was lost).
 *
 * @param channelNames the channels the new connection LISTENs to: the table names, normalised by
 *                     {@link ListenNotify#resolveTableChangeChannelName(String)} (lower case)
 */
public record ListenConnectionReestablished(Set<String> channelNames) {
    public ListenConnectionReestablished {
        channelNames = Set.copyOf(requireNonNull(channelNames, "channelNames cannot be null"));
    }
}
