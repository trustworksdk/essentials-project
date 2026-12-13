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

import java.util.*;

/**
 * Extension point that lets another jar add a view to the admin console without replacing
 * {@link AdminUiController} or depending on the console's markup.
 * <p>
 * Register an implementation as a Spring bean. The console collects every such bean and, for a viewer who holds
 * at least one of the {@link #requiredRoles()} (or {@code essentials_admin}):
 * <ul>
 *     <li>adds a nav entry labelled {@link #navLabel()} under an <em>Extensions</em> group, sorted by
 *     {@link #order()} and then {@link #id()}</li>
 *     <li>adds an empty section the view renders into</li>
 *     <li>links {@link #stylesheetUrls()} after {@code admin.css}, and loads {@link #scriptUrls()} after
 *     {@code admin.js}</li>
 * </ul>
 * A viewer without a required role gets none of it: no nav entry, no section, no script and no stylesheet.
 * <p>
 * The script registers the view in the browser through the stable JavaScript API the console exports:
 * <pre>{@code
 * EssentialsAdmin.registerView('workflows', {
 *     title: 'Workflows',
 *     subtitle: 'Running and stopped workflow instances',
 *     render: async (ctx) => EssentialsAdmin.card('Instances', ...)
 * });
 * }</pre>
 * A contributed script uses only {@code window.EssentialsAdmin}, never the console's internals, globals or DOM ids.
 * <p>
 * <b>Same origin only.</b> Every script and stylesheet URL must be a root-relative path under
 * {@code /essentials-admin/contrib/<id>/}, so the files live in the contributing jar at
 * {@code static/essentials-admin/contrib/<id>/}. This is validated at startup: an absolute URL, a protocol-relative
 * URL, a query string, a fragment or a {@code ..} segment fails the application context.
 * <p>
 * <b>Presentation only.</b> As for the console's own views, role gating only decides what the UI offers. The
 * admin endpoints a view calls must authorize every request themselves.
 */
public interface ContributedAdminView {

    /** Static path every contributed asset must live under, followed by the view's {@link #id()} and a {@code /}. */
    String ASSET_PATH_PREFIX = "/essentials-admin/contrib/";

    /**
     * Unique view id: a lowercase letter followed by up to 63 letters, digits or {@code -}. It names the view in
     * {@code EssentialsAdmin.registerView(id, ...)} and is the folder its assets are served from. It may not be
     * the id of one of the console's own views.
     */
    String id();

    /** Text of the nav entry. Rendered as text, never as markup. */
    String navLabel();

    /**
     * Roles that may see the view: holding any one of them is enough, and {@code essentials_admin} always is.
     * Must not be empty.
     */
    Set<String> requiredRoles();

    /**
     * Script paths, loaded in this order after {@code admin.js}. At least one; each under
     * {@code /essentials-admin/contrib/<id>/} and ending in {@code .js}.
     */
    List<String> scriptUrls();

    /**
     * Stylesheet paths, linked in this order after {@code admin.css}. Each under
     * {@code /essentials-admin/contrib/<id>/} and ending in {@code .css}.
     */
    default List<String> stylesheetUrls() {
        return List.of();
    }

    /** Position among the contributed nav entries; lower comes first, ties are broken by {@link #id()}. */
    default int order() {
        return 0;
    }

    /**
     * Optional named capabilities for the view's own actions, e.g. {@code Map.of("write", Set.of("my_writer"))}.
     * A capability is granted when the viewer holds any of its roles (or {@code essentials_admin}); the browser
     * reads it with {@code ctx.can('write')}. Like the console's own role flags it only hides an action that would
     * be refused; it is not a security boundary. Names follow the {@link #id()} format.
     */
    default Map<String, Set<String>> capabilities() {
        return Map.of();
    }
}
