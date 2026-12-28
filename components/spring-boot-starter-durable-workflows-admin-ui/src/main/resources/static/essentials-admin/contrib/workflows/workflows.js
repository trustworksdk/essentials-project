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

/*
 * Workflows view of the Essentials admin console (unreleased module spring-boot-starter-durable-workflows-admin-ui).
 *
 * Vanilla JavaScript, no framework, no bundler, no npm. A contributed view (WorkflowsAdminView): the console renders
 * its nav entry and section only for a viewer with essentials_workflow_reader, loads this file after admin.js, and
 * this file registers the view through window.EssentialsAdmin. It uses nothing else of the console: no globals, no
 * DOM ids of the console's markup. The only ids used here are this view's own (wf*). Listeners hang off ctx.host.
 *
 * Every byte of data comes from the durable workflows admin API and is escaped with esc() before it reaches the HTML.
 * WorkflowsUiContractParityTest checks every operation below (method and path) against the module's OpenAPI fragment,
 * in both directions, and each query parameter name against its operation's: so each path must appear literally in an
 * api(...) call, with method: '...' in the call's options for anything but GET.
 */
'use strict';

(() => {
    const { registerView, api, esc, nil, num, ts, badge, card, table, tile, errorState, openDialog } = window.EssentialsAdmin;

    const READER = 'essentials_workflow_reader';
    const WRITER = 'essentials_workflow_writer';
    const STATUSES = ['RUNNING', 'WAITING_TIMER', 'WAITING_SIGNAL', 'CANCELLING', 'COMPLETED', 'FAILED', 'TERMINATED', 'DIVERGED', 'VERSION_MISSING'];
    const ENDED = new Set(['COMPLETED', 'FAILED', 'TERMINATED']);

    /* ── State ────────────────────────────────────────────────────────────────────────────── */
    const wf = {
        type: '', version: '', statuses: new Set(), offset: 0, limit: 25,
        types: [],                // the type names the running-per-version count lists: the Type dropdowns' options
        versions: {},             // per type name, the versions that count lists (every registered one)
        upgrades: null,           // the registered upgrades (GET /workflows/upgrades); null when they could not be loaded
        selected: null,           // { type, workflowId }
        timelineOffset: null,     // the first timeline entry of the detail's page; null for the last page, the newest entries
        flash: null,              // { kind, text } after an action
        shadow: { type: '', version: '', workflowId: '', input: '', stubs: '[]', signals: '[]', mode: 'STRICT', startingAt: '',
                  result: null, resultVersion: null, error: null }   // resultVersion: the version the run behind result asked for
    };
    /* Timeline entries per page of the instance detail. The Flow card draws from the same page. */
    const TIMELINE_PAGE = 200;
    /* The shadow form's fields and the wf.shadow property each is kept in */
    const SHADOW_FIELDS = { wfShType: 'type', wfShVersion: 'version', wfShId: 'workflowId', wfShMode: 'mode', wfShStart: 'startingAt',
                            wfShInput: 'input', wfShStubs: 'stubs', wfShSignals: 'signals' };
    /* The context of the latest render: its host, the viewer's capabilities, and refresh. */
    let ctx = null;
    const refresh = () => ctx?.refresh();
    const canWrite = () => !!ctx?.can('write');

    const statusBadge = (s) => {
        const kind = { RUNNING: 'good', WAITING_TIMER: 'neutral', WAITING_SIGNAL: 'neutral', CANCELLING: 'warning',
                       COMPLETED: 'good', FAILED: 'critical', TERMINATED: 'serious', DIVERGED: 'critical',
                       VERSION_MISSING: 'serious' }[s] ?? 'neutral';
        return badge(kind, String(s ?? 'UNKNOWN'));
    };
    const enc = encodeURIComponent;
    const json = (v) => esc(JSON.stringify(v, null, 2));
    /* ── Help: what each upgrade and shadow control does, opened from a "?" button as a dialog ─── */
    const HELP = {
        check: {
            title: 'Check upgrade: a dry run of Upgrade all',
            body: `<p>Answers "if I pressed <strong>Upgrade all</strong> now, what would happen to each instance?" without changing anything.</p>
              <p>For every running instance of this version it takes a copy of the instance's history, applies the upgrade registered
                 from this version to the target version (its step renames and payload conversions) and replays the copy against the
                 target version's definition, in memory. The real upgrade judges the replay the same way, but it also applies the engine's limits
                 (such as the most entries a history may hold and the largest payload), which this check does not.</p>
              <p>Each request examines a limited number of instances, in workflow id order. While more are left, the result says so and
                 <strong>Continue checking</strong> examines the next ones; the counts add up over the requests.</p>
              <p>The result sorts the instances into three lists. Each shows only the first ids of the last request; its heading and the
                 counts say how many there are:</p>
              <ul><li><strong>Would be upgraded</strong>: the history replays against the target version. Upgrade all can still refuse such an
                      instance when its upgrade would break an engine limit.</li>
                  <li><strong>Would be refused</strong>, with the reason: for example the target version takes a different step than the
                      instance already recorded, so its history no longer fits. A refused instance would stay on its version and keep running there.</li>
                  <li><strong>Retry later</strong>: an activity of the instance is running right now. The upgrade waits for it; run it again shortly.</li></ul>
              <p>The upgrade it applies is the one shown in the <strong>Upgrades to</strong> column of this version's row: press it to see
                 its step renames, dropped steps and payload conversions.</p>
              <p>Nothing is written: no history, no status, no messages. It needs only the reader role.</p>
              <p>It is a snapshot. An instance that moves on after the check is judged again when the real upgrade runs.</p>`
        },
        upgradeAll: {
            title: 'Upgrade all: move every running instance to another version',
            body: `<p>Moves every running instance of this version to the target version, one instance at a time, through the upgrade
                 registered between the two versions.</p>
              <p>Each request upgrades a limited number of instances, in workflow id order. While more are left, the result says so and
                 <strong>Continue upgrading</strong> takes the next ones. If you stop, the rest stay on this version.</p>
              <ul><li>An instance whose history replays against the target version is <strong>upgraded</strong>: its timeline gets a
                      <span class="mono">WorkflowUpgraded</span> entry, and from then on it follows the target version's steps, its
                      pending timers and steps under the new names.</li>
                  <li>An instance whose history does not replay is <strong>refused</strong>. It is left untouched on its old version and keeps running there.
                      The same goes for one whose upgrade would break an engine limit or whose history cannot be read.</li>
                  <li>An instance with an activity running right now, or whose upgrade failed for a reason that may pass (the database, for
                      example), is listed under <strong>try again later</strong>. Run Upgrade all again to pick it up.</li></ul>
              <p>The registered upgrade is shown in the <strong>Upgrades to</strong> column of this version's row: press it to see exactly
                 which steps it renames or drops and which payloads it converts. Without one, Upgrade all is rejected.</p>
              <p>Instances that have already stopped (completed, failed, terminated) are not touched. Neither is the version new instances
                 start on: that is the application's setting.</p>
              <p>There is no undo: the console has no downgrade. Run <strong>Check upgrade</strong> first to see the outcome without
                 changing anything. Needs the writer role, and you confirm by typing <span class="mono">type@version</span>.</p>`
        },
        shadow: {
            title: 'Shadow run: try a workflow definition without running it for real',
            body: `<p>Runs a workflow definition in memory: the same code the engine runs, but nothing is written, no activity runs and
                 no message is sent. Use it to see what a definition would do before trusting it with real instances.</p>
              <p><strong>Two kinds of shadow</strong></p>
              <ul><li><strong>New instance</strong>: leave <em>Workflow id</em> empty and give the start <em>Input</em> as JSON. The shadow
                      starts a fresh instance from that input.</li>
                  <li><strong>Live instance</strong>: give the <em>Workflow id</em> of an existing instance (in the Instances list, or press
                      <em>Shadow run…</em> in an instance's detail). The shadow replays its recorded history, then carries on from where it
                      is now. With a <em>Version</em> other than the instance's own, it first applies the registered upgrade, previewing
                      what an upgrade would do to this instance.</li></ul>
              <p><strong>What stands in for the real world</strong></p>
              <ul><li><em>Stubs</em> are the results activities return, matched by request type. No activity is ever really called.</li>
                  <li><em>Mode</em>: <strong>STRICT</strong> stops at the first activity that has no stub, so you script every result;
                      <strong>LENIENT</strong> completes it with a placeholder and lists it under <em>unstubbed</em>, which is enough for a quick look.</li>
                  <li><em>Signals</em> are delivered at a time after the shadow's start, for example <span class="mono">PT5M</span> for five minutes later.</li>
                  <li>Time is virtual: timers do not wait. When nothing else is left to do, the clock jumps to the next timer.</li></ul>
              <p><strong>The result</strong> shows the outcome (completed, waiting, or diverged, meaning the history no longer fits the definition),
                 how much history replayed, which activities had no stub, and a trace of every step.</p>`
        },
        startingAt: {
            title: 'Clock start (live instance only)',
            body: `<p>A shadow keeps its own, virtual clock. For a live instance that clock starts by default at the time of the instance's
                 last history entry, the moment it last did something.</p>
              <p>Set a later time to continue the instance as if it picked up again then, for example after an outage:</p>
              <ul><li>a timer that is due by then fires as soon as the shadow starts;</li>
                  <li>the delays of the <em>Signals</em> count from this time.</li></ul>
              <p>It cannot be earlier than the last history entry. The time is in your browser's time zone. Most of the time, leave it empty.</p>`
        }
    };
    const helpButton = (topic) => `<button type="button" class="btn btn-sm wf-help" data-wf-help="${topic}" aria-label="${esc(HELP[topic].title)}"
                                     title="What does this do?">?</button>`;
    const openHelp = (topic) => openDialog({ title: HELP[topic].title, body: `<div class="wf-help-body">${HELP[topic].body}</div>`, confirmLabel: 'Close', danger: false });

    /* A Type dropdown: the known types, plus the current value when it is not among them (a type typed before, or one
       the store no longer lists), so a re-render never drops a choice. */
    const typeSelect = (id, value, anyLabel) => {
        const names = value && !wf.types.includes(value) ? [value, ...wf.types] : wf.types;
        return `<select id="${id}">${anyLabel != null ? `<option value="" ${value ? '' : 'selected'}>${esc(anyLabel)}</option>` : ''}${
            names.map((n) => `<option value="${esc(n)}" ${n === value ? 'selected' : ''}>${esc(n)}</option>`).join('')}</select>`;
    };
    const writeAttrs = (applicable, why) => (!canWrite() ? `disabled title="Requires ${WRITER}"`
                                                         : applicable ? '' : `disabled title="${esc(why)}"`);

    /* ── View ─────────────────────────────────────────────────────────────────────────────── */
    registerView('workflows', {
        title: 'Workflows',
        subtitle: 'Durable workflow instances, their history, operator actions and shadow runs',
        render: async (context) => {
            ctx = context;
            bind(context.host);
            /* The three cards call independent endpoints: start them together so a render waits for the slowest
               call, not for the sum. Each card turns a failed API call into an error card, so a failed call does not
               reject Promise.all. */
            const [counts, instances, detail] = await Promise.all([
                countsCard(), instancesCard(), wf.selected ? detailCard() : '']);
            return `${toolbar()}
              ${counts}
              ${instances}
              ${detail}
              ${shadowCard()}`;
        }
    });

    function toolbar() {
        return `<div class="toolbar">
          <label>Type ${typeSelect('wfType', wf.type, 'any')}</label>
          <label>Version <input type="number" id="wfVersion" class="wf-version" value="${esc(wf.version)}" placeholder="any" min="1" style="width:6em"
                 ${wf.type ? '' : 'disabled title="Choose a type first"'}></label>
          <div class="wf-chips" role="group" aria-label="Status filter">${STATUSES.map((s) =>
            `<button class="chip wf-chip" data-wf-status="${s}" aria-pressed="${wf.statuses.has(s)}">${esc(s)}</button>`).join('')}</div>
          <button class="btn btn-sm" data-wf-apply>Apply</button>
          ${wf.type || wf.version || wf.statuses.size ? '<button class="btn btn-sm" data-wf-clear>Clear</button>' : ''}
        </div>`;
    }

    /* ── Registered upgrades: code in the application, shown read-only ───────────────────────── */
    const upgradesFrom = (type, version) => (wf.upgrades ?? []).filter((u) => u.type === type && u.fromVersion === Number(version));
    const simpleName = (className) => String(className ?? '').split('.').pop();
    const plural = (n, one, many) => `${num(n)} ${n === 1 ? one : many}`;
    const upgradeLabel = (u) => {
        const renames = Object.keys(u.renamed ?? {}).length;
        const drops = (u.dropped ?? []).length;
        const parts = [renames ? plural(renames, 'rename', 'renames') : '', drops ? plural(drops, 'drop', 'drops') : ''].filter(Boolean);
        return `v${num(u.toVersion)} · ${parts.length ? parts.join(', ') : 'no changes'}${(u.payloadConversions ?? []).length ? ' · payloads converted' : ''}`;
    };
    /* One line per upgrade registered from a version, for the Check upgrade and Upgrade all dialogs */
    const registeredUpgradeNote = (type, version, what) => {
        if (wf.upgrades == null) return '';
        const from = upgradesFrom(type, version);
        if (!from.length) {
            return `<p class="wf-upgrade-note">No upgrade is registered from this version, so ${esc(what)} is rejected for any To version.</p>`;
        }
        return `<p class="wf-upgrade-note">${from.map((u) => {
            const renamed = Object.entries(u.renamed ?? {}).map(([a, b]) => `${esc(a)} → ${esc(b)}`).join(', ');
            const dropped = (u.dropped ?? []).map(esc).join(', ');
            return `Registered upgrade: v${num(u.fromVersion)} → v${num(u.toVersion)} by <span class="mono">${esc(simpleName(u.upgradeClass))}</span>` +
                   (renamed ? `, renames ${renamed}` : '') + (dropped ? `, drops ${dropped}` : '') +
                   ((u.payloadConversions ?? []).length ? `, converts ${plural(u.payloadConversions.length, 'payload type', 'payload types')}` : '') +
                   (!renamed && !dropped && !(u.payloadConversions ?? []).length ? ', no step or payload changes' : '');
        }).join('<br>')}<br>${from.length === 1 ? `A To version other than v${num(from[0].toVersion)} is rejected.` : 'Any other To version is rejected.'}</p>`;
    };
    function openUpgradeInfo(type, fromVersion, toVersion) {
        const u = (wf.upgrades ?? []).find((x) => x.type === type && x.fromVersion === Number(fromVersion) && x.toVersion === Number(toVersion));
        if (!u) return;
        const renamed = Object.entries(u.renamed ?? {});
        const list = (items, none) => items.length ? `<ul>${items.map((it) => `<li class="mono">${esc(it)}</li>`).join('')}</ul>` : `<p>${nil('none')}: ${esc(none)}</p>`;
        openDialog({
            title: `Upgrade of ${type}: v${u.fromVersion} → v${u.toVersion}`, confirmLabel: 'Close', danger: false,
            body: `<div class="wf-upgrade-info">
                <p><code class="mono">${esc(u.type)}</code> v${num(u.fromVersion)} → v${num(u.toVersion)}, by
                   <span class="mono">${esc(u.upgradeClass)}</span></p>
                <h4>Renamed steps</h4>
                ${renamed.length ? table([{ label: 'From' }, { label: 'To' }],
                    renamed.map(([a, b]) => `<tr><td class="mono">${esc(a)}</td><td class="mono">${esc(b)}</td></tr>`), { empty: 'none' })
                                 : `<p>${nil('none')}: no step is renamed.</p>`}
                <p class="wf-upgrade-hint">A timer with the same name as a renamed or dropped step is renamed or dropped with it.</p>
                <h4>Dropped steps</h4>
                ${list(u.dropped ?? [], 'no step is dropped.')}
                <h4>Payload conversions</h4>
                ${list(u.payloadConversions ?? [], 'no payload is converted.')}
                <p>Check upgrade and Upgrade all apply exactly this; it is code in the application, shown here read-only.</p>
              </div>`
        });
    }

    async function countsCard() {
        let counts;
        try {
            /* Unfiltered: the rows also feed the Type dropdowns, so they list every type, not just the chosen one.
               The registered upgrades load alongside; a failure of them only leaves out the Upgrades to column. */
            const [c, upgrades] = await Promise.all([api(`/workflows/running-per-version`), api(`/workflows/upgrades`).catch(() => null)]);
            counts = c;
            wf.upgrades = Array.isArray(upgrades) ? upgrades : null;
        } catch (err) {
            return card('Running per version', errorState(err, READER));
        }
        const withUpgrades = wf.upgrades != null;
        const upgradesCell = (c) => {
            if (!withUpgrades) return '';
            const from = upgradesFrom(c.type, c.version);
            return `<td>${from.length ? from.map((u) => `<button type="button" class="btn btn-sm wf-upgrade-link" data-wf-upgrade-info
                 data-type="${esc(u.type)}" data-from="${esc(u.fromVersion)}" data-to="${esc(u.toVersion)}"
                 title="Show what this upgrade renames, drops and converts">${esc(upgradeLabel(u))}</button>`).join(' ') : nil('none')}</td>`;
        };
        wf.types = [...new Set(counts.map((c) => c.type))];
        wf.versions = {};
        counts.forEach((c) => (wf.versions[c.type] ??= []).push(c.version));
        const rows = counts.filter((c) => !wf.type || c.type === wf.type).map((c) => `<tr>
            <td class="mono">${esc(c.type)}</td><td class="num">${num(c.version)}</td><td class="num">${num(c.running)}</td>
            ${upgradesCell(c)}
            <td><button class="btn btn-sm" data-wf-check-upgrade data-type="${esc(c.type)}" data-version="${esc(c.version)}"
                 ${c.running > 0 ? 'title="Dry run: reports what Upgrade all would do, changes nothing"' : 'disabled title="Nothing running on this version"'}>Check upgrade…</button>
              <button class="btn btn-sm" data-wf-upgrade-all data-type="${esc(c.type)}" data-version="${esc(c.version)}"
                 ${writeAttrs(c.running > 0, 'Nothing running on this version')}>Upgrade all…</button></td></tr>`);
        return card('Running per version',
            `<div class="wf-card-help">Check upgrade… shows what an upgrade would do, changing nothing ${helpButton('check')}
               · Upgrade all… moves the running instances to another version ${helpButton('upgradeAll')}</div>` +
            table([{ label: 'Type' }, { label: 'Version', num: true }, { label: 'Running', num: true },
                   ...(withUpgrades ? [{ label: 'Upgrades to' }] : []), { label: '', width: '260px' }], rows,
                  { empty: 'No workflow types registered' }),
            'GET /workflows/running-per-version', true);
    }

    async function instancesCard() {
        const status = [...wf.statuses].map((s) => `&status=${enc(s)}`).join('');
        const load = () => api(`/workflows/instances?type=${enc(wf.type)}&version=${enc(wf.version)}&offset=${wf.offset}&limit=${wf.limit}${status}`);
        let page;
        try {
            page = await load();
            /* The page is past the end (instances left the filter since the offset was set): step back to the
               last page that has instances and fetch once more. */
            if (page.instances.length === 0 && page.offset > 0 && page.total > 0) {
                wf.offset = Math.max(0, Math.floor((page.total - 1) / wf.limit) * wf.limit);
                page = await load();
            }
        } catch (err) {
            return card('Instances', errorState(err, READER));
        }
        const rows = page.instances.map((i) => {
            const selected = wf.selected && wf.selected.type === i.type && wf.selected.workflowId === i.workflowId;
            /* The workflow id is a real button, so the keyboard reaches the detail (Enter and Space activate it);
               a click anywhere else on the row opens the same instance. */
            return `<tr class="${selected ? 'is-selected' : ''}" style="cursor:pointer">
              <td class="mono">${esc(i.type)}</td><td class="num">${num(i.version)}</td>
              <td class="mono truncate" title="${esc(i.workflowId)}"><button class="link wf-select" data-wf-select data-type="${esc(i.type)}" data-id="${esc(i.workflowId)}"
                aria-pressed="${!!selected}">${esc(i.workflowId)}</button></td>
              <td>${statusBadge(i.status)}</td>
              <td class="mono">${i.currentStep ? esc(i.currentStep) : nil()}</td><td class="num">${num(i.attempt)}</td>
              <td class="truncate" title="${esc(i.lastError ?? '')}">${i.lastError ? esc(i.lastError) : nil()}</td>
              <td>${ts(i.nextTimer)}</td><td>${ts(i.updatedAt)}</td></tr>`;
        });
        const shown = page.instances.length;
        const from = shown === 0 ? 0 : page.offset + 1;
        const to = shown === 0 ? 0 : page.offset + shown;
        const pager = `<div class="pager">
            <span>${num(from)}–${num(to)} of ${num(page.total)}</span>
            <button class="btn btn-sm" data-wf-page="-1" ${page.offset > 0 ? '' : 'disabled'}>Previous</button>
            <button class="btn btn-sm" data-wf-page="1" ${shown > 0 && to < page.total ? '' : 'disabled'}>Next</button></div>`;
        return card('Instances',
            table([{ label: 'Type' }, { label: 'Version', num: true }, { label: 'Workflow id' }, { label: 'Status' },
                   { label: 'Current step' }, { label: 'Attempt', num: true }, { label: 'Last error' }, { label: 'Next timer' },
                   { label: 'Updated' }], rows, { empty: 'No instances match the filters' }) + pager,
            'GET /workflows/instances', true);
    }

    /* What Retry queues again: the open steps (the first is currentStep) and the pending timers. */
    const hasOpenWork = (i) => !!i.currentStep || !!i.nextTimer;

    /* The instance's dead-lettered queue messages. The history, and so the status, shows nothing of them. */
    function deadLetterBanner(i, dead) {
        const banner = (kind, title, body) => `<div class="banner banner-${kind}"><span aria-hidden="true">▲</span><div><strong>${title}</strong><br>${body}</div></div>`;
        if (!dead) {
            return banner('warning', 'Dead letters unknown', `The dead letters of queue <span class="mono">wf:${esc(i.type)}</span> could not be read; the server log names the exception, and its message and stack trace at DEBUG.`);
        }
        const more = `Queue <span class="mono">wf:${esc(i.type)}</span> holds more dead letters than were examined, so there may be more of this instance.`;
        if (!dead.count) {
            return dead.truncated ? banner('warning', 'No dead letter found, but not all were examined', more) : '';
        }
        let next = `Fix the cause first (deploy a fix or raise the limit), then press <em>Retry step now</em>: it queues the open steps and pending timers again.`;
        if (ENDED.has(i.status)) {
            next = 'The instance has ended and waits for none of them.';
        } else if (i.status === 'DIVERGED') {
            next = 'The instance has diverged: deploy a definition that replays its history, then press <em>Resume</em>.';
        } else if (!hasOpenWork(i)) {
            next = 'The instance has no open step or pending timer, so it waits for none of them.';
        }
        const error = dead.lastError
            ? `<details class="wf-payload"><summary><span class="mono">${esc(dead.lastErrorType ?? 'last error')}</span></summary><pre class="code wf-pre">${esc(dead.lastError)}</pre></details>`
            : dead.lastErrorType ? `<br>Last error: <span class="mono">${esc(dead.lastErrorType)}</span>` : '';
        return banner(ENDED.has(i.status) ? 'warning' : 'critical', `${num(dead.count)} dead-lettered message${dead.count === 1 ? '' : 's'}`,
            `The queue gave up on work of this instance; the status does not show it. ${next}
             A dead letter stays counted until it is resurrected or deleted in queue <span class="mono">wf:${esc(i.type)}</span>, also when its work has been done since.
             ${dead.truncated ? more : ''}${error}`);
    }

    async function detailCard() {
        const { type, workflowId } = wf.selected;
        /* The flash belongs to this render of this instance: read and clear it before the load, so a failed load
           cannot carry it over to the next instance opened. */
        const flashed = wf.flash;
        wf.flash = null;
        const flash = flashed ? `<div class="banner banner-${flashed.kind === 'info' ? 'info' : 'warning'}"><span aria-hidden="true">${flashed.kind === 'info' ? '●' : '▲'}</span>
            <div>${esc(flashed.text)}</div></div>` : '';
        const close = '<div class="toolbar"><div class="spacer"></div><button class="btn btn-sm" data-wf-close>Close</button></div>';
        const load = () => api(`/workflows/instances/${enc(type)}/${enc(workflowId)}?offset=${wf.timelineOffset ?? ''}&limit=${TIMELINE_PAGE}`);
        let detail;
        try {
            detail = await load();
            /* The page is past the end (the instance continued as new, so its history starts over): show the last page. */
            if (detail.timeline.length === 0 && detail.timelineTotal > 0) {
                wf.timelineOffset = null;
                detail = await load();
            }
        } catch (err) {
            /* card() escapes its title */
            return DETAIL_ANCHOR + card(`Instance ${workflowId}`, `${close}${flash}${errorState(err, READER)}`);
        }
        const i = detail.instance;
        const ended = ENDED.has(i.status);
        /* A diverged instance has stopped too, but the engine still resumes and upgrades it. */
        const diverged = i.status === 'DIVERGED';
        const stopped = ended || diverged;
        const divergedWhy = 'The instance has diverged: resume or upgrade it';
        const stoppedWhy = diverged ? divergedWhy : 'The instance has ended';

        const actions = `<div class="toolbar wf-actions" data-type="${esc(i.type)}" data-id="${esc(i.workflowId)}" data-version="${esc(i.version)}">
            <button class="btn btn-sm" data-wf-action="signal" ${writeAttrs(!stopped, stoppedWhy)}>Signal…</button>
            <button class="btn btn-sm" data-wf-action="retry" ${writeAttrs(!stopped && hasOpenWork(i), diverged ? divergedWhy : 'No open step or pending timer to queue again')}>Retry step now</button>
            <button class="btn btn-sm" data-wf-action="resume" ${writeAttrs(diverged,'Only a diverged instance resumes')}>Resume</button>
            <button class="btn btn-sm" data-wf-action="upgrade" ${writeAttrs(!ended, 'The instance has ended')}>Upgrade…</button>
            <button class="btn btn-sm" data-wf-shadow-this title="Fill in the shadow run below for this instance, under the newest version when there is one">Shadow run…</button>
            <div class="spacer"></div>
            <button class="btn btn-sm btn-danger" data-wf-action="cancel" ${writeAttrs(!stopped, stoppedWhy)}>Cancel…</button>
            <button class="btn btn-sm btn-danger" data-wf-action="terminate" ${writeAttrs(!stopped, stoppedWhy)}>Terminate…</button>
          </div>`;

        const summary = `<div class="kpi-row">
            ${tile('Status', statusBadge(i.status), `version ${esc(i.version)} · generation ${esc(i.generation)}`, i.status === 'FAILED' || i.status === 'DIVERGED')}
            ${tile('Current step', i.currentStep ? `<span class="mono">${esc(i.currentStep)}</span>` : nil(), `attempt ${esc(i.attempt)}`)}
            ${tile('Next timer', ts(i.nextTimer), i.businessKey ? `business key <span class="mono">${esc(i.businessKey)}</span>` : '')}
            ${tile('Started', ts(i.startedAt), `updated ${ts(i.updatedAt)}`)}
          </div>
          ${i.lastError ? `<div class="banner banner-critical"><span aria-hidden="true">■</span><div><strong>Last error</strong><br>
             <span class="mono">${esc(i.lastError)}</span></div></div>` : ''}
          ${deadLetterBanner(i, detail.deadLetters)}`;

        const stepRows = detail.steps.flatMap((s) => {
            const current = s.step === i.currentStep && s.state !== 'DROPPED';
            const head = `<tr class="${current ? 'wf-current' : ''}">
                <td class="mono">${esc(s.step)}${current ? ' <span class="chip">current</span>' : ''}${s.scheduledAs
                    ? `<br><span class="wf-flow-sub">scheduled as ${esc(s.scheduledAs)}</span>` : ''}</td>
                <td class="mono">${s.activityType ? esc(s.activityType) : nil()}</td><td>${esc(s.state)}</td>
                <td>${ts(s.scheduledAt)}</td><td class="num">${num(s.attempts.length)}</td></tr>`;
            const attempts = s.attempts.map((a) => `<tr class="wf-attempt">
                <td colspan="5"><span class="mono">#${esc(a.attempt)}</span> · started ${ts(a.startedAt)}
                  ${a.worker ? ` · worker <span class="mono">${esc(a.worker)}</span>` : ''}
                  · ${a.outcome ? esc(a.outcome) : nil('in flight')}
                  ${a.error ? `<br><span class="mono wf-error">${esc(a.error)}</span>` : ''}
                  ${a.nextAttempt ? `<br>next attempt ${ts(a.nextAttempt)}` : ''}</td></tr>`);
            return [head, ...attempts];
        });

        const timelineRows = detail.timeline.map((e) => `<tr>
            <td class="num">${num(e.position)}</td><td>${ts(e.at)}</td>
            <td><span class="chip wf-kind-${esc(String(e.kind).toLowerCase())}">${esc(e.kind)}</span></td>
            <td class="mono">${esc(e.event)}</td><td class="mono">${e.step ? esc(e.step) : nil()}</td>
            <td class="num">${e.attempt == null ? nil() : num(e.attempt)}</td>
            <td>${e.summary ? esc(e.summary) : nil()}${payload(e)}</td></tr>`);

        return DETAIL_ANCHOR + card(`Instance ${i.workflowId}`, `${close}${flash}${actions}${summary}`, 'GET /workflows/instances/{type}/{workflowId}')
            + flowCard(detail)
            + card('Steps and attempts',
                   table([{ label: 'Step' }, { label: 'Activity' }, { label: 'State' }, { label: 'Scheduled' }, { label: 'Attempts', num: true }],
                         stepRows, { empty: 'No steps scheduled' }), null, true)
            + card('Timeline · facts, effects and engine records',
                   table([{ label: '#', num: true }, { label: 'At' }, { label: 'Kind' }, { label: 'Record' }, { label: 'Step' },
                          { label: 'Attempt', num: true }, { label: 'Summary' }], timelineRows, { empty: 'No history' }) + timelinePager(detail), null, true);
    }

    /* Which entries of the whole timeline the page holds, by the position its # column shows (from 0): #200–#399 of 1000 */
    const timelineRange = (detail) => `#${num(detail.timelineOffset)}–#${num(detail.timelineOffset + detail.timeline.length - 1)} of ${num(detail.timelineTotal)}`;

    /* Nothing when one page holds the whole timeline. Newest goes back to the last page, which follows the history on a refresh. */
    function timelinePager(detail) {
        const { timelineOffset: offset, timelineTotal: total, timelineLimit: limit } = detail;
        const next = offset + detail.timeline.length;
        if (offset === 0 && next >= total) return '';
        return `<div class="pager">
            <span>Entries ${timelineRange(detail)}</span>
            <button class="btn btn-sm" data-wf-timeline="${Math.max(0, offset - limit)}" ${offset > 0 ? '' : 'disabled'}>Previous</button>
            <button class="btn btn-sm" data-wf-timeline="${next}" ${next < total ? '' : 'disabled'}>Next</button>
            <button class="btn btn-sm" data-wf-timeline="" ${next < total ? '' : 'disabled'}>Newest</button></div>`;
    }

    /* ── Flow ─────────────────────────────────────────────────────────────────────────────────
       The instance's path, drawn from the page of the timeline shown below it and the steps, both already returned by the detail call: one
       column per transition, left to right. A column's head is the fact that triggered it; below it is what that
       transition decided (steps with their state now, timers, the end). An engine record that changes the course of
       the instance (an upgrade, a divergence, a resume, a termination, an engine failure) gets a column of its own.
       Attempts and ignored facts stay in the tables below. A definition is code, so this is the path taken, never
       the branches not taken. */
    const FLOW_MARKERS = { WorkflowUpgraded: 'upgraded', WorkflowDiverged: 'diverged', WorkflowResumed: 'resumed',
                           WorkflowTerminated: 'terminated', WorkflowFailed: 'failed' };
    const FLOW_MAX_COLUMNS = 60;

    function flowColumns(timeline) {
        const columns = [];
        let column = null;
        for (const e of timeline) {
            if (e.kind === 'FACT') {
                column = { head: e, marker: null, items: [] };
                columns.push(column);
            } else if (e.kind === 'EFFECT') {
                if (!column) {
                    column = { head: null, marker: null, items: [] };
                    columns.push(column);
                }
                column.items.push(e);
            } else if (FLOW_MARKERS[e.event]) {
                /* effects after it (a diverged instance's re-decided ones) belong to it */
                column = { head: e, marker: FLOW_MARKERS[e.event], items: [] };
                columns.push(column);
            }
        }
        return columns;
    }

    const shortType = (name) => (name ? String(name).replace(/^.*[.$]/, '') : '');

    function flowHead(column, timelineOffset) {
        const e = column.head;
        if (!e && timelineOffset > 0) {
            return { label: 'Earlier transition', sub: 'it begins on an earlier timeline page' };
        }
        if (!e) {
            return { label: 'Before the first fact', sub: '' };
        }
        if (column.marker) {
            return { label: column.marker.charAt(0).toUpperCase() + column.marker.slice(1), sub: e.summary ?? '' };
        }
        switch (e.event) {
            case 'WorkflowStarted': return { label: 'Started', sub: shortType(e.payloadType) };
            case 'ActivityCompleted': return { label: `✓ ${e.step}`, sub: 'step completed' };
            case 'ActivityFailed': return { label: `✗ ${e.step}`, sub: 'step failed' };
            case 'TimerFired': return { label: `Timer ${e.step}`, sub: 'timer fired' };
            case 'SignalReceived': return { label: '✉ Signal', sub: shortType(e.payloadType) };
            case 'CancelRequested': return { label: 'Cancel requested', sub: e.summary ?? '' };
            case 'UpgradeAnnounced': return { label: 'Fact.Upgraded', sub: e.summary ?? '' };
            default: return { label: e.event, sub: e.summary ?? '' };
        }
    }

    function flowItem(e, steps, currentStep) {
        switch (e.event) {
            case 'ActivityScheduled': {
                const step = steps(e);
                const state = step?.state ?? 'OPEN';
                const attempts = step?.attempts.length ?? 0;
                const current = !!step && step.step === currentStep && state !== 'DROPPED';
                return `<div class="wf-flow-box wf-flow-state-${esc(state.toLowerCase())}${current ? ' wf-flow-current' : ''}">
                    <span class="mono">${esc(step?.step ?? e.step)}${current ? ' <span class="chip">current</span>' : ''}</span>
                    ${step?.scheduledAs ? `<span class="wf-flow-sub">scheduled as <span class="mono">${esc(step.scheduledAs)}</span></span>` : ''}
                    ${step?.activityType ? `<span class="wf-flow-sub mono">${esc(step.activityType)}</span>` : ''}
                    <span class="wf-flow-sub">${esc(state)} · ${num(attempts)} attempt${attempts === 1 ? '' : 's'}</span></div>`;
            }
            case 'TimerStarted':
            case 'TimerCancelled':
                return `<div class="wf-flow-box wf-flow-timer${e.event === 'TimerCancelled' ? ' wf-flow-cancelled' : ''}">
                    <span>timer <span class="mono">${esc(e.step ?? '')}</span></span><span class="wf-flow-sub">${esc(e.summary ?? '')}</span></div>`;
            case 'WorkflowCompleted':
                return `<div class="wf-flow-box wf-flow-end wf-flow-state-completed"><strong>Completed</strong></div>`;
            case 'WorkflowFailed':
                return `<div class="wf-flow-box wf-flow-end wf-flow-state-failed"><strong>Failed</strong><span class="wf-flow-sub">${esc(e.summary ?? '')}</span></div>`;
            default:
                return `<div class="wf-flow-box wf-flow-end"><strong>${esc(e.event)}</strong><span class="wf-flow-sub">${esc(e.summary ?? '')}</span></div>`;
        }
    }

    /* The step a scheduling entry belongs to. The timeline keeps records as stored, so the entry carries the id the
       step was scheduled under (scheduledAs after an upgrade renamed it); the time tells a dropped step from a later
       step that reuses its id. */
    const stepFinder = (all) => (e) => {
        const as = (s) => s.scheduledAs ?? s.step;
        return all.find((s) => as(s) === e.step && s.scheduledAt === e.at) ?? all.find((s) => as(s) === e.step);
    };

    function flowCard(detail) {
        const steps = stepFinder(detail.steps);
        const all = flowColumns(detail.timeline);
        const columns = all.slice(-FLOW_MAX_COLUMNS);
        const hidden = all.length - columns.length;
        /* a page that is not the last can end inside a transition, so its last column may lack some or all of its items */
        const more = detail.timelineOffset + detail.timeline.length < detail.timelineTotal;
        const cols = columns.map((column, i) => {
            const head = flowHead(column, detail.timelineOffset);
            const drawn = column.items.map((e) => flowItem(e, steps, detail.instance.currentStep)).join('');
            const cut = more && i === columns.length - 1;
            const items = cut
                ? `${drawn}<div class="wf-flow-none nil">may continue on the next timeline page</div>`
                : drawn || '<div class="wf-flow-none nil">nothing new</div>';
            return `<li class="wf-flow-col">
                <div class="wf-flow-head${column.marker ? ` wf-flow-marker wf-flow-${esc(column.marker)}` : ''}">
                  <strong>${esc(head.label)}</strong>
                  ${head.sub ? `<span class="wf-flow-sub">${esc(head.sub)}</span>` : ''}
                  <span class="wf-flow-sub">${column.head ? ts(column.head.at) : ''}</span></div>
                <div class="wf-flow-items">${items}</div></li>`;
        }).join('');
        const note = hidden > 0 ? `<div class="nil wf-flow-note">${num(hidden)} earlier transition${hidden === 1 ? '' : 's'} on this timeline page not drawn; the timeline below has every one</div>` : '';
        const whole = detail.timelineOffset === 0 && detail.timeline.length >= detail.timelineTotal;
        const page = whole ? '' : `<div class="nil wf-flow-note">Drawn from timeline entries ${timelineRange(detail)}; change the timeline page below to see other transitions</div>`;
        return card('Flow · the path this instance took',
                    `${page}${note}<div class="wf-flow-scroll"><ol class="wf-flow" aria-label="Transitions of the instance, oldest first">${cols}</ol></div>`);
    }

    /* A payload shows only when the API returned one: null means none, or one withheld from this caller. */
    function payload(e) {
        if (e.payload != null) {
            return `<details class="wf-payload"><summary>${e.payloadType ? `<span class="mono">${esc(e.payloadType)}</span>` : 'payload'}</summary>
                    <pre class="code wf-pre">${json(e.payload)}</pre></details>`;
        }
        return e.payloadType ? `<div class="nil wf-payload">${esc(e.payloadType)} · payload not returned</div>` : '';
    }

    function shadowCard() {
        const s = wf.shadow;
        const form = `<div class="wf-form">
            <label>Type ${typeSelect('wfShType', s.type || wf.type || wf.types[0] || '', null)}</label>
            <label>Version <input type="number" id="wfShVersion" value="${esc(s.version)}" placeholder="current" min="1" style="width:6em"></label>
            <label>Workflow id <input type="text" id="wfShId" value="${esc(s.workflowId)}" placeholder="new instance" size="22"></label>
            <label>Mode <select id="wfShMode">${['STRICT', 'LENIENT'].map((m) => `<option ${m === s.mode ? 'selected' : ''}>${m}</option>`).join('')}</select></label>
            <label>Clock start (live instance only, optional) <span class="wf-inline"><input type="datetime-local" step="1" id="wfShStart"
                   value="${esc(s.startingAt)}" title="Empty: the instance's last history entry">${helpButton('startingAt')}</span></label>
            <label class="wf-wide">Input (JSON, for a new instance)<textarea class="wf-textarea" id="wfShInput" rows="3" spellcheck="false">${esc(s.input)}</textarea></label>
            <label class="wf-wide">Stubs (JSON array of { requestType, resultType, result } or { requestType, failure, exceptionType? })
              <textarea class="wf-textarea" id="wfShStubs" rows="5" spellcheck="false">${esc(s.stubs)}</textarea></label>
            <label class="wf-wide">Signals (JSON array of { after, payloadType, payload }, after as an ISO duration)
              <textarea class="wf-textarea" id="wfShSignals" rows="3" spellcheck="false">${esc(s.signals)}</textarea></label>
            <div><button class="btn btn-sm" data-wf-shadow>Run shadow</button> ${helpButton('shadow')}
              <span class="nil">Writes nothing; runs the definition against the stubs.</span></div>
          </div>`;
        return card('Shadow run', form + shadowResult(), 'POST /workflows/{type}/shadow');
    }

    function shadowResult() {
        const s = wf.shadow;
        if (s.error) return s.error.status != null ? errorState(s.error, READER)
                                                   : `<div class="banner banner-warning"><span aria-hidden="true">▲</span><div>${esc(s.error.message)}</div></div>`;
        if (!s.result) return '';
        const r = s.result;
        const kind = { COMPLETED: 'good', WAITING: 'neutral', FAILED: 'critical', DIVERGED: 'critical' }[r.outcome] ?? 'warning';
        const rows = r.trace.map((t) => `<tr><td>${ts(t.at)}</td><td class="mono">${esc(t.fact)}</td>
            <td>${t.effects.length ? t.effects.map((x) => `<div class="mono">${esc(x)}</div>`).join('') : nil()}</td></tr>`);
        /* A redacted result keeps its type: the result is null, resultType is not. */
        const result = r.result != null ? `<pre class="code wf-pre">${json(r.result)}</pre>`
                     : r.resultType ? `<div class="nil">${esc(r.resultType)} · result not returned</div>` : '';
        /* A live shadow under another version than the instance's previews the registered upgrade to that version.
           s.version may have been edited since the run, so the banner names the version the run asked for. */
        const upgrade = r.upgradeFromVersion != null
            ? `<div class="banner banner-info"><span aria-hidden="true">●</span><div>Previewed the upgrade from version ${num(r.upgradeFromVersion)}
                 to ${s.resultVersion ? `version ${esc(s.resultVersion)}` : 'the requested version'}. Nothing was changed.</div></div>`
            : '';
        return `${upgrade}<div class="kpi-row">
            ${tile('Outcome', badge(kind, String(r.outcome)), r.reason ? esc(r.reason) : '')}
            ${tile('Replayed', num(r.replayed), 'recorded facts replayed first')}
            ${tile('Unstubbed', num(r.unstubbed.length), r.unstubbed.map(esc).join(', '), r.unstubbed.length > 0)}
          </div>
          ${result}
          ${table([{ label: 'At' }, { label: 'Fact' }, { label: 'Effects' }], rows, { empty: 'Empty trace' })}`;
    }

    /* ── Actions: every write is confirmed in a dialog first ─────────────────────────────────── */
    /* The view's own fields: in its section (through ctx.host) or in the dialog body it supplied. */
    const field = (id) => (ctx?.host.querySelector(`#${id}`) ?? document.getElementById(id))?.value ?? '';

    function parseJson(text, what) {
        if (!text.trim()) return null;
        try {
            return JSON.parse(text);
        } catch (e) {
            throw { message: `${what} is not valid JSON: ${e.message}` };
        }
    }

    async function perform(label, call) {
        try {
            await call();
            wf.flash = { kind: 'info', text: `${label}: accepted.` };
        } catch (err) {
            wf.flash = { kind: 'warning', text: `${label} failed${err.status ? ` (${err.status} ${err.error ?? ''})` : ''}: ${err.message ?? 'no detail'}` };
        }
        await refresh();
    }

    function confirmAction(action, type, id, version) {
        const who = `<code class="mono">${esc(type)}</code> / <code class="mono">${esc(id)}</code>`;
        const reasonField = '<label for="wfReason">Reason (optional)</label><input type="text" id="wfReason" autocomplete="off">';
        // Values are read in onConfirm: closing the dialog only hides it, the fields stay readable.
        const dialogs = {
            signal: {
                title: 'Send a signal?', confirmLabel: 'Send signal', danger: false,
                body: `<p>Delivers a signal to ${who}.</p>
                  <label for="wfSignalType">Payload type</label><input type="text" id="wfSignalType" autocomplete="off" spellcheck="false">
                  <label for="wfSignalPayload">Payload (JSON)</label><textarea class="wf-textarea" id="wfSignalPayload" rows="5" spellcheck="false">{}</textarea>`,
                run: () => api(`/workflows/instances/${enc(type)}/${enc(id)}/signal`, { method: 'POST',
                    body: JSON.stringify({ payloadType: field('wfSignalType'), payload: parseJson(field('wfSignalPayload'), 'The payload') }) })
            },
            retry: {
                title: 'Retry the open work now?', confirmLabel: 'Retry now', danger: false,
                body: `<p>Queues the open steps of ${who} again at once, instead of waiting for a back-off, and its pending timers for
                       their due time. This also restarts work whose queue message was dead-lettered.</p>`,
                run: () => api(`/workflows/instances/${enc(type)}/${enc(id)}/retry`, { method: 'POST' })
            },
            resume: {
                title: 'Resume the diverged instance?', confirmLabel: 'Resume', danger: false,
                body: `<p>Resumes ${who}, which stopped because its history no longer replays against the definition. Do this
                       only after deploying a definition that replays it.</p>`,
                run: () => api(`/workflows/instances/${enc(type)}/${enc(id)}/resume`, { method: 'POST' })
            },
            upgrade: {
                title: 'Upgrade the instance?', confirmLabel: 'Upgrade', danger: false,
                body: `<p>Moves ${who} from version ${esc(version)} to another version. Refused (409) when its history does not replay
                       against the target version.</p>
                  <label for="wfToVersion">To version</label><input type="number" id="wfToVersion" min="1" value="${esc(Number(version) + 1)}">`,
                run: () => api(`/workflows/instances/${enc(type)}/${enc(id)}/upgrade?toVersion=${enc(field('wfToVersion'))}`, { method: 'POST' })
            },
            cancel: {
                title: 'Cancel the instance?', confirmLabel: 'Cancel instance', danger: true,
                body: `<p>Asks ${who} to cancel: the definition runs its compensation, then the instance ends.</p>${reasonField}`,
                run: () => api(`/workflows/instances/${enc(type)}/${enc(id)}/cancel`, { method: 'POST',
                    body: JSON.stringify({ reason: field('wfReason') || null }) })
            },
            terminate: {
                title: 'Terminate the instance?', confirmLabel: 'Terminate', danger: true, requireText: id,
                body: `<p>Ends ${who} at once. No compensation runs and the instance cannot be resumed.</p>${reasonField}`,
                run: () => api(`/workflows/instances/${enc(type)}/${enc(id)}/terminate`, { method: 'POST',
                    body: JSON.stringify({ reason: field('wfReason') || null }) })
            }
        };
        const d = dialogs[action];
        if (d) openDialog({ ...d, onConfirm: () => perform(d.confirmLabel, d.run) });
    }

    /* A list of workflow ids (or id: reason pairs) in a dialog: collapsed under a counted heading and scrolling inside a
       bounded box, so a hundred instances do not push the dialog's buttons off the screen. The API lists only the first
       ids of each outcome; count is how many there are. */
    const idList = (heading, count, items, open = false) => !items.length ? '' :
        `<details class="wf-ids" ${open ? 'open' : ''}><summary>${esc(heading)} (${
            count > items.length ? `first ${num(items.length)} of ${num(count)}` : num(count)})</summary><ul>${items.map((it) =>
            Array.isArray(it) ? `<li><span class="mono">${esc(it[0])}</span>: ${esc(it[1])}</li>` : `<li class="mono">${esc(it)}</li>`).join('')}</ul></details>`;

    /* Upgrade all and its check examine one range of instances per request, in workflow id order. Each result dialog adds
       the range to the totals of the ranges before it and, while the API gives a continueAfter, offers the next range. */
    const NO_TOTALS = { upgrade: 0, refuse: 0, retry: 0 };
    const addTotals = (a, b) => ({ upgrade: a.upgrade + b.upgrade, refuse: a.refuse + b.refuse, retry: a.retry + b.retry });
    const examined = (t) => t.upgrade + t.refuse + t.retry;
    const listsNote = (startAfter, r) => startAfter || r.continueAfter != null
        ? '<p>The lists below hold only instances of the range just examined.</p>' : '';

    async function upgradeRange(type, version, toVersion, startAfter = '', before = NO_TOTALS) {
        try {
            const r = await api(`/workflows/types/${enc(type)}/versions/${enc(version)}/upgrade?toVersion=${enc(toVersion)}&startAfter=${enc(startAfter)}`, { method: 'POST' });
            const total = addTotals(before, { upgrade: r.upgradedCount, refuse: r.refusedCount, retry: r.retryLaterCount });
            const more = r.continueAfter != null;
            openDialog({
                title: more ? `Upgraded ${total.upgrade} to v${r.toVersion} so far: more instances left` : `Upgraded ${total.upgrade} to v${r.toVersion}`,
                confirmLabel: more ? 'Continue upgrading' : 'Close', danger: false,
                ...(more ? { onConfirm: () => upgradeRange(type, version, toVersion, r.continueAfter, total) } : {}),
                body: `<p>${num(examined(total))} instances examined${more ? ' so far' : ''}: ${num(total.upgrade)} upgraded, ${num(total.refuse)} refused,
                       ${num(total.retry)} to try again later.</p>
                  ${more ? '<p><strong>Not finished:</strong> more instances run the old version. <em>Continue upgrading</em> upgrades the next ones; Cancel leaves them on it.</p>' : ''}
                  ${listsNote(startAfter, r)}
                  ${idList('Refused', r.refusedCount, Object.entries(r.refused ?? {}), true)}${idList('Try again later', r.retryLaterCount, r.retryLater)}`
            });
        } catch (err) {
            openDialog({ title: 'Upgrade failed', confirmLabel: 'Close', danger: false,
                         body: `${examined(before) ? `<p>The ranges before this one: ${num(before.upgrade)} upgraded, ${num(before.refuse)} refused,
                                ${num(before.retry)} to try again later. Run Upgrade all again to go on.</p>` : ''}${errorState(err, WRITER)}` });
        }
        await refresh();
    }

    async function checkRange(type, version, toVersion, startAfter = '', before = NO_TOTALS) {
        try {
            const r = await api(`/workflows/types/${enc(type)}/versions/${enc(version)}/upgrade-check?toVersion=${enc(toVersion)}&startAfter=${enc(startAfter)}`);
            const total = addTotals(before, { upgrade: r.wouldUpgradeCount, refuse: r.wouldRefuseCount, retry: r.retryLaterCount });
            const more = r.continueAfter != null;
            /* The check only reports. When it has examined every instance a writer can go on from here to the real upgrade to
               the same version, which still asks for its own confirmation; a reader just closes it. */
            const next = !more && canWrite() && total.upgrade > 0;
            openDialog({
                title: `Upgrade check: v${r.fromVersion} to v${r.toVersion}${more ? ' (more instances left)' : ''}`,
                confirmLabel: more ? 'Continue checking' : next ? 'Upgrade all…' : 'Close', danger: false,
                ...(more ? { onConfirm: () => checkRange(type, version, toVersion, r.continueAfter, total) }
                         : next ? { onConfirm: () => confirmUpgradeAll(r.type, r.fromVersion, r.toVersion) } : {}),
                body: `<p>Nothing was changed. ${num(examined(total))} instances examined${more ? ' so far' : ''}. If they were upgraded from
                       <code class="mono">${esc(r.type)}</code> v${num(r.fromVersion)} to v${num(r.toVersion)} now:
                       ${num(total.upgrade)} would be upgraded, ${num(total.refuse)} would be refused,
                       ${num(total.retry)} busy (an activity attempt is running; retry later).</p>
                  ${more ? '<p><strong>Not finished:</strong> more instances run this version. <em>Continue checking</em> examines the next ones.</p>' : ''}
                  ${listsNote(startAfter, r)}
                  ${idList('Would be refused', r.wouldRefuseCount, Object.entries(r.wouldRefuse ?? {}), true)}${
                    idList('Retry later', r.retryLaterCount, r.retryLater)}${idList('Would be upgraded', r.wouldUpgradeCount, r.wouldUpgrade)}
                  ${next ? '<p>Upgrade all upgrades them for real and asks for confirmation first. Instances that changed since this check are judged again.</p>' : ''}`
            });
        } catch (err) {
            openDialog({ title: 'Upgrade check failed', confirmLabel: 'Close', danger: false, body: errorState(err, READER) });
        }
    }

    function confirmUpgradeAll(type, version, toVersion = Number(version) + 1) {
        openDialog({
            title: `Upgrade every instance of ${type} v${version}?`, confirmLabel: 'Upgrade all', danger: true,
            requireText: `${type}@${version}`,
            body: `<p>Moves every running instance of <code class="mono">${esc(type)}</code> version ${esc(version)} to the target
                   version. An instance whose history does not replay against it is refused and stays where it is. There is no
                   undo; <em>Check upgrade</em> shows the outcome first without changing anything.</p>
                   <p>Many instances are upgraded in ranges: after each one you see the outcome so far and choose whether to continue.</p>
                   <label for="wfAllToVersion">To version</label><input type="number" id="wfAllToVersion" min="1" value="${esc(toVersion)}">
                   ${registeredUpgradeNote(type, version, 'Upgrade all')}`,
            onConfirm: () => upgradeRange(type, version, field('wfAllToVersion'))
        });
    }

    /* The read-only dry run of upgrade all: needs only the reader role, so it is not gated on the write capability. */
    function checkUpgradeAll(type, version) {
        openDialog({
            title: `Check an upgrade of every instance of ${type} v${version}`, confirmLabel: 'Check', danger: false,
            body: `<p>Reports, for every running instance of <code class="mono">${esc(type)}</code> version ${esc(version)}, whether
                   Upgrade all would upgrade it, refuse it or have to retry it later. A dry run: nothing is changed.</p>
                   <p>Many instances are checked in ranges: after each one you see the outcome so far and choose whether to continue.</p>
                   <label for="wfCheckToVersion">To version</label><input type="number" id="wfCheckToVersion" min="1" value="${esc(Number(version) + 1)}">
                   ${registeredUpgradeNote(type, version, 'the check')}`,
            onConfirm: () => checkRange(type, version, field('wfCheckToVersion'))
        });
    }

    /* Fills in the shadow form for a live instance: under the newest registered version above its own, so the
       shadow previews that upgrade; under its own version (left empty) when there is none. LENIENT, so an activity
       without a stub does not stop the preview. The operator still presses Run shadow. */
    function shadowThis({ type, id, version }) {
        const newer = (wf.versions[type] ?? []).filter((v) => v > Number(version));
        Object.assign(wf.shadow, { type, workflowId: id, version: newer.length ? String(Math.max(...newer)) : '',
                                   mode: 'LENIENT', startingAt: '', input: '', result: null, error: null });
        Promise.resolve(refresh()).then(() => {
            const form = ctx?.host.querySelector('#wfShType');
            form?.scrollIntoView({ block: 'center' });
            ctx?.host.querySelector('[data-wf-shadow]')?.focus();
        });
    }

    async function runShadow() {
        const s = wf.shadow;
        /* Read the fields once more: a type that was only preselected, never picked, is not in wf.shadow yet */
        Object.entries(SHADOW_FIELDS).forEach(([id, key]) => { s[key] = field(id); });
        Object.assign(s, { type: s.type.trim(), workflowId: s.workflowId.trim(), startingAt: s.startingAt.trim(), result: null, error: null });
        try {
            if (!s.type) throw { message: 'Pick the workflow type to shadow.' };
            if (s.startingAt && !s.workflowId) {
                throw { message: 'Clock start applies to a shadow of a live instance only: give its workflow id, or leave Clock start empty.' };
            }
            /* The field is a local date and time (the browser's time zone); the API takes an instant */
            const startingAt = s.startingAt ? new Date(s.startingAt) : null;
            if (startingAt && Number.isNaN(startingAt.getTime())) throw { message: 'Clock start is not a valid date and time.' };
            const request = {
                workflowId: s.workflowId || null,
                version: s.version ? Number(s.version) : null,
                input: parseJson(s.input, 'The input'),
                stubs: parseJson(s.stubs, 'The stubs') ?? [],
                signals: parseJson(s.signals, 'The signals') ?? [],
                mode: s.mode,
                startingAt: startingAt ? startingAt.toISOString() : null
            };
            s.result = await api(`/workflows/${enc(s.type)}/shadow`, { method: 'POST', body: JSON.stringify(request) });
            s.resultVersion = request.version;
        } catch (err) {
            s.error = err;
        }
        await refresh();
        ctx?.host.querySelector('[data-wf-shadow]')?.scrollIntoView({ block: 'start' });
    }

    /* ── Events: delegated from the view's section, which survives re-renders; bound once ───── */
    function readFilters() {
        wf.type = field('wfType').trim();
        /* The API refuses a version without a type */
        wf.version = wf.type ? field('wfVersion').trim() : '';
        wf.offset = 0;
    }

    /* Where the instance detail starts, so opening an instance can scroll to it */
    const DETAIL_ANCHOR = '<div class="wf-detail-anchor" aria-hidden="true"></div>';

    const bound = new WeakSet();

    function bind(host) {
        if (bound.has(host)) return;
        bound.add(host);

        host.addEventListener('click', (e) => {
            const chip = e.target.closest('[data-wf-status]');
            if (chip) {
                const s = chip.dataset.wfStatus;
                wf.statuses.has(s) ? wf.statuses.delete(s) : wf.statuses.add(s);
                /* A chip applies only the status; typed type/version text takes effect on Apply or Enter. */
                wf.offset = 0;
                return refresh();
            }
            if (e.target.closest('[data-wf-apply]')) { readFilters(); return refresh(); }
            if (e.target.closest('[data-wf-clear]')) {
                Object.assign(wf, { type: '', version: '', statuses: new Set(), offset: 0, selected: null, timelineOffset: null, flash: null });
                return refresh();
            }
            if (e.target.closest('[data-wf-close]')) {
                wf.selected = null;
                wf.timelineOffset = null;
                wf.flash = null;
                return refresh();
            }
            const pageBtn = e.target.closest('[data-wf-page]');
            if (pageBtn && !pageBtn.disabled) {
                wf.offset = Math.max(0, wf.offset + Number(pageBtn.dataset.wfPage) * wf.limit);
                return refresh();
            }
            const timelineBtn = e.target.closest('[data-wf-timeline]');
            if (timelineBtn && !timelineBtn.disabled) {
                const offset = timelineBtn.dataset.wfTimeline;
                wf.timelineOffset = offset === '' ? null : Number(offset);
                return refresh();
            }
            /* The instance's button, or any other cell of its row: only an instance row holds a [data-wf-select]. */
            const select = e.target.closest('[data-wf-select]') ?? e.target.closest('tr')?.querySelector('[data-wf-select]');
            if (select) {
                const picked = { type: select.dataset.type, workflowId: select.dataset.id };
                const same = wf.selected && wf.selected.type === picked.type && wf.selected.workflowId === picked.workflowId;
                wf.selected = same ? null : picked;
                wf.timelineOffset = null;
                wf.flash = null;
                /* The re-render replaces the button: give focus back to this instance's, so the keyboard keeps its place. */
                return Promise.resolve(refresh()).then(() => {
                    [...host.querySelectorAll('[data-wf-select]')]
                        .find((b) => b.dataset.type === picked.type && b.dataset.id === picked.workflowId)?.focus({ preventScroll: true });
                    /* The detail renders below the list, out of sight under a full page: bring it into view on opening. */
                    if (!same) host.querySelector('.wf-detail-anchor')?.scrollIntoView({ block: 'start' });
                });
            }
            const action = e.target.closest('[data-wf-action]');
            if (action && !action.disabled && canWrite()) {
                const bar = action.closest('.wf-actions');
                return confirmAction(action.dataset.wfAction, bar.dataset.type, bar.dataset.id, bar.dataset.version);
            }
            const all = e.target.closest('[data-wf-upgrade-all]');
            if (all && !all.disabled && canWrite()) return confirmUpgradeAll(all.dataset.type, all.dataset.version);
            const check = e.target.closest('[data-wf-check-upgrade]');
            if (check && !check.disabled) return checkUpgradeAll(check.dataset.type, check.dataset.version);
            const info = e.target.closest('[data-wf-upgrade-info]');
            if (info) return openUpgradeInfo(info.dataset.type, info.dataset.from, info.dataset.to);
            const help = e.target.closest('[data-wf-help]');
            if (help) return openHelp(help.dataset.wfHelp);
            if (e.target.closest('[data-wf-shadow]')) return runShadow();
            if (e.target.closest('[data-wf-shadow-this]')) return shadowThis(e.target.closest('.wf-actions').dataset);
        });

        /* Keep what is typed or picked in the shadow form: every re-render rebuilds the form from wf.shadow */
        host.addEventListener('input', (e) => {
            const key = SHADOW_FIELDS[e.target.id];
            if (key) wf.shadow[key] = e.target.value;
        });

        /* Choosing a type applies the filter at once, as Enter does in the Version field */
        host.addEventListener('change', (e) => {
            if (e.target.id !== 'wfType') return;
            readFilters();
            Promise.resolve(refresh()).then(() => host.querySelector('#wfType')?.focus());
        });

        host.addEventListener('keydown', (e) => {
            if (e.key !== 'Enter' || e.target.id !== 'wfVersion') return;
            const focused = e.target.id;
            readFilters();
            Promise.resolve(refresh()).then(() => host.querySelector(`#${focused}`)?.focus());
        });
    }
})();
