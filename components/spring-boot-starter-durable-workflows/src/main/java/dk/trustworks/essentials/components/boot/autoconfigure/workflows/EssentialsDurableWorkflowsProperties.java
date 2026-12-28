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
package dk.trustworks.essentials.components.boot.autoconfigure.workflows;

import dk.trustworks.essentials.components.workflows.WorkflowName;
import dk.trustworks.essentials.components.workflows.activity.ActivityTokenKeys;
import dk.trustworks.essentials.components.workflows.engine.DeterminismVerification;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.*;

/**
 * {@code essentials.workflows.*}: the settings of {@code EventLogDurableWorkflows.Builder}, with the builder's defaults.
 * The durable workflows starter is active only with {@code essentials.workflows.enabled=true} and the event log
 * ({@code essentials.event-log.enabled=true}).
 * <p>
 * Activity token signing is on by default (design G111): the context refuses to start without a key unless
 * {@code essentials.workflows.activity-tokens.enabled=false}. Secrets are never logged; {@link #toString()} of this
 * class and of {@link ActivityTokens} shows key ids only.
 */
@ConfigurationProperties(prefix = "essentials.workflows")
public class EssentialsDurableWorkflowsProperties {
    /** Value of {@code verify-determinism} that turns the double run on for every workflow type */
    public static final String ALL_TYPES = "*";

    /**
     * Turns the durable workflows starter on. It also needs the event log ({@code essentials.event-log.enabled=true}).
     */
    private boolean enabled;

    /**
     * Fully qualified class names of the workflow definitions to register. Each is instantiated by the starter through
     * its no-argument constructor, never as a Spring bean. Definitions that need constructor arguments are registered
     * by a {@code WorkflowDefinitionRegistrar} bean instead. Each entry is trimmed, and a blank entry (a trailing comma,
     * an empty list item) is skipped.
     */
    private List<String> definitions = new ArrayList<>();

    /**
     * Parallel consumers of each workflow type's queue ({@code wf:<name>}) per application instance. A type can
     * override it with {@code types.<WorkflowName>.parallel-consumers}.
     */
    private int parallelConsumers = 4;

    /**
     * Settings per workflow type, keyed by the workflow type name (all versions of a type share its queue), e.g.
     * {@code essentials.workflows.types.OrderExecution.parallel-consumers=16}. A type not listed uses the global
     * settings; the engine refuses to start with a type listed here that no definition registers.
     */
    private Map<String, TypeSettings> types = new LinkedHashMap<>();

    /**
     * Attempts of one transition that hits a concurrent append before the queue message is redelivered.
     */
    private int maxTransitionAttempts = 3;

    /**
     * Most external and asynchronous activity attempts this application instance runs at once, over every activity
     * type.
     */
    private int maxConcurrentActivities = 256;

    /**
     * How long a claim that found no free activity permit waits before its message is delivered again. The delay is
     * doubled for the message's second wait and again for its third, so a later wait lasts 4 times this value.
     */
    private Duration backpressureDelay = Duration.ofMillis(500);

    /**
     * How long stopping the engine waits for running external and asynchronous attempts to record their results.
     */
    private Duration shutdownGracePeriod = Duration.ofSeconds(30);

    /**
     * Most effects one transition may schedule.
     */
    private int maxScheduledPerTransition = 1000;

    /**
     * Largest payload (input, request, result, signal), in bytes of its JSON, one transition may record.
     */
    private int maxPayloadBytes = 256 * 1024;

    /**
     * Most history entries per generation; past it a transition is refused and the workflow should continue as new.
     */
    private int maxHistoryEvents = 10_000;

    /**
     * History entries between two snapshots; 0 turns snapshots off.
     */
    private int snapshotEvery = 100;

    /**
     * Start even though instances are running on versions this deployment does not register; those instances are
     * then not transitioned and show as VERSION_MISSING.
     */
    private boolean allowMissingVersions;

    /**
     * Workflow type names whose transitions run twice and compare the effects (the determinism check); "*" for every
     * type. Empty by default.
     */
    private List<String> verifyDeterminism = new ArrayList<>();

    /**
     * Name this application instance records on its activity leases; the JVM's runtime name when not set.
     */
    private String workerId;

    private final InstancesView instancesView = new InstancesView();

    /**
     * How often the instances-per-version-and-status gauges are refreshed (only when a MeterRegistry exists).
     */
    private Duration instancesGaugeRefreshInterval = Duration.ofSeconds(30);

    private final ActivityTokens activityTokens = new ActivityTokens();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public List<String> getDefinitions() {
        return definitions;
    }

    public void setDefinitions(List<String> definitions) {
        this.definitions = definitions;
    }

    public int getParallelConsumers() {
        return parallelConsumers;
    }

    public void setParallelConsumers(int parallelConsumers) {
        this.parallelConsumers = parallelConsumers;
    }

    public Map<String, TypeSettings> getTypes() {
        return types;
    }

    public void setTypes(Map<String, TypeSettings> types) {
        this.types = types;
    }

