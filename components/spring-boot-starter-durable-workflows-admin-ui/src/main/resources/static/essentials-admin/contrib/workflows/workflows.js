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
        selected: null,           // { type, workflowId }
        flash: null,              // { kind, text } after an action
        shadow: { type: '', version: '', workflowId: '', input: '', stubs: '[]', signals: '[]', mode: 'STRICT', startingAt: '',
                  result: null, error: null }
    };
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
          <label>Type <input type="text" id="wfType" value="${esc(wf.type)}" placeholder="any" size="18"></label>
          <label>Version <input type="number" id="wfVersion" value="${esc(wf.version)}" placeholder="any" min="1" style="width:6em"></label>
          <div class="wf-chips" role="group" aria-label="Status filter">${STATUSES.map((s) =>
            `<button class="chip wf-chip" data-wf-status="${s}" aria-pressed="${wf.statuses.has(s)}">${esc(s)}</button>`).join('')}</div>
          <button class="btn btn-sm" data-wf-apply>Apply</button>
          ${wf.type || wf.version || wf.statuses.size ? '<button class="btn btn-sm" data-wf-clear>Clear</button>' : ''}
        </div>`;
    }

    async function countsCard() {
        let counts;
        try {
            counts = await api(`/workflows/running-per-version?type=${enc(wf.type)}`);
        } catch (err) {
            return card('Running per version', errorState(err, READER));
        }
        const rows = counts.map((c) => `<tr>
            <td class="mono">${esc(c.type)}</td><td class="num">${num(c.version)}</td><td class="num">${num(c.running)}</td>
            <td><button class="btn btn-sm" data-wf-upgrade-all data-type="${esc(c.type)}" data-version="${esc(c.version)}"
                 ${writeAttrs(c.running > 0, 'Nothing running on this version')}>Upgrade all…</button></td></tr>`);
        return card('Running per version',
            table([{ label: 'Type' }, { label: 'Version', num: true }, { label: 'Running', num: true }, { label: '', width: '140px' }], rows,
                  { empty: 'No running instances' }),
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

    async function detailCard() {
        const { type, workflowId } = wf.selected;
        /* The flash belongs to this render of this instance: read and clear it before the load, so a failed load
           cannot carry it over to the next instance opened. */
        const flashed = wf.flash;
        wf.flash = null;
        const flash = flashed ? `<div class="banner banner-${flashed.kind === 'info' ? 'info' : 'warning'}"><span aria-hidden="true">${flashed.kind === 'info' ? '●' : '▲'}</span>
            <div>${esc(flashed.text)}</div></div>` : '';
        const close = '<div class="toolbar"><div class="spacer"></div><button class="btn btn-sm" data-wf-close>Close</button></div>';
        let detail;
        try {
            detail = await api(`/workflows/instances/${enc(type)}/${enc(workflowId)}`);
        } catch (err) {
            /* card() escapes its title */
            return DETAIL_ANCHOR + card(`Instance ${workflowId}`, `${close}${flash}${errorState(err, READER)}`);
        }
        const i = detail.instance;
        const ended = ENDED.has(i.status);

        const actions = `<div class="toolbar wf-actions" data-type="${esc(i.type)}" data-id="${esc(i.workflowId)}" data-version="${esc(i.version)}">
            <button class="btn btn-sm" data-wf-action="signal" ${writeAttrs(!ended, 'The instance has ended')}>Signal…</button>
            <button class="btn btn-sm" data-wf-action="retry" ${writeAttrs(!ended && !!i.currentStep, 'No step to retry')}>Retry step now</button>
            <button class="btn btn-sm" data-wf-action="resume" ${writeAttrs(i.status === 'DIVERGED', 'Only a diverged instance resumes')}>Resume</button>
            <button class="btn btn-sm" data-wf-action="upgrade" ${writeAttrs(!ended, 'The instance has ended')}>Upgrade…</button>
            <div class="spacer"></div>
            <button class="btn btn-sm btn-danger" data-wf-action="cancel" ${writeAttrs(!ended, 'The instance has ended')}>Cancel…</button>
            <button class="btn btn-sm btn-danger" data-wf-action="terminate" ${writeAttrs(!ended, 'The instance has ended')}>Terminate…</button>
          </div>`;

        const summary = `<div class="kpi-row">
            ${tile('Status', statusBadge(i.status), `version ${esc(i.version)} · generation ${esc(i.generation)}`, i.status === 'FAILED' || i.status === 'DIVERGED')}
            ${tile('Current step', i.currentStep ? `<span class="mono">${esc(i.currentStep)}</span>` : nil(), `attempt ${esc(i.attempt)}`)}
            ${tile('Next timer', ts(i.nextTimer), i.businessKey ? `business key <span class="mono">${esc(i.businessKey)}</span>` : '')}
            ${tile('Started', ts(i.startedAt), `updated ${ts(i.updatedAt)}`)}
          </div>
          ${i.lastError ? `<div class="banner banner-critical"><span aria-hidden="true">■</span><div><strong>Last error</strong><br>
             <span class="mono">${esc(i.lastError)}</span></div></div>` : ''}`;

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
                          { label: 'Attempt', num: true }, { label: 'Summary' }], timelineRows, { empty: 'No history' }), null, true);
    }

    /* ── Flow ─────────────────────────────────────────────────────────────────────────────────
       The instance's path, drawn from its history (the timeline and steps the detail call already returned): one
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

    function flowHead(column) {
        const e = column.head;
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
        const cols = columns.map((column) => {
            const head = flowHead(column);
            const items = column.items.length
                ? column.items.map((e) => flowItem(e, steps, detail.instance.currentStep)).join('')
                : '<div class="wf-flow-none nil">nothing new</div>';
            return `<li class="wf-flow-col">
                <div class="wf-flow-head${column.marker ? ` wf-flow-marker wf-flow-${esc(column.marker)}` : ''}">
                  <strong>${esc(head.label)}</strong>
                  ${head.sub ? `<span class="wf-flow-sub">${esc(head.sub)}</span>` : ''}
                  <span class="wf-flow-sub">${column.head ? ts(column.head.at) : ''}</span></div>
                <div class="wf-flow-items">${items}</div></li>`;
        }).join('');
        const note = hidden > 0 ? `<div class="nil wf-flow-note">${num(hidden)} earlier transition${hidden === 1 ? '' : 's'} not drawn; the timeline below has every one</div>` : '';
        return card('Flow · the path this instance took',
                    `${note}<div class="wf-flow-scroll"><ol class="wf-flow" aria-label="Transitions of the instance, oldest first">${cols}</ol></div>`);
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
            <label>Type <input type="text" id="wfShType" value="${esc(s.type || wf.type)}" size="18"></label>
            <label>Version <input type="number" id="wfShVersion" value="${esc(s.version)}" placeholder="current" min="1" style="width:6em"></label>
            <label>Workflow id <input type="text" id="wfShId" value="${esc(s.workflowId)}" placeholder="new instance" size="22"></label>
            <label>Mode <select id="wfShMode">${['STRICT', 'LENIENT'].map((m) => `<option ${m === s.mode ? 'selected' : ''}>${m}</option>`).join('')}</select></label>
            <label>Starting at (live instance only) <input type="text" id="wfShStart" value="${esc(s.startingAt)}" placeholder="last history entry (ISO instant)" size="22"></label>
            <label class="wf-wide">Input (JSON, for a new instance)<textarea class="wf-textarea" id="wfShInput" rows="3" spellcheck="false">${esc(s.input)}</textarea></label>
            <label class="wf-wide">Stubs (JSON array of { requestType, resultType, result } or { requestType, failure, exceptionType? })
              <textarea class="wf-textarea" id="wfShStubs" rows="5" spellcheck="false">${esc(s.stubs)}</textarea></label>
            <label class="wf-wide">Signals (JSON array of { after, payloadType, payload }, after as an ISO duration)
              <textarea class="wf-textarea" id="wfShSignals" rows="3" spellcheck="false">${esc(s.signals)}</textarea></label>
            <div><button class="btn btn-sm" data-wf-shadow>Run shadow</button>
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
        return `<div class="kpi-row">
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
                title: 'Retry the current step now?', confirmLabel: 'Retry now', danger: false,
                body: `<p>Starts the next attempt of the current step of ${who} at once, instead of waiting for its back-off.</p>`,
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

    function confirmUpgradeAll(type, version) {
        openDialog({
            title: `Upgrade every instance of ${type} v${version}?`, confirmLabel: 'Upgrade all', danger: true,
            requireText: `${type}@${version}`,
            body: `<p>Moves every running instance of <code class="mono">${esc(type)}</code> version ${esc(version)} to the target
                   version. An instance whose history does not replay against it is refused and stays where it is.</p>
                   <label for="wfAllToVersion">To version</label><input type="number" id="wfAllToVersion" min="1" value="${esc(Number(version) + 1)}">`,
            onConfirm: async () => {
                try {
                    const r = await api(`/workflows/types/${enc(type)}/versions/${enc(version)}/upgrade?toVersion=${enc(field('wfAllToVersion'))}`, { method: 'POST' });
                    const refused = Object.entries(r.refused ?? {});
                    openDialog({
                        title: `Upgraded ${r.upgraded.length} to v${r.toVersion}`, confirmLabel: 'Close', danger: false,
                        body: `<p>${num(r.upgraded.length)} upgraded, ${num(refused.length)} refused, ${num(r.retryLater.length)} busy (try again later).</p>
                          ${refused.length ? `<ul>${refused.map(([wid, why]) => `<li><span class="mono">${esc(wid)}</span>: ${esc(why)}</li>`).join('')}</ul>` : ''}`
                    });
                } catch (err) {
                    openDialog({ title: 'Upgrade failed', confirmLabel: 'Close', danger: false, body: errorState(err, WRITER) });
                }
                await refresh();
            }
        });
    }

    async function runShadow() {
        const s = wf.shadow;
        Object.assign(s, { type: field('wfShType').trim(), version: field('wfShVersion'), workflowId: field('wfShId').trim(),
                           mode: field('wfShMode'), startingAt: field('wfShStart').trim(), input: field('wfShInput'),
                           stubs: field('wfShStubs'), signals: field('wfShSignals'), result: null, error: null });
        try {
            if (!s.type) throw { message: 'Pick the workflow type to shadow.' };
            if (s.startingAt && !s.workflowId) {
                throw { message: 'Starting at applies to a shadow of a live instance only: give its workflow id, or leave Starting at empty.' };
            }
            const request = {
                workflowId: s.workflowId || null,
                version: s.version ? Number(s.version) : null,
                input: parseJson(s.input, 'The input'),
                stubs: parseJson(s.stubs, 'The stubs') ?? [],
                signals: parseJson(s.signals, 'The signals') ?? [],
                mode: s.mode,
                startingAt: s.startingAt || null
            };
            s.result = await api(`/workflows/${enc(s.type)}/shadow`, { method: 'POST', body: JSON.stringify(request) });
        } catch (err) {
            s.error = err;
        }
        await refresh();
        ctx?.host.querySelector('[data-wf-shadow]')?.scrollIntoView({ block: 'start' });
    }

    /* ── Events: delegated from the view's section, which survives re-renders; bound once ───── */
    function readFilters() {
        wf.type = field('wfType').trim();
        wf.version = field('wfVersion').trim();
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
                Object.assign(wf, { type: '', version: '', statuses: new Set(), offset: 0, selected: null, flash: null });
                return refresh();
            }
            if (e.target.closest('[data-wf-close]')) {
                wf.selected = null;
                wf.flash = null;
                return refresh();
            }
            const pageBtn = e.target.closest('[data-wf-page]');
            if (pageBtn && !pageBtn.disabled) {
                wf.offset = Math.max(0, wf.offset + Number(pageBtn.dataset.wfPage) * wf.limit);
                return refresh();
            }
            /* The instance's button, or any other cell of its row: only an instance row holds a [data-wf-select]. */
            const select = e.target.closest('[data-wf-select]') ?? e.target.closest('tr')?.querySelector('[data-wf-select]');
            if (select) {
                const picked = { type: select.dataset.type, workflowId: select.dataset.id };
                const same = wf.selected && wf.selected.type === picked.type && wf.selected.workflowId === picked.workflowId;
                wf.selected = same ? null : picked;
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
            if (e.target.closest('[data-wf-shadow]')) return runShadow();
        });

        host.addEventListener('keydown', (e) => {
            if (e.key !== 'Enter' || (e.target.id !== 'wfType' && e.target.id !== 'wfVersion')) return;
            const focused = e.target.id;
            readFilters();
            Promise.resolve(refresh()).then(() => host.querySelector(`#${focused}`)?.focus());
        });
    }
})();
