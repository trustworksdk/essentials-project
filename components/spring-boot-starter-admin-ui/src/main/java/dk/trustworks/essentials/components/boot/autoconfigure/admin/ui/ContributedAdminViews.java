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

package dk.trustworks.essentials.components.boot.autoconfigure.admin.ui;

import dk.trustworks.essentials.shared.security.EssentialsAuthenticatedUser;

import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The validated, ordered set of {@link ContributedAdminView}s, and the per-request projection of the ones a viewer
 * may see. Validation runs once, at construction, so a misconfigured view fails the application context instead of
 * rendering a broken or unsafe console.
 */
public final class ContributedAdminViews {

    /** Ids of the console's own views. A contributed view may not reuse one. */
    static final Set<String> BUILT_IN_VIEW_IDS = Set.of("overview", "locks", "queues", "shardOwnedQueues",
                                                        "eventLogSubscriptions", "scheduler", "subscriptions", "cdc",
                                                        "postgresql", "aggregates", "aggregateLookup", "causation");

    private static final Pattern ID      = Pattern.compile("[a-z][a-zA-Z0-9-]{0,63}");
    /** A path segment that is neither empty, {@code .} nor {@code ..}, and carries no query or fragment. */
    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9._-]*");

    private final List<ContributedAdminView> views;

    /**
     * @param views every contributed view bean, in any order
     * @throws IllegalArgumentException when a view is invalid, or two share an id
     */
    public ContributedAdminViews(Collection<? extends ContributedAdminView> views) {
        requireNonNull(views, "No views provided");
        views.forEach(ContributedAdminViews::validate);
        var duplicates = views.stream()
                              .collect(Collectors.groupingBy(ContributedAdminView::id, Collectors.counting()))
                              .entrySet().stream().filter(e -> e.getValue() > 1).map(Map.Entry::getKey).sorted().toList();
        require(duplicates.isEmpty(), "More than one contributed admin view uses the id(s) %s", duplicates);
        this.views = views.stream()
                          .sorted(Comparator.comparingInt(ContributedAdminView::order).thenComparing(ContributedAdminView::id))
                          .map(ContributedAdminView.class::cast)
                          .toList();
    }

    public static ContributedAdminViews none() {
        return new ContributedAdminViews(List.of());
    }

    /** Every contributed view, in nav order. */
    public List<ContributedAdminView> all() {
        return views;
    }

    /** The views {@code user} may see, in nav order, each with the capabilities granted to {@code user}. */
    public List<VisibleView> visibleTo(EssentialsAuthenticatedUser user) {
        requireNonNull(user, "No user provided");
        var admin = user.hasAdminRole();
        return views.stream()
                    .filter(v -> admin || v.requiredRoles().stream().anyMatch(user::hasRole))
                    .map(v -> new VisibleView(v.id(), v.navLabel(), v.scriptUrls(), v.stylesheetUrls(),
                                              v.capabilities().entrySet().stream()
                                               .filter(c -> admin || c.getValue().stream().anyMatch(user::hasRole))
                                               .map(Map.Entry::getKey)
                                               .sorted()
                                               .collect(Collectors.joining(" "))))
                    .toList();
    }

    /**
     * What the template renders for one view the viewer may see.
     *
     * @param grantedCapabilities space-separated names of the capabilities granted to the viewer
     */
    public record VisibleView(String id, String navLabel, List<String> scriptUrls, List<String> stylesheetUrls,
                              String grantedCapabilities) {
    }

    static void validate(ContributedAdminView view) {
        requireNonNull(view, "No contributed admin view provided");
        var id = view.id();
        require(id != null && ID.matcher(id).matches(),
                "Contributed admin view id '%s' (%s) must match %s", id, view.getClass().getName(), ID.pattern());
        require(!BUILT_IN_VIEW_IDS.contains(id), "Contributed admin view id '%s' is the id of a built-in view", id);
        require(view.navLabel() != null && !view.navLabel().isBlank(), "Contributed admin view '%s' has no navLabel", id);
        require(isNonBlankRoleSet(view.requiredRoles()),
                "Contributed admin view '%s' must name at least one required role, and no blank one", id);
        require(view.scriptUrls() != null && !view.scriptUrls().isEmpty(), "Contributed admin view '%s' has no scriptUrls", id);
        view.scriptUrls().forEach(url -> validateAssetPath(id, url, ".js"));
        require(view.stylesheetUrls() != null, "Contributed admin view '%s' returned null stylesheetUrls", id);
        view.stylesheetUrls().forEach(url -> validateAssetPath(id, url, ".css"));
        require(view.capabilities() != null, "Contributed admin view '%s' returned null capabilities", id);
        view.capabilities().forEach((name, roles) -> {
            require(name != null && ID.matcher(name).matches(),
                    "Contributed admin view '%s' capability '%s' must match %s", id, name, ID.pattern());
            require(isNonBlankRoleSet(roles),
                    "Contributed admin view '%s' capability '%s' must name at least one role, and no blank one", id, name);
        });
    }

    private static boolean isNonBlankRoleSet(Set<String> roles) {
        return roles != null && !roles.isEmpty() && roles.stream().noneMatch(r -> r == null || r.isBlank());
    }

    private static void validateAssetPath(String id, String url, String extension) {
        var prefix = ContributedAdminView.ASSET_PATH_PREFIX + id + "/";
        var ok = url != null && url.startsWith(prefix) && url.endsWith(extension)
                && Arrays.stream(url.substring(prefix.length()).split("/", -1)).allMatch(s -> SEGMENT.matcher(s).matches());
        require(ok, "Contributed admin view '%s' asset '%s' must be a same-origin path under %s ending in %s, "
                    + "with no query, fragment, empty, '.' or '..' segment", id, url, prefix, extension);
    }

    private static void require(boolean condition, String message, Object... args) {
        if (!condition) {
            throw new IllegalArgumentException(String.format(message, args));
        }
    }
}