    public int getMaxTransitionAttempts() {
        return maxTransitionAttempts;
    }

    public void setMaxTransitionAttempts(int maxTransitionAttempts) {
        this.maxTransitionAttempts = maxTransitionAttempts;
    }

    public int getMaxConcurrentActivities() {
        return maxConcurrentActivities;
    }

    public void setMaxConcurrentActivities(int maxConcurrentActivities) {
        this.maxConcurrentActivities = maxConcurrentActivities;
    }

    public Duration getBackpressureDelay() {
        return backpressureDelay;
    }

    public void setBackpressureDelay(Duration backpressureDelay) {
        this.backpressureDelay = backpressureDelay;
    }

    public Duration getShutdownGracePeriod() {
        return shutdownGracePeriod;
    }

    public void setShutdownGracePeriod(Duration shutdownGracePeriod) {
        this.shutdownGracePeriod = shutdownGracePeriod;
    }

    public int getMaxScheduledPerTransition() {
        return maxScheduledPerTransition;
    }

    public void setMaxScheduledPerTransition(int maxScheduledPerTransition) {
        this.maxScheduledPerTransition = maxScheduledPerTransition;
    }

    public int getMaxPayloadBytes() {
        return maxPayloadBytes;
    }

    public void setMaxPayloadBytes(int maxPayloadBytes) {
        this.maxPayloadBytes = maxPayloadBytes;
    }

    public int getMaxHistoryEvents() {
        return maxHistoryEvents;
    }

    public void setMaxHistoryEvents(int maxHistoryEvents) {
        this.maxHistoryEvents = maxHistoryEvents;
    }

    public int getSnapshotEvery() {
        return snapshotEvery;
    }

    public void setSnapshotEvery(int snapshotEvery) {
        this.snapshotEvery = snapshotEvery;
    }

    public boolean isAllowMissingVersions() {
        return allowMissingVersions;
    }

    public void setAllowMissingVersions(boolean allowMissingVersions) {
        this.allowMissingVersions = allowMissingVersions;
    }

    public List<String> getVerifyDeterminism() {
        return verifyDeterminism;
    }

    public void setVerifyDeterminism(List<String> verifyDeterminism) {
        this.verifyDeterminism = verifyDeterminism;
    }

    public String getWorkerId() {
        return workerId;
    }

    public void setWorkerId(String workerId) {
        this.workerId = workerId;
    }

    public InstancesView getInstancesView() {
        return instancesView;
    }

    public Duration getInstancesGaugeRefreshInterval() {
        return instancesGaugeRefreshInterval;
    }

    public void setInstancesGaugeRefreshInterval(Duration instancesGaugeRefreshInterval) {
        this.instancesGaugeRefreshInterval = instancesGaugeRefreshInterval;
    }

    public ActivityTokens getActivityTokens() {
        return activityTokens;
    }

    /**
     * @return {@code verify-determinism} as the engine's setting: off when empty, always with {@value #ALL_TYPES}
     */
    public DeterminismVerification toDeterminismVerification() {
        var types = verifyDeterminism.stream().map(String::trim).filter(t -> !t.isEmpty()).toList();
        if (types.isEmpty()) {
            return DeterminismVerification.off();
        }
        if (types.contains(ALL_TYPES)) {
            return DeterminismVerification.always();
        }
        return DeterminismVerification.forTypes(types.stream().map(WorkflowName::of).toArray(WorkflowName[]::new));
    }

    @Override
    public String toString() {
        return "EssentialsDurableWorkflowsProperties{" +
                "enabled=" + enabled +
                ", definitions=" + definitions +
                ", parallelConsumers=" + parallelConsumers +
                ", types=" + types +
                ", maxTransitionAttempts=" + maxTransitionAttempts +
                ", maxConcurrentActivities=" + maxConcurrentActivities +
                ", backpressureDelay=" + backpressureDelay +
                ", shutdownGracePeriod=" + shutdownGracePeriod +
                ", maxScheduledPerTransition=" + maxScheduledPerTransition +
                ", maxPayloadBytes=" + maxPayloadBytes +
                ", maxHistoryEvents=" + maxHistoryEvents +
                ", snapshotEvery=" + snapshotEvery +
                ", allowMissingVersions=" + allowMissingVersions +
                ", verifyDeterminism=" + verifyDeterminism +
                ", workerId=" + workerId +
                ", instancesView=" + instancesView.enabled +
                ", instancesGaugeRefreshInterval=" + instancesGaugeRefreshInterval +
                ", activityTokens=" + activityTokens +
                '}';
    }

    /**
     * {@code essentials.workflows.types.<WorkflowName>.*}: settings of one workflow type that override the global ones.
     */
    public static class TypeSettings {
        /**
         * Parallel consumers of this type's queue ({@code wf:<name>}) per application instance; the global
         * {@code parallel-consumers} when not set.
         */
        private Integer parallelConsumers;

        public Integer getParallelConsumers() {
            return parallelConsumers;
        }

        public void setParallelConsumers(Integer parallelConsumers) {
            this.parallelConsumers = parallelConsumers;
        }

        @Override
        public String toString() {
            return "TypeSettings{parallelConsumers=" + parallelConsumers + '}';
        }
    }

    public static class InstancesView {
        /**
         * Runs the workflow instances view (the wf_instances table behind lists and counts) in this application
         * instance. It is exclusive, so one instance of the application runs it at a time. Turn it off only where
         * another instance runs it: the startup check for missing versions and the upgrade of every instance of a version
         * find instances only through this view.
         */
        private boolean enabled = true;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
    }

    /**
     * {@code essentials.workflows.activity-tokens.*}: the HMAC keys that sign the activity tokens handed to external
     * and asynchronous activities (design G111-G113).
     */
    public static class ActivityTokens {
        /**
         * Signs activity tokens and verifies the tokens given to completeActivity/failActivity. On by default: the
         * context refuses to start without a key unless this is false.
         */
        private boolean enabled = true;

        /**
         * Id of the key in {@code keys} that signs new tokens. May be left out when there is exactly one key.
         */
        private String currentKeyId;

        /**
         * Signing keys by key id (1-32 characters of A-Z, a-z, 0-9, '_' and '-'): each a Base64 (or Base64url) secret
         * of at least 32 bytes, from a secret store. Keys other than the current one still verify the tokens they
         * signed (key rotation).
         */
        private Map<String, String> keys = new LinkedHashMap<>();

        /**
         * Accepts unsigned (wt1) tokens beside signed ones while signing is rolled out. New tokens are signed either
         * way.
         */
        private boolean acceptUnsigned;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getCurrentKeyId() {
            return currentKeyId;
        }

        public void setCurrentKeyId(String currentKeyId) {
            this.currentKeyId = currentKeyId;
        }

        public Map<String, String> getKeys() {
            return keys;
        }

        public void setKeys(Map<String, String> keys) {
            this.keys = keys;
        }

        public boolean isAcceptUnsigned() {
            return acceptUnsigned;
        }

        public void setAcceptUnsigned(boolean acceptUnsigned) {
            this.acceptUnsigned = acceptUnsigned;
        }

        /**
         * @return the keys to sign with, or empty when signing is switched off
         * @throws IllegalStateException when signing is on and no key is configured, or the current key cannot be
         *                               chosen; the message never quotes a secret
         */
        public Optional<ActivityTokenKeys> toActivityTokenKeys() {
            if (!enabled) {
                return Optional.empty();
            }
            if (keys == null || keys.isEmpty()) {
                throw new IllegalStateException("Durable workflows sign activity tokens by default, but no key is configured. Set " +
                                                "essentials.workflows.activity-tokens.keys.<key-id>=<base64 secret of at least " +
                                                ActivityTokenKeys.MIN_SECRET_BYTES + " bytes> (from a secret store) and, with more " +
                                                "than one key, essentials.workflows.activity-tokens.current-key-id; or switch signing " +
                                                "off with essentials.workflows.activity-tokens.enabled=false");
            }
            String current;
            if (currentKeyId == null || currentKeyId.isBlank()) {
                if (keys.size() != 1) {
                    throw new IllegalStateException("essentials.workflows.activity-tokens.current-key-id must name one of the keys " + keys.keySet() +
                                                    " when more than one key is configured");
                }
                current = keys.keySet().iterator().next();
            } else {
                current = currentKeyId.trim();
                if (!keys.containsKey(current)) {
                    throw new IllegalStateException("essentials.workflows.activity-tokens.current-key-id '" + current + "' is not one of the keys " +
                                                    keys.keySet());
                }
            }
            var currentKey = key(current, keys.get(current));
            var previous = keys.entrySet().stream()
                               .filter(e -> !e.getKey().equals(current))
                               .map(e -> key(e.getKey(), e.getValue()))
                               .toList();
            return Optional.of(ActivityTokenKeys.of(currentKey, previous));
        }

        /**
         * Spring Boot leaves a placeholder it cannot resolve in a bound map value as it is, so a key given as
         * {@code ${SOME_ENV_VAR}} without that variable set arrives here as the literal placeholder: name it, rather than
         * report it as a malformed secret
         */
        private static ActivityTokenKeys.Key key(String keyId, String base64Secret) {
            if (base64Secret != null && base64Secret.contains("${")) {
                throw new IllegalStateException("essentials.workflows.activity-tokens.keys." + keyId + " is the unresolved placeholder " +
                                                base64Secret.trim() + ": set the property or environment variable it names");
            }
            return ActivityTokenKeys.Key.ofBase64(keyId, base64Secret);
        }

        /** Key ids only, never a secret */
        @Override
        public String toString() {
            return "ActivityTokens{enabled=" + enabled + ", currentKeyId=" + currentKeyId +
                    ", keyIds=" + (keys == null ? "[]" : keys.keySet()) + ", acceptUnsigned=" + acceptUnsigned + '}';
        }
    }
}
