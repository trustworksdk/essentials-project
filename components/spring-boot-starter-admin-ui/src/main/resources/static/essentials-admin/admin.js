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
 * Essentials admin UI.
 *
 * Plain ES modules-free vanilla JavaScript: no framework, no bundler, no npm. Every byte of data comes
 * from the published admin API, so this file is a client of the same contract any other UI would use.
 * Endpoint paths below are asserted against the committed OpenAPI document by AdminUiContractParityTest —
 * adding a call to a path the contract does not declare fails the build.
 */
'use strict';

const API = document.body.dataset.api;
const CAN = {
    writeLocks: document.body.dataset.canWriteLocks === 'true',
    writeQueues: document.body.dataset.canWriteQueues === 'true',
    writeScheduler: document.body.dataset.canWriteScheduler === 'true',
    writeSubscriptions: document.body.dataset.canWriteSubscriptions === 'true',
    readPayloads: document.body.dataset.canReadPayloads === 'true'
};

/* ── HTTP ────────────────────────────────────────────────────────────────────────────────────
   Every non-2xx is normalised into the contract's Error shape, so views render one state model
   rather than each inventing its own error handling. */
async function api(path, options = {}) {
    let response;
    try {
        response = await fetch(API + path, {
            headers: { Accept: 'application/json', ...(options.body ? { 'Content-Type': 'application/json' } : {}) },
            ...options
        });
    } catch (cause) {
        throw { status: 0, error: 'Unreachable', message: null, cause };
    }

    if (response.status === 204) return null;

    const body = await response.json().catch(() => null);
    if (!response.ok) {
        throw { status: response.status, error: body?.error ?? response.statusText, message: body?.message ?? null };
    }
    return body;
}

/* ── Helpers ─────────────────────────────────────────────────────────────────────────────── */
const esc = (s) => String(s).replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]));
const nil = (t = '—') => `<span class="nil" title="not set">${t}</span>`;
const num = (v) => (v == null ? nil() : Number(v).toLocaleString('en-US'));
const millis = (v) => (v == null ? nil() : `${num(v)} ms`);
const ts = (v) => (v == null ? nil() : esc(String(v).replace('T', ' ').replace(/(\.\d+)?Z?$/, '')));
const epoch = (ms) => (ms == null ? nil() : ts(new Date(ms).toISOString().slice(0, 19)));

function badge(kind, label, icon) {
    const icons = { good: '●', warning: '▲', serious: '▲', critical: '■', neutral: '○' };
    return `<span class="badge badge-${kind}"><span class="dot" aria-hidden="true">${icon || icons[kind]}</span>${esc(label)}</span>`;
}

function bar(value, max, formatted) {
    const pct = max > 0 ? Math.max(2, Math.round((value / max) * 100)) : 0;
    return `<div class="bar-cell"><span class="bar-num">${formatted}</span>
            <span class="bar-track" role="img" aria-label="${formatted}"><span class="bar-fill" style="width:${pct}%"></span></span></div>`;
}

function table(cols, rows, opts = {}) {
    if (!rows.length) {
        return `<div class="empty"><div class="empty-icon" aria-hidden="true">◌</div>
              <div>${esc(opts.empty || 'Nothing to show')}</div></div>`;
    }
    return `<div class="table-wrap"><table><thead><tr>${cols
        .map((c) => `<th${c.sticky ? ' class="sticky"' : c.num ? ' class="num"' : ''}${c.width ? ` style="width:${c.width}"` : ''}>${esc(c.label)}</th>`)
        .join('')}</tr></thead><tbody>${rows.join('')}</tbody></table></div>`;
}

function card(title, body, note, flush) {
    return `<div class="card"><div class="card-head"><span class="card-title">${esc(title)}</span>
            ${note ? `<span class="card-note">${esc(note)}</span>` : ''}</div>
          <div class="card-body${flush ? ' flush' : ''}">${body}</div></div>`;
}

function tile(label, value, sub, critical) {
    return `<div class="tile"><div class="tile-label">${esc(label)}</div>
            <div class="tile-value${critical ? ' is-critical' : ''}">${value}</div>
            ${sub ? `<div class="tile-sub">${sub}</div>` : ''}</div>`;
}

function loadingRows(count, widths) {
    return Array.from({ length: count }, () =>
        `<div class="sk-row">${widths.map((w) => `<span class="skeleton" style="width:${w}"></span>`).join('')}</div>`).join('');
}

/*
 * Follows the contract's Error schema, where status and error are required and message is nullable.
 * The adapter withholds detail on 5xx by design, so this must read sensibly with a status alone.
 */
function errorState(err, requiredRole) {
    const map = {
        400: { cls: 'state-403', icon: '▲', title: 'Not accepted',
               detail: 'The request was refused as malformed or out of range. Check the value entered.' },
        401: { cls: 'state-401', icon: '▲', title: 'Not signed in',
               detail: 'The request was not authenticated. Sign in to the host application, then reload.' },
        403: { cls: 'state-403', icon: '▲', title: 'Not permitted',
               detail: 'Your roles do not cover this operation.' },
        404: { cls: 'state-403', icon: '▲', title: 'Not found',
               detail: 'The server has nothing by that name or identifier.' },
        409: { cls: 'state-403', icon: '▲', title: 'Not possible here',
               detail: 'The request is valid, but cannot be carried out on the instance it reached.' },
        500: { cls: 'state-5xx', icon: '■', title: 'Server error',
               detail: 'The server failed to answer. No detail is returned on a 5xx by design — check the application logs.' },
        0:   { cls: 'state-5xx', icon: '■', title: 'Cannot reach the server',
               detail: 'The request did not complete. The service may be restarting, or a gateway between you and it is down.' }
    };
    const m = map[err.status] ?? map[500];
    return `<div class="state ${m.cls}">
      <div class="state-icon" aria-hidden="true">${m.icon}</div>
      <div class="state-title">${err.status ? err.status + ' · ' : ''}${esc(m.title)}</div>
      <div class="state-detail">${esc(m.detail)}${err.message ? `<br><span class="mono" style="font-size:12px">${esc(err.message)}</span>` : ''}</div>
      <div class="state-actions">
        <button class="btn btn-sm" data-retry>Retry</button>
        ${err.status === 403 && requiredRole ? `<span class="chip">requires ${esc(requiredRole)}</span>` : ''}
      </div>
    </div>`;
}

/* ── Views ───────────────────────────────────────────────────────────────────────────────────
   Each view is an async function returning HTML. Failures surface as an in-card state rather than
   an empty page, so one failing panel never blanks the console. */
const views = {};

views.overview = async () => {
    /* Cache hit ratio is deliberately not fetched here: it lives on the PostgreSQL stats view, where it is
       shown with low-ratio highlighting and alongside the other table statistics it has to be read against. */
    const settled = await Promise.allSettled([
        api('/fenced-locks'),
        api('/durable-queues'),
        api('/event-store/subscriptions'),
        api('/event-store/cdc/status')
    ]);
    const [locks, queues, subs, cdc] = settled.map((r) => (r.status === 'fulfilled' ? r.value : null));
    const firstError = settled.find((r) => r.status === 'rejected')?.reason;

    const held = locks ? locks.filter((l) => l.currentToken != null).length : null;

    return `
    ${firstError ? `<div class="banner banner-warning"><span aria-hidden="true">▲</span>
      <div>Some panels could not be loaded (${firstError.status || 'unreachable'}). The rest of the dashboard is unaffected.</div></div>` : ''}

    <div class="kpi-row">
      ${tile('Locks held', locks ? `${held} <span class="tile-sub" style="font-size:13px">/ ${locks.length}</span>` : nil())}
      ${tile('Queues', queues ? queues.length : nil())}
      ${tile('Subscriptions', subs ? subs.length : nil())}
      ${tile('CDC', cdc ? badge(cdc.availability.state === 'ACTIVE' ? 'good' : 'warning', cdc.availability.state) : nil(),
             cdc ? 'slot ' + esc(cdc.availability.slotName ?? '—') : '')}
      ${tile('CDC interruptions', cdc && cdc.interruptions ? num(cdc.interruptions.count) : nil(),
             cdc && cdc.interruptions ? (cdc.interruptions.ongoing ? 'ongoing' : 'recovered on their own') : '',
             cdc && cdc.interruptions ? cdc.interruptions.count > 0 : false)}
      ${tile('CDC fallbacks', cdc ? num(cdc.availability.fallbackCount) : nil(), 'subscription switches to polling',
             cdc ? cdc.availability.fallbackCount > 0 : false)}
    </div>

    ${card('Subscription lag', subs
        ? table([{ label: 'Subscriber' }, { label: 'Aggregate type' }, { label: 'Current global order', num: true }],
                subs.map((s) => `<tr><td>${esc(s.subscriberId)}</td><td>${esc(s.aggregateType)}</td>
                  <td class="num">${num(s.currentGlobalOrder)}</td></tr>`),
                { empty: 'No active subscriptions' })
        : errorState(settled[2].reason, 'essentials_subscription_reader'), 'highest order loaded on demand', true)}`;
};

views.locks = async () => {
    let locks;
    try {
        locks = await api('/fenced-locks');
    } catch (e) {
        return card('Fenced locks', errorState(e, 'essentials_lock_reader'), 'GET /fenced-locks', true);
    }

    const rows = locks.map((l) => {
        const held = l.currentToken != null;
        return `<tr>
      <td class="mono">${esc(l.lockName)}</td>
      <td>${held ? badge('good', 'Held') : badge('neutral', 'Free')}</td>
      <td class="num">${num(l.currentToken)}</td>
      <td>${l.lockedByLockManagerInstanceId ? esc(l.lockedByLockManagerInstanceId) : nil()}</td>
      <td>${ts(l.lockAcquiredTimestamp)}</td>
      <td>${ts(l.lockLastConfirmedTimestamp)}</td>
      <td class="actions"><button class="btn btn-sm btn-danger" data-act="release" data-name="${esc(l.lockName)}"
        ${held && CAN.writeLocks ? '' : 'disabled'}
        ${CAN.writeLocks ? '' : 'title="Requires essentials_lock_writer"'}>Release</button></td>
    </tr>`;
    });

    return card('Fenced locks', table([
        { label: 'Lock name' }, { label: 'Status' }, { label: 'Token', num: true }, { label: 'Held by' },
        { label: 'Acquired' }, { label: 'Last confirmed' }, { label: '', width: '96px', sticky: true }
    ], rows, { empty: 'No fenced locks exist yet' }), 'GET /fenced-locks', true);
};

let queueState = { queue: null, tab: 'queued', sortOrder: 'ASC' };

/* The parameterised aggregate endpoints need an aggregate type and a logical aggregate id. The type comes from the
   statistics endpoints, which report per aggregate type; there is no endpoint listing logical aggregate ids, so that
   one is typed in. generation is set by picking a row. */
let aggregateState = { type: null, logicalId: '', generation: null, archivedGeneration: null, includePayload: false };

views.queues = async () => {
    let names;
    try {
        names = await api('/durable-queues');
    } catch (e) {
        return card('Durable queues', errorState(e, 'essentials_queue_reader'), 'GET /durable-queues', true);
    }
    if (!names.length) return card('Durable queues', '<div class="empty">No queues exist yet</div>', null, true);

    if (!queueState.queue || !names.includes(queueState.queue)) queueState.queue = names[0];
    const q = queueState.queue;
    const dead = queueState.tab === 'dead';
    const sort = queueState.sortOrder;

    /* Both list endpoints are called literally, query string included, rather than assembled from
       fragments — the contract parity gate verifies these paths by static inspection, so anything it
       cannot read is effectively unverified. */
    const settled = await Promise.allSettled([
        dead ? api(`/durable-queues/queues/${encodeURIComponent(q)}/dead-letter-messages?sortOrder=${sort}&startIndex=0&pageSize=100`)
             : api(`/durable-queues/queues/${encodeURIComponent(q)}/messages?sortOrder=${sort}&startIndex=0&pageSize=100`),
        api(`/durable-queues/queues/${encodeURIComponent(q)}/messages/count`),
        api(`/durable-queues/queues/${encodeURIComponent(q)}/dead-letter-messages/count`),
        api(`/durable-queues/queues/${encodeURIComponent(q)}/statistics`)
    ]);
    const [messages, queuedCount, deadCount, stats] = settled.map((r) => (r.status === 'fulfilled' ? r.value : null));

    const msgRow = (m) => `<tr data-msg="${esc(m.id)}">
      <td><button class="link" data-msg="${esc(m.id)}">${esc(String(m.id).slice(0, 18))}…</button></td>
      <td class="truncate mono">${m.payload == null
            ? `<span class="nil" title="Requires essentials_queue_payload_reader">redacted</span>`
            : `<button class="link" data-msg="${esc(m.id)}" title="View full payload">${esc(m.payload)}</button>`}</td>
      <td>${ts(m.addedTimestamp)}</td>
      <td class="num">${m.totalDeliveryAttempts}</td>
      <td class="num">${m.redeliveryAttempts}</td>
      <td class="truncate">${m.lastDeliveryError ? badge('serious', m.lastDeliveryError) : nil()}</td>
      <td>${m.isBeingDelivered ? badge('warning', 'Delivering') : m.isDeadLetterMessage ? badge('critical', 'Dead letter') : badge('neutral', 'Queued')}</td>
      <td class="actions">
        ${m.referencedAggregateType
            ? `<button class="btn btn-sm" data-causation-aggregate-type="${esc(m.referencedAggregateType)}"
                       data-causation-aggregate-id="${esc(m.orderedMessageKey)}"
                       title="The event this message refers to: ${esc(m.referencedAggregateType)} ${esc(m.orderedMessageKey)} #${esc(String(m.orderedMessageOrder))}">Causation</button>`
            : ''}
        ${m.isDeadLetterMessage
            ? `<button class="btn btn-sm" data-act="resurrect" data-name="${esc(m.id)}" ${CAN.writeQueues ? '' : 'disabled'}>Resurrect</button>`
            : `<button class="btn btn-sm" data-act="dlq" data-name="${esc(m.id)}" ${CAN.writeQueues ? '' : 'disabled'}>Dead-letter</button>`}
        <button class="btn btn-sm btn-danger" data-act="delete" data-name="${esc(m.id)}" ${CAN.writeQueues ? '' : 'disabled'}>Delete</button>
      </td>
    </tr>`;

    const cols = [
        { label: 'Entry id' }, { label: 'Payload' }, { label: 'Added' },
        { label: 'Attempts', num: true }, { label: 'Redel.', num: true }, { label: 'Last error' },
        { label: 'State' }, { label: '', width: '250px', sticky: true }
    ];

    return `
    <div class="toolbar">
      <label>Queue
        <select id="queueSelect">${names.map((n) => `<option ${n === q ? 'selected' : ''}>${esc(n)}</option>`).join('')}</select>
      </label>
      <div class="tabs" role="tablist">
        <button class="tab" role="tab" aria-selected="${!dead}" data-qtab="queued">Queued${queuedCount ? ` (${queuedCount.total})` : ''}</button>
        <button class="tab" role="tab" aria-selected="${dead}" data-qtab="dead">Dead letters${deadCount ? ` (${deadCount.total})` : ''}</button>
      </div>
      <label><input type="text" id="entryLookup" placeholder="Find by queue entry id" size="26"></label>
      <div class="spacer"></div>
      <label>Sort
        <select id="sortSelect">
          <option ${queueState.sortOrder === 'ASC' ? 'selected' : ''}>ASC</option>
          <option ${queueState.sortOrder === 'DESC' ? 'selected' : ''}>DESC</option>
        </select>
      </label>
      <button class="btn btn-sm btn-danger" data-act="purge" data-name="${esc(q)}" ${CAN.writeQueues ? '' : 'disabled'}>Purge queue</button>
    </div>

    <div class="kpi-row">
      ${tile('Queued', queuedCount ? num(queuedCount.total) : nil(), 'cluster-wide')}
      ${tile('Dead letters', deadCount ? num(deadCount.total) : nil(), 'cluster-wide', deadCount ? deadCount.total > 0 : false)}
      ${tile('In flight', stats ? (stats.depth.messagesBeingDelivered == null ? 'unknown' : num(stats.depth.messagesBeingDelivered)) : nil(),
             stats && stats.depth.messagesBeingDelivered == null ? 'not counted by this queue implementation' : 'cluster-wide')}
      ${tile('Oldest ready', stats ? millis(stats.depth.oldestReadyMessageAgeMillis) : nil(),
             'cluster-wide', !!(stats && stats.depth.oldestReadyMessageAgeMillis && stats.depth.messagesBeingDelivered === 0))}
    </div>

    <div class="notice"><strong>Delivery figures below cover this instance only.</strong> The queue itself is shared
      through the database, so another instance may be draining it while these read zero. A restart resets them.</div>

    <div class="kpi-row">
      ${tile('Handled', stats && stats.instance ? num(stats.instance.messagesHandled) : nil(), 'this instance')}
      ${tile('Retried', stats && stats.instance ? num(stats.instance.messagesRetried) : nil(), 'this instance')}
      ${tile('Dead-lettered', stats && stats.instance ? num(stats.instance.messagesDeadLettered) : nil(), 'this instance')}
      ${tile('Avg handler time', stats && stats.instance ? millis(stats.instance.averageHandlerDurationMillis) : nil(), 'this instance')}
    </div>
    ${stats && stats.instance && stats.instance.lastFailureReason
      ? `<div class="notice">Last failure on this instance ${ts(stats.instance.lastFailureAt)}: ${esc(stats.instance.lastFailureReason)}</div>`
      : ''}

    ${card(dead ? 'Dead-letter messages' : 'Queued messages',
        messages ? table(cols, messages.map(msgRow), { empty: dead ? 'No dead-letter messages' : 'No queued messages' })
                 : errorState(settled[0].reason, 'essentials_queue_reader'),
        dead ? 'GET /durable-queues/queues/{queueName}/dead-letter-messages'
             : 'GET /durable-queues/queues/{queueName}/messages', true)}`;
};

/* Statistics are collected in memory by the instance that runs a subscription, while resume points come from the
   database and therefore cover every instance. The two are joined per row but labelled apart, so a subscription
   owned by another instance reads as "elsewhere" rather than as a stalled one. */
const subscriptionKey = (subscriberId, aggregateType) => `${subscriberId} ${aggregateType}`;

/* A subscription halted by its error policy (mode STOP) stays active - it keeps its lock and its resume point is still
   checkpointed - so "Active" would read as healthy. stoppedByErrorPolicy replaces that badge until it is resumed or started again. */
function subscriptionState(s) {
    if (!s.runningInThisInstance) return badge('neutral', 'Other instance');
    const chips = [s.stoppedByErrorPolicy ? badge('critical', 'Stopped by error policy')
                 : s.active ? badge('good', 'Active') : badge('warning', 'Inactive')];
    if (s.exclusive) chips.push(`<span class="chip">exclusive</span>`);
    if (s.inTransaction) chips.push(`<span class="chip">in-transaction</span>`);
    if (s.tenant) chips.push(`<span class="chip">${esc(s.tenant)}</span>`);
    return chips.join(' ');
}

views.subscriptions = async () => {
    const settled = await Promise.allSettled([
        api('/event-store/subscriptions'),
        api('/event-store/subscriptions/statistics')
    ]);
    if (settled[0].status === 'rejected') {
        return card('Subscriptions', errorState(settled[0].reason, 'essentials_subscription_reader'),
            'GET /event-store/subscriptions', true);
    }
    const subs = settled[0].value;
    const stats = settled[1].status === 'fulfilled' ? settled[1].value : [];
    const byKey = new Map(stats.map((s) => [subscriptionKey(s.subscriberId, s.aggregateType), s]));

    const runningHere = subs.filter((s) => s.runningInThisInstance).length;
    const stopped = subs.filter((s) => s.stoppedByErrorPolicy).length;
    const failures = stats.reduce((total, s) => total + s.eventHandling.failures, 0);
    const replays = stats.reduce((total, s) => total + s.reset.resets, 0);

    const rows = subs.map((s, i) => {
        const stat = byKey.get(subscriptionKey(s.subscriberId, s.aggregateType));
        return `<tr>
      <td>${esc(s.subscriberId)}</td>
      <td><span class="chip">${esc(s.aggregateType)}</span></td>
      <td>${subscriptionState(s)}</td>
      <td class="num">${s.durableResumePointPresent ? num(s.currentGlobalOrder) : nil('none')}</td>
      <td class="num">${num(s.inMemoryGlobalOrder)}</td>
      <td class="num">${stat ? num(stat.eventHandling.eventsHandled) : nil()}</td>
      <td class="num">${stat && stat.eventHandling.failures > 0
            ? badge('critical', num(stat.eventHandling.failures)) : stat ? num(0) : nil()}</td>
      <td class="num" id="hi${i}">${nil('not loaded')}</td>
      <td>${ts(s.lastUpdated)}</td>
      <td class="actions"><button class="btn btn-sm" data-hi="${i}" data-agg="${esc(s.aggregateType)}">Load highest</button>
        <button class="btn btn-sm" data-sub="${esc(s.subscriberId)}" data-sub-agg="${esc(s.aggregateType)}"
          ${stat ? '' : 'disabled title="No statistics are collected for this subscription in this instance"'}>Statistics</button>
        ${s.stoppedByErrorPolicy ? `<button class="btn btn-sm" data-act="resumeSubscription" data-name="${esc(s.subscriberId)}"
          data-aggregate-type="${esc(s.aggregateType)}"
          ${CAN.writeSubscriptions ? '' : 'disabled title="Requires essentials_subscription_writer"'}>Resume</button>` : ''}</td>
    </tr>`;
    });

    return `
    <div class="banner banner-warning">
      <span aria-hidden="true">▲</span>
      <div><strong>Loading the highest global order is expensive.</strong> It scans per aggregate type, so it
      stays on demand per row — calling it frequently affects event-store performance.</div>
    </div>
    <div class="banner banner-info">
      <span aria-hidden="true">○</span>
      <div><strong>Statistics cover this instance only.</strong> Resume points are shared through the database, but
      throughput, failures and lock ownership are counted in memory by the instance running the subscription. An
      exclusive subscription only handles events where it holds its lock, so zero counters elsewhere are expected.
      ${settled[1].status === 'rejected' ? '<em>Statistics could not be loaded for this instance.</em>' : ''}</div>
    </div>
    <div class="kpi-row">
      ${tile('Subscriptions', num(subs.length), 'across all instances')}
      ${tile('Running here', num(runningHere), 'registered in this instance')}
      ${tile('Stopped', num(stopped), 'by their error policy here — handle nothing until resumed or restarted', stopped > 0)}
      ${tile('Handler failures', num(failures), 'since this instance started', failures > 0)}
      ${tile('Replays', num(replays), 'resume-point resets here')}
    </div>
    ${card('Subscriptions', table([
        { label: 'Subscriber' }, { label: 'Aggregate type' }, { label: 'State' },
        { label: 'Durable order', num: true }, { label: 'In-memory order', num: true },
        { label: 'Handled', num: true }, { label: 'Failures', num: true },
        { label: 'Highest persisted', num: true }, { label: 'Last updated' },
        { label: '', width: '210px', sticky: true }
    ], rows, { empty: 'No active subscriptions' }), 'GET /event-store/subscriptions', true)}`;
};

/* The outcome of the last on-demand run, shown above the job lists until the next one. Kept across re-renders: the
   action re-renders the view as soon as the run returns. */
let lastJobRun = null;

const runNowButton = (name) => `<button class="btn btn-sm" data-act="runJob" data-name="${esc(name)}"
      ${CAN.writeScheduler ? '' : 'disabled title="Requires essentials_scheduler_writer"'}>Run now</button>`;

views.scheduler = async () => {
    const settled = await Promise.allSettled([
        api('/scheduler/pg-cron-jobs?startIndex=0&pageSize=100'),
        api('/scheduler/pg-cron-jobs/count'),
        api('/scheduler/executor-jobs?startIndex=0&pageSize=100'),
        api('/scheduler/executor-jobs/count')
    ]);
    const [jobs, jobCount, execJobs] = settled.map((r) => (r.status === 'fulfilled' ? r.value : null));

    const jobRows = (jobs ?? []).map((j) => `<tr>
      <td class="num">${j.jobId}</td>
      <td>${esc(j.jobName ?? '—')}</td>
      <td class="mono">${esc(j.schedule)}</td>
      <td class="truncate mono" title="${esc(j.command)}">${esc(j.command)}</td>
      <td>${esc(j.nodeName)}:${j.nodePort}</td>
      <td>${esc(j.database)}</td>
      <td>${j.active ? badge('good', 'Active') : badge('neutral', 'Paused')}</td>
      <td class="actions">${j.jobName ? runNowButton(j.jobName) : ''}
        <button class="btn btn-sm" data-runs="${j.jobId}" data-job="${esc(j.jobName ?? j.jobId)}">Run details</button></td>
    </tr>`);

    const execRows = (execJobs ?? []).map((e) => `<tr>
      <td>${esc(e.name)}</td>
      <td class="num">${num(e.initialDelay)}</td>
      <td class="num">${num(e.period)}</td>
      <td>${esc(e.unit)}</td>
      <td>${ts(e.scheduledAt)}</td>
      <td class="actions">${runNowButton(e.name)}</td>
    </tr>`);

    const lastRun = lastJobRun && `<div class="notice">
      <strong>Last on-demand run:</strong> <span class="mono">${esc(lastJobRun.jobName)}</span> (${esc(lastJobRun.jobType)})
      ${lastJobRun.succeeded ? badge('good', 'Succeeded') : badge('critical', 'Failed')}
      in ${num(lastJobRun.durationMs)} ms, started ${ts(lastJobRun.startedAt)}
      ${lastJobRun.error ? `<br><span class="mono" style="font-size:12px">${esc(lastJobRun.error)}</span>` : ''}</div>`;

    return `
    ${lastRun || ''}
    ${card('pg_cron jobs', jobs
        ? table([
            { label: 'Job', num: true }, { label: 'Name' }, { label: 'Schedule' }, { label: 'Command' },
            { label: 'Node' }, { label: 'Database' }, { label: 'State' }, { label: '', width: '190px', sticky: true }
        ], jobRows, { empty: 'pg_cron is not installed or exposes no jobs' })
        : errorState(settled[0].reason, 'essentials_scheduler_reader'),
        jobCount ? `${jobCount.total} total` : 'GET /scheduler/pg-cron-jobs', true)}

    <div id="runDetails"></div>

    ${card('Executor jobs', execJobs
        ? table([
            { label: 'Name' }, { label: 'Initial delay', num: true }, { label: 'Period', num: true },
            { label: 'Unit' }, { label: 'Scheduled at' }, { label: '', width: '100px', sticky: true }
        ], execRows, { empty: 'No executor jobs registered' })
        : errorState(settled[2].reason, 'essentials_scheduler_reader'), 'GET /scheduler/executor-jobs', true)}`;
};

/* What the slowest queries are ranked by, and how many are shown. TOTAL_TIME is the default, but on a busy system it
   is dominated by cheap statements that run constantly - queue polling above all - so the ranking is selectable. */
let pgState = { orderBy: 'TOTAL_TIME', limit: 10 };

const QUERY_ORDERS = {
    TOTAL_TIME: ['Total time', 'Where the database spends its time. Favours cheap statements that run constantly, such as queue polling.'],
    MEAN_TIME: ['Mean time', 'Statements that are slow each time they run, however rarely.'],
    MAX_TIME: ['Max time', 'The slowest single execution - outliers such as lock waits.'],
    CALLS: ['Calls', 'The busiest statements.'],
    BLOCKS_READ: ['Blocks read', 'Statements reading the most blocks from outside shared buffers.']
};

/* Section ids are stable identifiers from the API; anything unknown is shown as reported. */
const TABLE_SECTIONS = {
    'event-store': 'Event store',
    subscriptions: 'Event subscriptions and gaps',
    cdc: 'CDC inbox',
    'durable-queues': 'Durable queues',
    'shard-owned-queues': 'Shard-owned queues',
    'fenced-locks': 'Fenced locks',
    aggregates: 'Aggregates',
    infrastructure: 'Infrastructure'
};

const pct = (v) => (v == null ? nil('n/a') : `${Number(v).toFixed(1)}%`);
const cacheCell = (v) => (v == null ? nil('n/a') : v < 90 ? badge('warning', pct(v)) : pct(v));

views.postgresql = async () => {
    const { orderBy, limit } = pgState;
    const settled = await Promise.allSettled([
        api(`/postgresql/query-statistics/slowest?orderBy=${orderBy}&limit=${limit}`),
        api('/postgresql/table-statistics')
    ]);
    const [slow, tables] = settled.map((r) => (r.status === 'fulfilled' ? r.value : null));

    const rankValue = {
        TOTAL_TIME: (q) => q.totalTime, MEAN_TIME: (q) => q.meanTime, MAX_TIME: (q) => q.maxTime,
        CALLS: (q) => q.calls, BLOCKS_READ: (q) => q.sharedBlksRead
    }[orderBy];
    const maxRank = slow?.length ? Math.max(...slow.map(rankValue)) : 0;
    const ms = (v) => `${Number(v).toLocaleString('en-US', { maximumFractionDigits: v < 10 ? 2 : 0 })} ms`;
    const ranked = (q, formatted) => bar(rankValue(q), maxRank, formatted);
    const qRows = (slow ?? []).map((q) => `<tr>
      <td class="truncate mono" title="${esc(q.query ?? '')}">${q.query == null ? nil() : esc(q.query)}</td>
      <td class="num">${orderBy === 'CALLS' ? ranked(q, num(q.calls)) : num(q.calls)}</td>
      <td class="num">${orderBy === 'TOTAL_TIME' ? ranked(q, ms(q.totalTime)) : ms(q.totalTime)}</td>
      <td class="num">${orderBy === 'MEAN_TIME' ? ranked(q, ms(q.meanTime)) : ms(q.meanTime)}</td>
      <td class="num">${orderBy === 'MAX_TIME' ? ranked(q, ms(q.maxTime)) : ms(q.maxTime)}</td>
      <td class="num">${num(q.rows)}</td>
      <td class="num">${orderBy === 'BLOCKS_READ' ? ranked(q, num(q.sharedBlksRead)) : num(q.sharedBlksRead)}</td>
      <td class="num">${cacheCell(q.cacheHitRatio)}</td>
    </tr>`);

    const toolbar = `
    <div class="toolbar">
      <label>Rank queries by
        <select id="pgOrderSelect">${Object.entries(QUERY_ORDERS)
            .map(([k, [label]]) => `<option value="${k}" ${k === orderBy ? 'selected' : ''}>${esc(label)}</option>`).join('')}</select>
      </label>
      <label>Show
        <select id="pgLimitSelect">${[10, 25, 50, 100]
            .map((n) => `<option ${n === limit ? 'selected' : ''}>${n}</option>`).join('')}</select>
      </label>
    </div>`;

    const slowCard = card(`Slowest queries by ${QUERY_ORDERS[orderBy][0].toLowerCase()}`, slow
        ? table([{ label: 'Query' }, { label: 'Calls', num: true }, { label: 'Total', num: true }, { label: 'Mean', num: true },
                 { label: 'Max', num: true }, { label: 'Rows', num: true }, { label: 'Blocks read', num: true }, { label: 'Cache hit', num: true }],
                qRows, { empty: 'pg_stat_statements is not enabled, or has recorded nothing for this database yet' })
        : errorState(settled[0].reason, 'essentials_postgresql_stats_reader'),
        QUERY_ORDERS[orderBy][1], true);

    if (!tables) {
        return toolbar + slowCard + card('Table statistics', errorState(settled[1].reason, 'essentials_postgresql_stats_reader'),
                                         'GET /postgresql/table-statistics', true);
    }

    /* Sizes are compared in bytes - the pretty-printed sizes mix units ("12 kB" against "4 MB") */
    const maxSize = tables.length ? Math.max(...tables.map((t) => t.totalSizeBytes)) : 0;
    const totalBytes = tables.reduce((sum, t) => sum + t.totalSizeBytes, 0);
    const withRatio = tables.filter((t) => t.cacheHitRatio != null);
    const lowest = withRatio.length ? withRatio.reduce((a, b) => (b.cacheHitRatio < a.cacheHitRatio ? b : a)) : null;
    const prettyBytes = (b) => {
        const units = ['B', 'kB', 'MB', 'GB', 'TB'];
        let i = 0;
        while (b >= 1024 && i < units.length - 1) { b /= 1024; i++; }
        return `${b.toLocaleString('en-US', { maximumFractionDigits: i ? 1 : 0 })} ${units[i]}`;
    };
    /* Dead rows worth a look: a fifth of the live rows or more, ignoring tables too small to matter. Queue tables
       churn constantly, so this is the bloat signal that matters most there. */
    const bloated = (t) => t.deadRows > 1000 && t.deadRows >= t.liveRows / 5;
    /* HOT updates touch no index. A low share on a frequently updated table means an update changes an indexed
       column - often by design, as with a status flag - or, only when none does, too little free space per page. */
    const hotRatio = (t) => (t.rowsUpdated ? (100 * t.rowsHotUpdated) / t.rowsUpdated : null);
    const hotCell = (t) => {
        const r = hotRatio(t);
        return r == null ? nil('n/a') : t.rowsUpdated > 1000 && r < 50 ? badge('warning', pct(r)) : pct(r);
    };
    /* Unique and primary-key indexes do their job without being scanned, so only the others count as unused */
    const unusedIndex = (i) => i.idxScan === 0 && !i.unique && !i.primary;
    const allIndexes = tables.flatMap((t) => (t.indexes ?? []).map((i) => ({ ...i, tableName: t.tableName })));
    const unused = allIndexes.filter(unusedIndex);
    const invalid = allIndexes.filter((i) => !i.valid);
    const maxIndexSize = allIndexes.length ? Math.max(...allIndexes.map((i) => i.sizeBytes)) : 0;
    const indexFlags = (i) => [
        i.primary ? badge('neutral', 'primary key') : i.unique ? badge('neutral', 'unique') : '',
        unusedIndex(i) ? badge('warning', 'unused') : '',
        i.valid ? '' : badge('critical', 'invalid')
    ].join(' ');
    /* One place naming everything the tiles and badges flag, so a count is never the end of the trail */
    const sectionOf = (t) => TABLE_SECTIONS[t.section] ?? t.section;
    const showLink = (target) => `<button class="link" data-scroll="${target}">show</button>`;
    const bloatedTables = tables.filter(bloated).sort((a, b) => b.deadRows - a.deadRows);
    const lowCacheTables = withRatio.filter((t) => t.cacheHitRatio < 90).sort((a, b) => a.cacheHitRatio - b.cacheHitRatio);
    const lowHotTables = tables.filter((t) => t.rowsUpdated > 1000 && hotRatio(t) < 50).sort((a, b) => hotRatio(a) - hotRatio(b));
    const attentionPart = (id, title, hint, cols, rows) => (rows.length
        ? `<div class="attention-part" id="${id}"><div class="attention-title">${esc(title)} <span class="card-note">${esc(hint)}</span></div>${table(cols, rows)}</div>`
        : '');
    const attention = [
        attentionPart('pg-attention-bloat', 'Dead-row bloat', 'vacuum is not keeping up, or something holds it back',
            [{ label: 'Table' }, { label: 'Section' }, { label: 'Live rows', num: true }, { label: 'Dead rows', num: true },
             { label: 'Dead / live', num: true }, { label: 'Last vacuum' }],
            bloatedTables.map((t) => `<tr><td class="mono">${esc(t.tableName)}</td><td>${esc(sectionOf(t))}</td>
              <td class="num">${num(t.liveRows)}</td><td class="num">${num(t.deadRows)}</td>
              <td class="num">${t.liveRows ? pct((100 * t.deadRows) / t.liveRows) : nil('n/a')}</td><td>${ts(t.lastVacuum)}</td></tr>`)),
        attentionPart('pg-attention-unused', 'Unused indexes', 'never scanned since the statistics reset - drop candidates',
            [{ label: 'Table' }, { label: 'Index' }, { label: 'Size', num: true }, { label: 'Entries read', num: true }],
            [...unused].sort((a, b) => b.sizeBytes - a.sizeBytes).map((i) => `<tr><td class="mono">${esc(i.tableName)}</td>
              <td class="mono">${esc(i.indexName)}</td><td class="num">${esc(i.size)}</td><td class="num">${num(i.idxTupRead)}</td></tr>`)),
        attentionPart('pg-attention-invalid', 'Invalid indexes', 'left by a failed CREATE INDEX CONCURRENTLY - drop or rebuild',
            [{ label: 'Table' }, { label: 'Index' }, { label: 'Size', num: true }],
            invalid.map((i) => `<tr><td class="mono">${esc(i.tableName)}</td><td class="mono">${esc(i.indexName)}</td>
              <td class="num">${esc(i.size)}</td></tr>`)),
        attentionPart('pg-attention-cache', 'Low cache hit', 'under 90% of block requests served from shared buffers',
            [{ label: 'Table' }, { label: 'Section' }, { label: 'Cache hit', num: true }, { label: 'Total size', num: true }],
            lowCacheTables.map((t) => `<tr><td class="mono">${esc(t.tableName)}</td><td>${esc(sectionOf(t))}</td>
              <td class="num">${pct(t.cacheHitRatio)}</td><td class="num">${esc(t.totalSize)}</td></tr>`)),
        /* Usually by design: an update that changes an indexed column - a status flag in an index, as on the CDC inbox
           and the queue tables - can never be HOT, and fillfactor does not change that. It only helps when no indexed
           column changes and the page is merely full. The table's indexes are listed so the cause can be read off. */
        attentionPart('pg-attention-hot', 'Few HOT updates',
            'expected when updates change an indexed column, such as a status in an index - fillfactor helps only when they do not',
            [{ label: 'Table' }, { label: 'Section' }, { label: 'Updates', num: true }, { label: 'HOT', num: true }, { label: 'Indexes' }],
            lowHotTables.map((t) => `<tr><td class="mono">${esc(t.tableName)}</td><td>${esc(sectionOf(t))}</td>
              <td class="num">${num(t.rowsUpdated)}</td><td class="num">${pct(hotRatio(t))}</td>
              <td class="mono">${(t.indexes ?? []).map((i) => esc(i.indexName)).join('<br>') || nil()}</td></tr>`))
    ].join('');
    const indexDetails = (rows) => {
        const indexes = rows.flatMap((t) => (t.indexes ?? []).map((i) => ({ ...i, tableName: t.tableName })));
        if (!indexes.length) return '';
        const sectionUnused = indexes.filter(unusedIndex).length;
        return `<details class="index-details"><summary>Indexes (${indexes.length})${sectionUnused ? ` · ${badge('warning', `${sectionUnused} unused`)}` : ''}</summary>
          ${table([
              { label: 'Table' }, { label: 'Index' }, { label: 'Size', num: true }, { label: 'Scans', num: true },
              { label: 'Entries read', num: true }, { label: 'Rows fetched', num: true }, { label: 'Cache hit', num: true }, { label: '' }
          ], indexes.map((i) => `<tr>
            <td class="mono">${esc(i.tableName)}</td>
            <td class="mono">${esc(i.indexName)}</td>
            <td>${bar(i.sizeBytes, maxIndexSize, esc(i.size))}</td>
            <td class="num">${num(i.idxScan)}</td>
            <td class="num">${num(i.idxTupRead)}</td>
            <td class="num">${num(i.idxTupFetch)}</td>
            <td class="num">${cacheCell(i.cacheHitRatio)}</td>
            <td>${indexFlags(i)}</td>
          </tr>`))}</details>`;
    };

    const bySection = new Map();
    tables.forEach((t) => bySection.set(t.section, [...(bySection.get(t.section) ?? []), t]));

    const sectionCards = [...bySection.entries()].map(([section, rows]) => card(TABLE_SECTIONS[section] ?? section,
        table([
            { label: 'Table' }, { label: 'Total', num: true }, { label: 'Heap', num: true }, { label: 'Indexes', num: true },
            { label: 'Live rows', num: true }, { label: 'Dead rows', num: true }, { label: 'Seq scans', num: true },
            { label: 'Index scans', num: true }, { label: 'Inserts', num: true }, { label: 'Updates', num: true },
            { label: 'HOT', num: true }, { label: 'Deletes', num: true }, { label: 'Cache hit', num: true }, { label: 'Last vacuum' }
        ], rows.map((t) => `<tr>
          <td class="mono">${esc(t.tableName)}</td>
          <td>${bar(t.totalSizeBytes, maxSize, esc(t.totalSize))}</td>
          <td class="num">${esc(t.tableSize)}</td>
          <td class="num">${esc(t.indexSize)}</td>
          <td class="num">${num(t.liveRows)}</td>
          <td class="num">${bloated(t) ? badge('warning', num(t.deadRows)) : num(t.deadRows)}</td>
          <td class="num">${num(t.seqScan)}</td>
          <td class="num">${num(t.idxScan)}</td>
          <td class="num">${num(t.rowsInserted)}</td>
          <td class="num">${num(t.rowsUpdated)}</td>
          <td class="num">${hotCell(t)}</td>
          <td class="num">${num(t.rowsDeleted)}</td>
          <td class="num">${cacheCell(t.cacheHitRatio)}</td>
          <td>${ts(t.lastVacuum)}</td>
        </tr>`)) + indexDetails(rows),
        `${rows.length} ${rows.length === 1 ? 'table' : 'tables'}`, true)).join('');

    return `${toolbar}
    <div class="kpi-row">
      ${tile('Essentials tables', num(tables.length), 'that exist in this database')}
      ${tile('Total size', prettyBytes(totalBytes), 'tables, indexes and TOAST')}
      ${tile('Lowest cache hit', lowest ? pct(lowest.cacheHitRatio) : nil(),
             lowest ? `${esc(lowest.tableName)}${lowCacheTables.length ? ` · ${showLink('pg-attention-cache')}` : ''}` : 'no block access yet',
             !!(lowest && lowest.cacheHitRatio < 90))}
      ${tile('Dead-row bloat', num(bloatedTables.length),
             `tables with many dead rows${bloatedTables.length ? ` · ${showLink('pg-attention-bloat')}` : ''}`, bloatedTables.length > 0)}
      ${tile('Unused indexes', num(unused.length),
             unused.length ? `${prettyBytes(unused.reduce((sum, i) => sum + i.sizeBytes, 0))} written for nothing · ${showLink('pg-attention-unused')}`
                           : 'every non-unique index is scanned',
             unused.length > 0)}
      ${invalid.length ? tile('Invalid indexes', num(invalid.length), `maintained but never used · ${showLink('pg-attention-invalid')}`, true) : ''}
    </div>

    ${attention ? `<div id="pg-attention">${card('Needs attention', attention, 'what the tiles and badges flag', true)}</div>` : ''}

    ${slowCard}

    <div class="notice">Table counters are cumulative since PostgreSQL's statistics were last reset, not since this
      application started. Cache hit is the share of block requests served from shared buffers. HOT is the share of
      updates that touched no index. An index counts as unused when nothing on this server has scanned it since the
      reset - check that the statistics cover a representative period, and any read replicas, before dropping one.</div>

    ${sectionCards || card('Table statistics', table([], [], { empty: 'None of the Essentials tables exist yet' }), null, true)}`;
};

views.cdc = async () => {
    let c;
    try {
        c = await api('/event-store/cdc/status');
    } catch (e) {
        return card('Change Data Capture', errorState(e, 'essentials_subscription_reader'), 'GET /event-store/cdc/status', true);
    }

    const a = c.availability;
    const i = c.interruptions;
    const s = c.slot;
    const d = c.dispatcher;
    const stateBadge = { ACTIVE: badge('good', 'ACTIVE'), INACTIVE: badge('neutral', 'INACTIVE'), FAILED: badge('critical', 'FAILED') }[a.state]
        ?? badge('warning', a.state);
    const bool = (v) => (v == null ? nil() : v ? badge('good', 'yes') : badge('neutral', 'no'));

    const kv = (obj, fmt = {}) => `<div class="kv">${Object.entries(obj).map(([k, v]) =>
        `<div class="kv-item"><span class="kv-key">${esc(k)}</span>
       <span class="kv-val">${fmt[k] ? fmt[k](v) : v == null ? nil() : typeof v === 'boolean' ? String(v) : esc(String(v))}</span></div>`).join('')}</div>`;

    return `
    ${i && i.count > 0 ? `<div class="banner banner-warning"><span aria-hidden="true">▲</span>
      <div><strong>CDC has been interrupted ${i.count === 1 ? 'once' : num(i.count) + ' times'}${i.ongoing ? ', and still is' : ''}.</strong>
      Last at ${ts(i.lastInterruptedAt)}${i.lastReason ? ': <code class="mono">' + esc(i.lastReason) + '</code>' : ''}${
      !i.ongoing && i.lastRecoveredAt ? ` — active again at ${ts(i.lastRecoveredAt)}` : ''}.
      Subscriptions poll for the duration, so an interruption costs latency, not events. A count that keeps rising
      points at the connection: an idle timeout on a proxy, <code class="mono">wal_sender_timeout</code>, or a
      suspended host.</div></div>` : ''}
    ${a.fallbackCount > 0 && !(i && i.count > 0) ? `<div class="banner banner-warning"><span aria-hidden="true">▲</span>
      <div><strong>Subscriptions have fallen back to polling ${a.fallbackCount === 1 ? 'once' : a.fallbackCount + ' times'} after CDC had been active.</strong>
      In <code class="mono">AUTO</code> mode a fallback is silent by design — polling keeps delivering events, so this
      is the only place it surfaces.</div></div>` : ''}
    ${/* Warm-up polls are the normal startup case and must not look like a fault: subscriptions start before the
          WAL tailer has connected, so each one begins on polling and switches to the CDC bus once it goes active.
          Only worth surfacing at all if CDC never came up, in which case polling is all there is. */
      !a.everActive && a.warmupPollCount > 0 ? `<div class="banner banner-warning"><span aria-hidden="true">▲</span>
      <div><strong>CDC has never become active.</strong> ${num(a.warmupPollCount)} subscription${a.warmupPollCount === 1 ? '' : 's'}
      started on polling and ${a.warmupPollCount === 1 ? 'is' : 'are'} still there. Events keep flowing, but nothing is
      being delivered over CDC — check the slot, the publication and the tailer below.</div></div>` : ''}

    <div class="kpi-row">
      ${tile('Availability', stateBadge, 'changed ' + epoch(a.lastChangedEpochMs))}
      ${tile('Published events', d ? num(d.publishedEvents) : nil(), d ? 'last batch ' + d.lastBatchSize : 'dispatcher not running')}
      ${tile('Poison rows', d ? num(d.poisonRows) : nil(), d && d.poisonRows > 0 ? 'inspect inbox' : null, d ? d.poisonRows > 0 : false)}
      ${tile('Interruptions', i ? num(i.count) : nil(), i ? (i.ongoing ? 'ongoing' : 'last ' + (i.lastInterruptedAt ? ts(i.lastInterruptedAt) : 'never')) : null,
             i ? i.count > 0 : false)}
      ${tile('Fallbacks', num(a.fallbackCount), 'subscription switches to polling', a.fallbackCount > 0)}
      ${tile('Slot WAL', `<span class="is-text">${esc(s.walStatus ?? '—')}</span>`,
             s.safeWalSize != null ? 'safe ' + (s.safeWalSize / 1073741824).toFixed(0) + ' GiB' : null)}
    </div>

    <div class="grid-2">
      ${card('Availability', kv({ state: a.state, slotName: a.slotName, reason: a.reason, lastChanged: epoch(a.lastChangedEpochMs),
                                 everActive: a.everActive, fallbackCount: a.fallbackCount, warmupPollCount: a.warmupPollCount },
        { state: () => stateBadge, lastChanged: (v) => v, reason: (v) => (v == null ? nil('no reason reported') : esc(v)),
          everActive: bool,
          warmupPollCount: (v) => `${num(v)}<span class="tile-sub" style="font-size:12px"> · started before CDC was ready</span>` }))}

      ${i ? card('Interruptions', kv({ count: i.count, ongoing: i.ongoing, lastInterruptedAt: i.lastInterruptedAt,
                                       lastReason: i.lastReason, lastRecoveredAt: i.lastRecoveredAt },
        { count: (v) => num(v), ongoing: (v) => (v ? badge('warning', 'yes') : badge('neutral', 'no')),
          lastInterruptedAt: (v) => (v == null ? nil('never') : ts(v)),
          lastReason: (v) => (v == null ? nil('none') : esc(v)),
          lastRecoveredAt: (v) => (v == null ? nil('—') : ts(v)) }),
        'Kept after CDC recovers — the availability reason is cleared') : ''}

      ${card('Replication slot', kv(s, {
        exists: bool, active: bool, expectedPluginMatches: bool, temporary: bool, failover: bool, synced: bool,
        safeWalSize: (v) => num(v), activePid: (v) => num(v),
        invalidationReason: (v) => (v == null ? nil('none') : badge('critical', v))
      }), 'GET /event-store/cdc/status')}
    </div>

    <div class="grid-2">
      ${card('WAL tailer', c.tailer
        ? kv(c.tailer, { slotLockAcquired: bool, started: bool, messagesReceived: (v) => num(v), inboxWrites: (v) => num(v),
                         lastMessageEpochMs: (v) => epoch(v),
                         inboxWriteFailures: (v) => (v > 0 ? badge('critical', num(v)) : num(v)),
                         handlerFailures: (v) => (v > 0 ? badge('critical', num(v)) : num(v)) })
        : `<div class="empty"><div class="empty-icon" aria-hidden="true">◌</div>
             <div><strong>Not running in this instance</strong></div>
             <div class="card-note" style="margin-top:4px">Only the instance holding the slot lock runs the tailer.
             Events still arrive via the inbox dispatcher.</div></div>`,
        c.tailer ? null : 'tailer = null')}

      ${card('Inbox dispatcher', d
        ? kv(d, { started: bool, stopping: bool, ticks: (v) => num(v), publishedEvents: (v) => num(v),
                  lastTickEpochMs: (v) => epoch(v),
                  poisonRows: (v) => (v > 0 ? badge('serious', num(v)) : num(v)),
                  tickFailures: (v) => (v > 0 ? badge('critical', num(v)) : num(v)),
                  conversionFailures: (v) => (v > 0 ? badge('critical', num(v)) : num(v)),
                  gapExtractionFailures: (v) => (v > 0 ? badge('critical', num(v)) : num(v)) })
        : `<div class="empty"><div class="empty-icon" aria-hidden="true">◌</div>
             <div><strong>Not running in this instance</strong></div></div>`,
        d ? null : 'dispatcher = null')}
    </div>

    ${card('Effective configuration', kv(c.configuration, { enabled: bool }), 'reflected from CdcProperties')}`;
};

/* ── Message detail drawer ───────────────────────────────────────────────────────────────────
   Backs GET /durable-queues/messages/{queueEntryId}. A drawer rather than a modal: triaging dead
   letters means stepping through messages, and a modal forces a close/reopen cycle each time. */
function formatPayload(raw) {
    try {
        return { text: JSON.stringify(JSON.parse(raw), null, 2), kind: 'JSON' };
    } catch {
        return { text: raw, kind: 'text' };
    }
}

function payloadField(m) {
    if (m.payload == null) {
        return `<div class="field">
        <div class="field-label"><span>Payload</span><span class="nil">not returned</span></div>
        <div class="banner banner-info" style="margin:0"><span aria-hidden="true">ℹ</span>
          <div>The payload is withheld because the signed-in caller does not hold
          <code class="mono">essentials_queue_payload_reader</code> or <code class="mono">essentials_admin</code>.
          Every other field on the message is still readable.</div></div>
      </div>`;
    }
    const p = formatPayload(m.payload);
    return `<div class="field">
      <div class="field-label">
        <span>Payload <span class="nil">· ${p.kind} · ${new TextEncoder().encode(m.payload).length} bytes</span></span>
        <span class="field-actions"><button class="btn btn-sm" data-copy>Copy</button></span>
      </div>
      <pre class="code" id="payloadCode">${esc(p.text)}</pre>
    </div>`;
}

let drawerPayload = null;

async function openDrawer(id) {
    const drawer = document.getElementById('drawer');
    drawer.innerHTML = `<div class="drawer-head"><div class="drawer-title" id="drawerTitle">Message detail</div>
      <button class="btn btn-sm" id="drawerClose">Close</button></div>
      <div class="drawer-body">${loadingRows(4, ['60%', '90%', '40%', '70%'])}</div>`;
    drawer.classList.add('is-open');
    document.getElementById('scrim').classList.add('is-open');
    document.querySelectorAll('tbody tr[data-msg]').forEach((tr) => tr.classList.toggle('is-selected', tr.dataset.msg === id));

    let m;
    try {
        m = await api(`/durable-queues/messages/${encodeURIComponent(id)}`);
    } catch (e) {
        drawer.querySelector('.drawer-body').innerHTML = errorState(e, 'essentials_queue_reader');
        return;
    }
    drawerPayload = m.payload;

    const state = m.isBeingDelivered ? badge('warning', 'Delivering')
        : m.isDeadLetterMessage ? badge('critical', 'Dead letter') : badge('neutral', 'Queued');
    const kvItem = (k, v) => `<div class="kv-item"><span class="kv-key">${esc(k)}</span><span class="kv-val">${v}</span></div>`;

    drawer.innerHTML = `
    <div class="drawer-head">
      <div><div class="drawer-title" id="drawerTitle">Message detail ${state}</div>
        <div class="drawer-sub mono">${esc(m.id)}</div></div>
      <button class="btn btn-sm" id="drawerClose" aria-label="Close">Close</button>
    </div>
    <div class="drawer-body">
      ${payloadField(m)}
      ${m.lastDeliveryError ? `<div class="field"><div class="field-label"><span>Last delivery error</span></div>
        <pre class="code is-trace">${esc(m.lastDeliveryError)}</pre></div>` : ''}
      <div class="field">
        <div class="field-label"><span>Delivery</span></div>
        <div class="kv" style="grid-template-columns:1fr">
          ${kvItem('queueName', esc(m.queueName))}
          ${kvItem('addedTimestamp', ts(m.addedTimestamp))}
          ${kvItem('nextDeliveryTimestamp', ts(m.nextDeliveryTimestamp))}
          ${kvItem('deliveryTimestamp', ts(m.deliveryTimestamp))}
          ${kvItem('totalDeliveryAttempts', m.totalDeliveryAttempts)}
          ${kvItem('redeliveryAttempts', m.redeliveryAttempts)}
          ${kvItem('isDeadLetterMessage', String(m.isDeadLetterMessage))}
          ${kvItem('isBeingDelivered', String(m.isBeingDelivered))}
        </div>
      </div>
    </div>
    <div class="drawer-foot">
      ${m.isDeadLetterMessage
        ? `<button class="btn btn-sm" data-act="resurrect" data-name="${esc(m.id)}" ${CAN.writeQueues ? '' : 'disabled'}>Resurrect…</button>`
        : `<button class="btn btn-sm" data-act="dlq" data-name="${esc(m.id)}" ${CAN.writeQueues ? '' : 'disabled'}>Mark as dead letter</button>`}
      <div class="spacer"></div>
      <button class="btn btn-sm btn-danger" data-act="delete" data-name="${esc(m.id)}" ${CAN.writeQueues ? '' : 'disabled'}>Delete message</button>
    </div>`;
    document.getElementById('drawerClose').focus();
}

/* One subscription's statistics, fetched per click rather than joined into the list — the list endpoint already
   carries the summary columns, and the detail is only ever read for one row at a time. */
async function openSubscriptionDrawer(subscriberId, aggregateType) {
    const drawer = document.getElementById('drawer');
    drawer.innerHTML = `<div class="drawer-head"><div class="drawer-title" id="drawerTitle">Subscription statistics</div>
      <button class="btn btn-sm" id="drawerClose">Close</button></div>
      <div class="drawer-body">${loadingRows(4, ['60%', '90%', '40%', '70%'])}</div>`;
    drawer.classList.add('is-open');
    document.getElementById('scrim').classList.add('is-open');

    let s;
    try {
        s = await api(`/event-store/subscriptions/${encodeURIComponent(subscriberId)}/aggregate-types/${encodeURIComponent(aggregateType)}/statistics`);
    } catch (e) {
        drawer.querySelector('.drawer-body').innerHTML = e.status === 404
            ? errorState({ status: 404, error: 'No statistics', message: 'This instance collects no statistics for that subscription.' })
            : errorState(e, 'essentials_subscription_reader');
        return;
    }

    const kvItem = (k, v) => `<div class="kv-item"><span class="kv-key">${esc(k)}</span><span class="kv-val">${v}</span></div>`;
    const field = (label, items) => `<div class="field">
        <div class="field-label"><span>${esc(label)}</span></div>
        <div class="kv" style="grid-template-columns:1fr">${items.join('')}</div>
      </div>`;

    drawer.innerHTML = `
    <div class="drawer-head">
      <div><div class="drawer-title" id="drawerTitle">Subscription statistics</div>
        <div class="drawer-sub mono">${esc(s.subscriberId)} · ${esc(s.aggregateType)}</div></div>
      <button class="btn btn-sm" id="drawerClose" aria-label="Close">Close</button>
    </div>
    <div class="drawer-body">
      <div class="banner banner-info">
        <span aria-hidden="true">○</span>
        <div>Counted in this instance since ${ts(s.statisticsSince)}. A resume-point reset does not clear them.</div>
      </div>
      ${s.eventHandling.lastFailureReason ? `<div class="field"><div class="field-label"><span>Last handler failure</span></div>
        <pre class="code is-trace">${esc(s.eventHandling.lastFailureReason)}</pre></div>` : ''}
      ${field('Event handling', [
        kvItem('eventsHandled', num(s.eventHandling.eventsHandled)),
        kvItem('eventsPublishedToSubscriber', num(s.eventHandling.eventsPublishedToSubscriber)),
        kvItem('failures', num(s.eventHandling.failures)),
        kvItem('lastEventHandledAt', ts(s.eventHandling.lastEventHandledAt)),
        kvItem('lastEventHandledGlobalOrder', num(s.eventHandling.lastEventHandledGlobalOrder)),
        kvItem('averageHandlingTime', millis(s.eventHandling.averageHandlingTimeMillis)),
        kvItem('maxHandlingTime', millis(s.eventHandling.maxHandlingTimeMillis)),
        kvItem('lastFailureAt', ts(s.eventHandling.lastFailureAt)),
        kvItem('lastNumberOfEventsRequested', num(s.eventHandling.lastNumberOfEventsRequested))
    ])}
      ${field('Polling — also under CDC: before CDC is active and on fallback; CDC catch-up not counted', [
        kvItem('polls', num(s.polling.polls)),
        kvItem('pollsWithoutEvents', num(s.polling.pollsWithoutEvents)),
        kvItem('skippedPolls', num(s.polling.skippedPolls)),
        kvItem('lastPollAt', ts(s.polling.lastPollAt)),
        kvItem('lastPollDuration', millis(s.polling.lastPollDurationMillis)),
        kvItem('consecutiveNoPersistedEventsReturned', num(s.polling.consecutiveNoPersistedEventsReturned))
    ])}
      ${s.gaps ? field('Gaps — watch promotedToPermanentGaps: events this subscriber stopped waiting for', [
        kvItem('newTransientGaps', num(s.gaps.newTransientGaps)),
        kvItem('resolvedTransientGaps', num(s.gaps.resolvedTransientGaps)),
        kvItem('promotedToPermanentGaps', num(s.gaps.promotedToPermanentGaps)),
        kvItem('lastNewTransientGapAt', ts(s.gaps.lastNewTransientGapAt)),
        kvItem('lastPromotedToPermanentGapAt', ts(s.gaps.lastPromotedToPermanentGapAt))
    ]) : ''}
      ${field('Fenced lock — exclusive subscriptions only', [
        kvItem('currentlyHeld', String(s.lock.currentlyHeld)),
        kvItem('acquisitions', num(s.lock.acquisitions)),
        kvItem('releases', num(s.lock.releases)),
        kvItem('lastAcquiredAt', ts(s.lock.lastAcquiredAt)),
        kvItem('lastReleasedAt', ts(s.lock.lastReleasedAt))
    ])}
      ${field('Lifecycle and replays', [
        kvItem('starts', num(s.lifecycle.starts)),
        kvItem('stops', num(s.lifecycle.stops)),
        kvItem('lastStartedAt', ts(s.lifecycle.lastStartedAt)),
        kvItem('lastStoppedAt', ts(s.lifecycle.lastStoppedAt)),
        kvItem('resets', num(s.reset.resets)),
        kvItem('lastResetAt', ts(s.reset.lastResetAt)),
        kvItem('lastResetToGlobalOrder', num(s.reset.lastResetToGlobalOrder))
    ])}
    </div>`;
    document.getElementById('drawerClose').focus();
}

function closeDrawer() {
    document.getElementById('drawer').classList.remove('is-open');
    document.getElementById('scrim').classList.remove('is-open');
    document.querySelectorAll('tbody tr.is-selected').forEach((tr) => tr.classList.remove('is-selected'));
}

/* ── Dialogs ─────────────────────────────────────────────────────────────────────────────── */
let dialogConfirm = null;

function openDialog(opts) {
    dialogConfirm = opts.onConfirm ?? null;
    document.getElementById('modal').innerHTML = `
    <div class="modal-head" id="modalTitle">${esc(opts.title)}</div>
    <div class="modal-body">${opts.body}
      ${opts.requireText ? `<label for="confirmText">Type <strong>${esc(opts.requireText)}</strong> to confirm</label>
        <input type="text" id="confirmText" autocomplete="off" spellcheck="false">` : ''}</div>
    <div class="modal-foot">
      <button class="btn btn-sm" id="dialogCancel">Cancel</button>
      <button class="btn btn-sm ${opts.danger ? 'btn-solid-danger' : ''}" id="dialogConfirm" ${opts.requireText ? 'disabled' : ''}>${esc(opts.confirmLabel)}</button>
    </div>`;
    document.getElementById('modal').classList.add('is-open');
    document.getElementById('modalScrim').classList.add('is-open');

    if (opts.requireText) {
        const input = document.getElementById('confirmText');
        input.addEventListener('input', () => {
            document.getElementById('dialogConfirm').disabled = input.value !== opts.requireText;
        });
        input.focus();
    } else {
        /* Cancel takes focus on a destructive dialog — the safe option should be the default one. */
        document.getElementById(opts.danger ? 'dialogCancel' : 'dialogConfirm').focus();
    }
}

function closeDialog() {
    document.getElementById('modal').classList.remove('is-open');
    document.getElementById('modalScrim').classList.remove('is-open');
    dialogConfirm = null;
}

const actions = {
    runJob: (name) => ({
        title: 'Run job now?', danger: false, confirmLabel: 'Run now',
        body: `<p>Runs <code class="mono">${esc(name)}</code> once, now, and waits for it to finish. Its schedule is not
           changed, and the run is not coordinated with a scheduled run of the same job.</p>
           <p>An executor job runs only on the instance holding the scheduler lock - if this request reaches another
           instance it is refused, naming the one that holds it. A pg_cron job's run is not recorded in its run
           details. Only jobs this application's scheduler registered can be run.</p>`,
        run: async () => {
            lastJobRun = await api(`/scheduler/jobs/${encodeURIComponent(name)}/run`, { method: 'POST' });
        }
    }),
    shardRetry: (id) => ({
        title: 'Retry now?', danger: false, confirmLabel: 'Retry',
        body: `<p>Makes <code class="mono">${esc(id)}</code> visible again immediately, ahead of whatever backoff it
           is waiting out. The attempt still counts against the redelivery policy's budget.</p>`,
        run: () => api(`/shard-owned-queues/${encodeURIComponent(shardOwnedState.queue)}/messages/${encodeURIComponent(id)}/retry`, { method: 'POST' })
    }),
    shardDlq: (id) => ({
        title: 'Mark as dead letter?', danger: false, confirmLabel: 'Mark as dead letter',
        body: `<p>Stops delivery attempts for <code class="mono">${esc(id)}</code> and parks it. Reversible.</p>`,
        run: () => api(`/shard-owned-queues/${encodeURIComponent(shardOwnedState.queue)}/messages/${encodeURIComponent(id)}/mark-as-dead-letter`, { method: 'POST' })
    }),
    shardResurrect: (id) => ({
        title: 'Resurrect dead-letter message', danger: false, confirmLabel: 'Resurrect',
        body: `<p>Returns <code class="mono">${esc(id)}</code> to its lane. It re-enters at a fresh sequence, so
           <strong>its id changes</strong> — the old one no longer addresses it.</p>`,
        run: () => api(`/shard-owned-queues/${encodeURIComponent(shardOwnedState.queue)}/messages/${encodeURIComponent(id)}/resurrect`, { method: 'POST' })
    }),
    shardResurrectKey: (key) => ({
        title: 'Resurrect the whole key', danger: false, confirmLabel: 'Resurrect key',
        body: `<p>Returns <strong>every</strong> dead letter of <code class="mono">${esc(key)}</code> to the ordered
           lane, in <code>key_order</code>, in one transaction — so the key resumes where it stopped rather than
           replaying what it already handled.</p>
           <p>This is the way back from a key stopped behind a dead letter. Resurrecting message by message
           works too, but only lowest <code>key_order</code> first: a higher one put back while a lower one is
           still parked is simply parked again.</p>
           <p>If the handler is still broken the first message fails its way back and the key stops again.</p>`,
        run: () => api(`/shard-owned-queues/${encodeURIComponent(shardOwnedState.queue)}/ordered-keys/${encodeURIComponent(key)}/resurrect`, { method: 'POST' })
    }),
    /* Kept units live in the memory of the process whose stop kept them, so this acts on whichever process takes the
       request, and only on a unit a subscription under the given instance id kept; an empty answer is normal elsewhere.
       The answer, naming the instance ids of the process that gave it, is shown on the page (shardOwnedState.lastRelease). */
    shardReleaseKept: (name, data) => ({
        title: 'Release a kept ordered unit?', danger: true, confirmLabel: 'Release unit',
        body: `<p>Releases an ordered unit of <code class="mono">${esc(name)}</code> that a stop kept because a key of it
           was still in its handler, without waiting for that handler any longer: the way out of a handler known to be
           hung before the queue's <code>stuckHandlerTimeout</code> ends the wait. Only a unit a stop of a subscription
           running under the instance id given here kept, and whose lease row still names that instance id, is touched;
           every other unit - one of the same number kept under another instance id included - is left alone.</p>
           <p><strong>Accepts reordering and duplicate delivery for its keys:</strong> each message still in a handler
           is charged an attempt before the release, and dead-lettered if that brings it to its maximum attempts, which
           blocks its key, and whoever takes the unit next delivers the rest again, possibly
           while those handlers still run them.</p>
           <p><strong>Acts on the instance serving this console only</strong> - the one that takes this request, which
           behind a load balancer is not necessarily the one that rendered this page. A kept unit lives in the memory
           of the process whose stop kept it, so use the console of the instance named in the WARN that reported the
           unit kept; any other releases nothing. The request is not passed on to that instance, so behind a load
           balancer open this console on that instance's own address - its pod address, or a tunnel to it such as
           <code>kubectl port-forward</code> - rather than the balancer's. The answer names the instance ids of the
           process that gave it, so it shows whether the request reached the right one.</p>
           <label for="keptInstanceId">Instance id, as that WARN names it</label>
           <input type="text" id="keptInstanceId" autocomplete="off" spellcheck="false">
           <label for="keptUnit">Ordered unit, as that WARN names it</label>
           <input type="number" id="keptUnit" min="0" ${data.units ? `max="${esc(Number(data.units) - 1)}"` : ''} step="1"
                  autocomplete="off">`,
        run: async () => {
            const instanceId = (document.getElementById('keptInstanceId')?.value ?? '').trim();
            if (instanceId === '') {
                throw { status: 400, message: 'Enter the instance id the WARN that reported the unit kept names.' };
            }
            const raw = document.getElementById('keptUnit')?.value ?? '';
            const unit = Number(raw);
            if (raw.trim() === '' || !Number.isInteger(unit) || unit < 0) {
                throw { status: 400, message: 'Enter the ordered unit as a whole number, as the WARN that reported it kept names it.' };
            }
            const answer = await api(`/shard-owned-queues/${encodeURIComponent(name)}/ordered-units/${encodeURIComponent(unit)}/release-kept?instanceId=${encodeURIComponent(instanceId)}`, { method: 'POST' });
            shardOwnedState.lastRelease = { queue: name, unit, instanceId, answeredBy: answer?.answeredBy ?? [], results: answer?.releases ?? [] };
        }
    }),
    shardDelete: (id) => ({
        title: 'Delete message?', danger: true, confirmLabel: 'Delete message',
        body: `<p>Permanently removes <code class="mono">${esc(id)}</code>. The payload is not recoverable
           afterwards — copy it from the detail drawer first if it may be needed.</p>`,
        run: () => api(`/shard-owned-queues/${encodeURIComponent(shardOwnedState.queue)}/messages/${encodeURIComponent(id)}`, { method: 'DELETE' })
    }),
    shardPurge: (name) => ({
        title: 'Purge queue?', danger: true, confirmLabel: 'Purge queue',
        body: `<p>Deletes every message in <code class="mono">${esc(name)}</code> — both lanes and the dead-letter
           table. Not recoverable.</p>`,
        run: () => api(`/shard-owned-queues/${encodeURIComponent(name)}/messages`, { method: 'DELETE' })
    }),
    /* The event-log subscription operations answer from the database, so they act on whichever instance takes the
       request; a retry or discard is stored on the parked head and served by the instance running the subscription. */
    eventLogRetry: (globalOrder, data) => ({
        title: 'Retry parked head?', danger: false, confirmLabel: 'Retry',
        body: `<p>Retries the parked head at global order <code class="mono">${esc(globalOrder)}</code> of
           ${eventLogKeyLabel(eventLogKeyOf(data))}. If it succeeds, the events of its aggregate held behind it are
           handled next. If it fails again it stays parked.</p>
           <p>The request is stored on the head: the instance running the subscription serves it at once when that is
           the instance taking this request, else at its next parked check.</p>`,
        run: async () => {
            const k = eventLogKeyOf(data);
            const answer = await api(`/event-log/subscriptions/${encodeURIComponent(k.subscriber)}/aggregate-types/${encodeURIComponent(k.aggregateType)}/parked-events/${encodeURIComponent(globalOrder)}/retry?instanceName=${encodeURIComponent(k.instanceName)}`, { method: 'POST' });
            eventLogState.lastRequest = { key: k, action: 'Retry', globalOrder: Number(globalOrder), result: answer?.result };
        }
    }),
    eventLogDiscard: (globalOrder, data) => ({
        title: 'Discard parked head?', danger: true, confirmLabel: 'Discard event',
        body: `<p>Deletes the parked head at global order <code class="mono">${esc(globalOrder)}</code> of
           ${eventLogKeyLabel(eventLogKeyOf(data))} <strong>without handling it</strong>. The subscriber never sees
           that event; the events of its aggregate held behind it are handled next.</p>
           <p>The request is stored on the head and served as a retry is.</p>`,
        run: async () => {
            const k = eventLogKeyOf(data);
            const answer = await api(`/event-log/subscriptions/${encodeURIComponent(k.subscriber)}/aggregate-types/${encodeURIComponent(k.aggregateType)}/parked-events/${encodeURIComponent(globalOrder)}/discard?instanceName=${encodeURIComponent(k.instanceName)}`, { method: 'POST' });
            eventLogState.lastRequest = { key: k, action: 'Discard', globalOrder: Number(globalOrder), result: answer?.result };
        }
    }),
    /* Bulk requests: stored on every parked head of the subscription in one statement, terminal heads included, and
       served by the instance running it a few heads per pass. The answer says how many heads it was stored on. */
    eventLogRetryAll: (subscriber, data) => ({
        title: 'Retry all parked heads?', danger: false, confirmLabel: 'Retry all',
        body: `<p>Retries every parked head of ${eventLogKeyLabel(eventLogKeyOf(data))}
           (<strong>${esc(data.elParkedHeads)}</strong> now), terminal ones included. A head that succeeds releases the
           events of its aggregate held behind it; one that fails again stays parked.</p>
           <p>The request is stored on every head and served by the instance running the subscription, a few heads at a
           time. Retrying heads are also retried by the engine on their own; this does not wait for their next retry.</p>`,
        run: async () => {
            const k = eventLogKeyOf(data);
            const answer = await api(`/event-log/subscriptions/${encodeURIComponent(k.subscriber)}/aggregate-types/${encodeURIComponent(k.aggregateType)}/parked-events/retry-all?instanceName=${encodeURIComponent(k.instanceName)}`, { method: 'POST' });
            eventLogState.lastRequest = { key: k, action: 'Retry all', bulk: answer };
        }
    }),
    eventLogDiscardAll: (subscriber, data) => ({
        title: 'Discard all parked heads?', danger: true, confirmLabel: 'Discard all', requireText: data.elSubscriber,
        body: `<p>Deletes every parked head of ${eventLogKeyLabel(eventLogKeyOf(data))}
           (<strong>${esc(data.elParkedHeads)}</strong> now) <strong>without handling them</strong>. The subscriber never
           sees those events; the events of their aggregates held behind them are handled next. Not recoverable.</p>
           <p>The request is stored on every head and served as a retry is.</p>`,
        run: async () => {
            const k = eventLogKeyOf(data);
            const answer = await api(`/event-log/subscriptions/${encodeURIComponent(k.subscriber)}/aggregate-types/${encodeURIComponent(k.aggregateType)}/parked-events/discard-all?instanceName=${encodeURIComponent(k.instanceName)}`, { method: 'POST' });
            eventLogState.lastRequest = { key: k, action: 'Discard all', bulk: answer };
        }
    }),
    /* "The head" is not an operation of the contract: it is the row's resume point plus its lag, read again when the
       reset is confirmed, so the figure is no older than the click. */
    eventLogReset: (subscriber, data) => ({
        title: 'Reset resume point?', danger: true, confirmLabel: 'Reset',
        body: `<p>Moves the resume point of ${eventLogKeyLabel(eventLogKeyOf(data))} and <strong>deletes its parked events
           and waiting requests</strong>. Moving it back replays events to the subscriber; moving it forward skips them.
           The instance running the subscription picks the new resume point up. Current resume point:
           <code class="mono">${esc(data.elResumePoint)}</code>.</p>
           <label><input type="radio" name="eventLogResetTo" value="order" checked> To a global order</label>
           <label for="eventLogResumeFrom">First global order to handle after the reset</label>
           <input type="number" id="eventLogResumeFrom" min="1" step="1" value="${esc(data.elResumePoint)}" autocomplete="off">
           <label><input type="radio" name="eventLogResetTo" value="head" ${data.elLag === '' ? 'disabled' : ''}>
             To the head - skip every event of the aggregate type not yet handled${data.elLag === ''
               ? ' (unavailable: the lag is unknown, the aggregate type is not registered in the database)' : ''}</label>`,
        run: async () => {
            const k = eventLogKeyOf(data);
            const sub = encodeURIComponent(k.subscriber);
            const type = encodeURIComponent(k.aggregateType);
            const instance = encodeURIComponent(k.instanceName);
            let resumeFrom;
            if (document.querySelector('input[name="eventLogResetTo"]:checked')?.value === 'head') {
                const current = await api(`/event-log/subscriptions/${sub}/aggregate-types/${type}?instanceName=${instance}`);
                if (current?.lag == null) {
                    throw { status: 409, message: 'The head is unknown: the aggregate type is not registered in the database. Reset to a global order instead.' };
                }
                resumeFrom = Math.max(1, current.resumePoint + current.lag);
            } else {
                const raw = document.getElementById('eventLogResumeFrom')?.value ?? '';
                resumeFrom = Number(raw);
                if (raw.trim() === '' || !Number.isInteger(resumeFrom) || resumeFrom < 1) {
                    throw { status: 400, message: 'Enter the global order to resume from as a whole number of at least 1.' };
                }
            }
            const result = await api(`/event-log/subscriptions/${sub}/aggregate-types/${type}/reset?instanceName=${instance}&resumeFrom=${resumeFrom}`, { method: 'POST' });
            /* reset=false is a 200, not an error: there is no such subscription, and none was created. */
            if (!result?.reset) {
                throw { status: 404, message: 'Not reset: there is no such subscription, and none was created.' };
            }
            eventLogState.after = 0;
            eventLogState.previous = [];
            eventLogState.lastRequest = null;
        }
    }),
    eventLogDeleteInstance: (subscriber, data) => ({
        title: 'Delete retired instance?', danger: true, confirmLabel: 'Delete row', requireText: data.elInstance,
        body: `<p>Deletes the progress row and the parked events of ${eventLogKeyLabel(eventLogKeyOf(data))}. Only for an
           instance that has been retired for good. Not recoverable.</p>
           <p>Refused for a row whose lease is held, and for one the instance taking this request runs.</p>`,
        run: async () => {
            const k = eventLogKeyOf(data);
            const result = await api(`/event-log/subscriptions/${encodeURIComponent(k.subscriber)}/aggregate-types/${encodeURIComponent(k.aggregateType)}/instances/${encodeURIComponent(k.instanceName)}`, { method: 'DELETE' });
            if (!result?.deleted) {
                throw { status: 409, message: 'Not deleted: there is no such per-instance row, its lease is held, or the instance that took the request runs it.' };
            }
            if (sameEventLogKey(eventLogState.selected, k)) eventLogState.selected = null;
            eventLogState.lastRequest = null;
        }
    }),
    resumeSubscription: (subscriberId, data) => ({
        title: 'Resume subscription?', danger: false, confirmLabel: 'Resume',
        body: `<p>Resumes <code class="mono">${esc(subscriberId)}</code> on
           <code class="mono">${esc(data.aggregateType)}</code>, which its error policy stopped. Delivery restarts at the
           failed event, so nothing is skipped - fix the cause first: if the event fails again, the error policy applies
           again and may stop the subscription at the same event.</p>
           <p>Acts on this instance only. An exclusive subscription keeps its fenced lock.</p>`,
        run: async () => {
            const result = await api(`/event-store/subscriptions/${encodeURIComponent(subscriberId)}/aggregate-types/${encodeURIComponent(data.aggregateType)}/resume`, { method: 'POST' });
            /* resumed=false is a 200, not an error: the request reached an instance where the subscription is not stopped
               or not running - behind a load balancer, not necessarily the one that rendered this page. Say so, or the
               page re-renders as if the resume had worked. */
            if (!result?.resumed) {
                throw { status: 409, message: 'Not resumed: the subscription is not stopped by its error policy on the instance that took this request. Reload, and retry against the instance running it.' };
            }
        }
    }),
    release: (name) => ({
        title: 'Release fenced lock?', danger: true, confirmLabel: 'Release lock',
        body: `<p>Releases <code class="mono">${esc(name)}</code>. Whichever instance holds it loses it, and another may
           acquire it immediately — any work in flight under this lock is no longer fenced.</p>`,
        run: () => api(`/fenced-locks/${encodeURIComponent(name)}`, { method: 'DELETE' })
    }),
    delete: (id) => ({
        title: 'Delete message?', danger: true, confirmLabel: 'Delete message',
        body: `<p>Permanently removes <code class="mono">${esc(id)}</code> from its queue. The payload is not
           recoverable afterwards — copy it from the detail drawer first if it may be needed.</p>`,
        run: () => api(`/durable-queues/messages/${encodeURIComponent(id)}`, { method: 'DELETE' })
    }),
    dlq: (id) => ({
        title: 'Mark as dead letter?', danger: false, confirmLabel: 'Mark as dead letter',
        body: `<p>Stops delivery attempts for <code class="mono">${esc(id)}</code> and moves it to the dead-letter
           set. Reversible — it can be resurrected afterwards.</p>`,
        run: () => api(`/durable-queues/messages/${encodeURIComponent(id)}/mark-as-dead-letter`, { method: 'POST' })
    }),
    resurrect: (id) => ({
        title: 'Resurrect dead-letter message', danger: false, confirmLabel: 'Resurrect',
        body: `<p>Re-queues <code class="mono">${esc(id)}</code> for delivery.</p>
           <label for="delay">Delivery delay</label>
           <select id="delay">
             <option value="PT0S">Immediately (PT0S)</option>
             <option value="PT30S">In 30 seconds (PT30S)</option>
             <option value="PT5M">In 5 minutes (PT5M)</option>
             <option value="PT1H">In 1 hour (PT1H)</option>
           </select>`,
        run: () => {
            /* deliveryDelay is required by the contract, so "immediately" is an explicit PT0S. */
            const delay = document.getElementById('delay')?.value ?? 'PT0S';
            return api(`/durable-queues/messages/${encodeURIComponent(id)}/resurrect`, {
                method: 'POST', body: JSON.stringify({ deliveryDelay: delay })
            });
        }
    }),
    purge: (queue) => ({
        title: 'Purge queue?', danger: true, confirmLabel: 'Purge queue', requireText: queue,
        body: `<div class="banner banner-critical" style="margin:0 0 4px"><span aria-hidden="true">■</span>
             <div>Deletes <strong>every</strong> message on <code class="mono">${esc(queue)}</code>, including its dead
             letters. This cannot be undone.</div></div>`,
        run: () => api(`/durable-queues/queues/${encodeURIComponent(queue)}/messages`, { method: 'DELETE' })
    })
};

/* ── Wiring ──────────────────────────────────────────────────────────────────────────────── */

views.aggregates = async () => {
    const settled = await Promise.allSettled([
        api('/aggregate-lifecycle/snapshot-policies'),
        api('/aggregate-lifecycle/closing-books-policies'),
        api('/aggregate-lifecycle-statistics/snapshots'),
        api('/aggregate-lifecycle-statistics/closing-books'),
        api('/aggregate-archive-statistics')
    ]);
    const [snapshotPolicies, closingBooksPolicies, snapshotStats, closingBooksStats, archiveStats] =
        settled.map((r) => (r.status === 'fulfilled' ? r.value : null));
    const failure = (i) => errorState(settled[i].reason, 'essentials_subscription_reader');

    const snapshotPolicyRow = (p) => `<tr>
      <td class="mono">${esc(p.aggregateType)}</td>
      <td class="mono truncate">${esc(p.aggregateImplementationType ?? '')}</td>
      <td>${p.enabled ? badge('good', 'Enabled') : badge('neutral', 'Disabled')}</td>
      <td>${esc(p.mode ?? '')}</td>
      <td class="num">${num(p.everyNEvents)}</td>
      <td>${esc(p.deletionMode ?? '')}</td>
      <td class="num">${num(p.keepLastSnapshots)}</td>
    </tr>`;

    const closingBooksPolicyRow = (p) => `<tr>
      <td class="mono">${esc(p.aggregateType)}</td>
      <td class="mono truncate">${esc(p.aggregateImplementationType ?? '')}</td>
      <td>${p.enabled ? badge('good', 'Enabled') : badge('neutral', 'Disabled')}</td>
      <td>${esc(p.triggerMode ?? '')}</td>
      <td>${esc(p.defaultPolicy ?? '')}</td>
      <td class="num">${num(p.eventThreshold)}</td>
      <td>${esc(p.timeBoundary ?? '')}${p.intervalDays ? esc(` / ${p.intervalDays}d`) : ''}</td>
      <td>${p.zoneId ? esc(p.zoneId) : nil()}</td>
    </tr>`;

    /* timedMetrics, counters and gauges are open maps keyed by metric name, so they are rendered as they arrive
       rather than projected onto fixed columns a future metric would fall outside of. */
    /* Counter and gauge keys arrive as fully-qualified meter names ("essentials.aggregate_closing_books.
       generations_closed"), which pushes the interesting part off the right of the cell. Timed-metric keys are
       already bare suffixes. Only the "essentials.<namespace>." head is dropped — the rest, tag suffix included,
       is left intact so two meters differing only in their leaf or tags stay distinguishable. */
    const metricLabel = (name) => name.replace(/^essentials\.[a-z0-9_]+\./, '');
    /* An epoch-ms gauge is a timestamp, not a magnitude: 1,786,178,687,567 tells an operator nothing. */
    const metricValue = (name, v) => (/_epoch_ms(\[|$)/.test(name) && v > 0
        ? ts(new Date(v).toISOString())
        : num(v));

    const metrics = (st) => {
        const timed = Object.entries(st.timedMetrics ?? {}).map(([name, m]) =>
            `${esc(name)} ${num(m.count)}<span class="tile-sub" style="font-size:12px"> · avg ${
                m.count > 0 ? num(Math.round(m.totalTimeMs / m.count)) : 0} ms · max ${num(Math.round(m.maxTimeMs))} ms</span>`);
        const counters = Object.entries(st.counters ?? {}).map(([name, v]) => `${esc(metricLabel(name))} ${num(v)}`);
        const gauges   = Object.entries(st.gauges ?? {}).map(([name, v]) => `${esc(metricLabel(name))} ${metricValue(name, v)}`);
        const all      = [...timed, ...counters, ...gauges];
        return all.length ? all.join('<br>') : nil('no metrics recorded');
    };

    const statsRow = (st) => `<tr>
      <td class="mono">${esc(st.aggregateType)}</td>
      <td class="mono truncate">${esc(st.aggregateImplementationType ?? '')}</td>
      <td>${metrics(st)}</td>
    </tr>`;

    const archiveStatRow = (st) => `<tr>
      <td class="mono">${esc(st.aggregateType)}</td>
      <td class="num">${num(st.archivedGenerationCount)}</td>
      <td class="num">${st.failedGenerationCount > 0
            ? badge('serious', String(st.failedGenerationCount))
            : num(st.failedGenerationCount)}</td>
      <td class="num">${num(st.totalArchivedEventCount)}</td>
      <td>${ts(st.lastArchivedAt)}</td>
    </tr>`;

    return `
    <div class="kpi-row">
      ${tile('Snapshot policies', snapshotPolicies ? num(snapshotPolicies.length) : nil())}
      ${tile('Closing-books policies', closingBooksPolicies ? num(closingBooksPolicies.length) : nil())}
      ${tile('Types with snapshot metrics', snapshotStats ? num(snapshotStats.length) : nil())}
      ${tile('Types with archives', archiveStats ? num(archiveStats.length) : nil())}
    </div>

    ${card('Snapshot policies',
        snapshotPolicies
            ? table([{ label: 'Aggregate type' }, { label: 'Implementation' }, { label: 'State' }, { label: 'Mode' },
                     { label: 'Every N events', num: true }, { label: 'Deletion' }, { label: 'Keep last', num: true }],
                    snapshotPolicies.map(snapshotPolicyRow), { empty: 'No snapshot policies are registered' })
            : failure(0),
        'GET /aggregate-lifecycle/snapshot-policies', true)}

    ${card('Closing-books policies',
        closingBooksPolicies
            ? table([{ label: 'Aggregate type' }, { label: 'Implementation' }, { label: 'State' }, { label: 'Trigger' },
                     { label: 'Default policy' }, { label: 'Event threshold', num: true }, { label: 'Time boundary' },
                     { label: 'Zone' }],
                    closingBooksPolicies.map(closingBooksPolicyRow), { empty: 'No closing-books policies are registered' })
            : failure(1),
        'GET /aggregate-lifecycle/closing-books-policies', true)}

    ${card('Snapshot statistics',
        snapshotStats
            ? table([{ label: 'Aggregate type' }, { label: 'Implementation' }, { label: 'Metrics' }],
                    snapshotStats.map(statsRow), { empty: 'No snapshot metrics have been recorded' })
            : failure(2),
        'GET /aggregate-lifecycle-statistics/snapshots', true)}

    ${card('Closing-books statistics',
        closingBooksStats
            ? table([{ label: 'Aggregate type' }, { label: 'Implementation' }, { label: 'Metrics' }],
                    closingBooksStats.map(statsRow), { empty: 'No closing-books metrics have been recorded' })
            : failure(3),
        'GET /aggregate-lifecycle-statistics/closing-books', true)}

    ${card('Archive statistics',
        archiveStats
            ? table([{ label: 'Aggregate type' }, { label: 'Archived', num: true }, { label: 'Failed', num: true },
                     { label: 'Events', num: true }, { label: 'Last archived' }],
                    archiveStats.map(archiveStatRow), { empty: 'Nothing has been archived' })
            : failure(4),
        'GET /aggregate-archive-statistics', true)}`;
};

/*
 * The per-instance half of the aggregate surface. Aggregate types are offered from the statistics endpoints; the
 * logical aggregate id has to be typed, because the contract exposes no way to enumerate them.
 */
views.aggregateLookup = async () => {
    let types = [];
    try {
        const [snapshotStats, closingBooksStats] = await Promise.all([
            api('/aggregate-lifecycle-statistics/snapshots'),
            api('/aggregate-lifecycle-statistics/closing-books')
        ]);
        types = [...new Set([...snapshotStats, ...closingBooksStats].map((st) => st.aggregateType))].sort();
    } catch (e) {
        return card('Aggregate lookup', errorState(e, 'essentials_subscription_reader'),
                    'GET /aggregate-lifecycle-statistics/snapshots', true);
    }

    if (aggregateState.type && !types.includes(aggregateState.type)) aggregateState.type = null;
    if (!aggregateState.type) aggregateState.type = types[0] ?? null;
    const type      = aggregateState.type;
    const logicalId = aggregateState.logicalId.trim();

    const toolbar = `
    <div class="toolbar">
      <label>Aggregate type
        <select id="aggregateTypeSelect" ${types.length ? '' : 'disabled'}>
          ${types.map((t) => `<option ${t === type ? 'selected' : ''}>${esc(t)}</option>`).join('')}
        </select>
      </label>
      <label><input type="text" id="aggregateIdInput" placeholder="Logical aggregate id" size="30"
                    value="${esc(aggregateState.logicalId)}"></label>
      <label><input type="checkbox" id="includePayloadToggle" ${aggregateState.includePayload ? 'checked' : ''}>
             Include snapshot payload</label>
      <div class="spacer"></div>
      ${aggregateState.generation != null ? `<span class="chip">generation ${esc(String(aggregateState.generation))}</span>` : ''}
    </div>`;

    if (!type) {
        return toolbar + card('Aggregate lookup',
            '<div class="empty">No aggregate type reports snapshot or closing-books activity yet</div>', null, true);
    }
    if (!logicalId) {
        return toolbar + card('Aggregate lookup',
            `<div class="empty"><div class="empty-icon" aria-hidden="true">◌</div>
             <div>Enter a logical aggregate id to inspect its generations, snapshots and archives</div></div>`, null, true);
    }

    const settled = await Promise.allSettled([
        api(`/aggregate-lifecycle/aggregate-types/${encodeURIComponent(type)}/logical-aggregates/${encodeURIComponent(logicalId)}/closing-books-generations`),
        api(`/aggregate-lifecycle/aggregate-types/${encodeURIComponent(type)}/logical-aggregates/${encodeURIComponent(logicalId)}/closing-books-generations/current`),
        api(`/aggregate-archive/aggregate-types/${encodeURIComponent(type)}/logical-aggregates/${encodeURIComponent(logicalId)}/archived-generations`)
    ]);
    const [generations, current, archived] = settled.map((r) => (r.status === 'fulfilled' ? r.value : null));
    /* 404 is the contract's answer for "no such generation", which is an outcome here rather than a failure. */
    const notFound = (i) => settled[i].status === 'rejected' && settled[i].reason.status === 404;
    const failure  = (i) => errorState(settled[i].reason, 'essentials_subscription_reader');

    const currentGeneration = current?.generation ?? null;

    /* Snapshots are keyed by the *stream* aggregate id, which for a closing-books aggregate is the
       per-generation id (ACC-1#13) and never the logical id. Querying by logical id therefore always came
       back empty for those. An aggregate with no generations has no such split, so its logical id IS its
       stream id and the single lookup below is the right one. */
    const SNAPSHOT_GENERATION_LIMIT = 25;
    const generationsNewestFirst = [...(generations ?? [])].sort((a, b) => b.generation - a.generation);
    const snapshotSources = generationsNewestFirst.length
        ? generationsNewestFirst.slice(0, SNAPSHOT_GENERATION_LIMIT)
              .map((g) => ({ generation: g.generation, aggregateId: g.streamAggregateId }))
        : [{ generation: null, aggregateId: logicalId }];
    const skippedGenerations = Math.max(0, generationsNewestFirst.length - snapshotSources.length);

    const snapshotSettled = await Promise.allSettled(snapshotSources.map((source) =>
        api(`/aggregate-lifecycle/aggregate-types/${encodeURIComponent(type)}/aggregates/${encodeURIComponent(source.aggregateId)}/snapshots?includeSnapshotPayload=${aggregateState.includePayload}`)));
    /* One unreachable generation must not blank the whole panel, so failures are collected and reported
       alongside whatever did resolve. */
    const snapshotFailure = snapshotSettled.find((r) => r.status === 'rejected');
    const snapshots = snapshotSettled.every((r) => r.status === 'rejected') && snapshotSettled.length
        ? null
        : snapshotSettled.flatMap((r, i) => (r.status === 'fulfilled'
            ? (r.value ?? []).map((sn) => ({ ...sn, generation: snapshotSources[i].generation }))
            : []));
    /* Say what was left out. A capped fan-out that stays silent reads as "this aggregate has no older
       snapshots", which is a different statement from "we did not ask". */
    const snapshotNotes = [
        skippedGenerations > 0
            ? `Newest ${snapshotSources.length} of ${generationsNewestFirst.length} generations queried — ${skippedGenerations} older ${skippedGenerations === 1 ? 'generation' : 'generations'} not checked`
            : null,
        snapshotFailure && snapshots
            ? `${snapshotSettled.filter((r) => r.status === 'rejected').length} of ${snapshotSettled.length} generation lookups failed`
            : null
    ].filter(Boolean);
    const snapshotNote = snapshotNotes.length
        ? `<div class="tile-sub" style="padding:0 0 10px">${esc(snapshotNotes.join(' · '))}</div>`
        : '';
    const generationRow = (g) => `<tr>
      <td class="num"><button class="link" data-generation="${esc(String(g.generation))}">${esc(String(g.generation))}</button></td>
      <td class="mono truncate">${esc(g.streamAggregateId)}</td>
      <td>${g.state === 'OPEN' || g.generation === currentGeneration ? badge('good', 'Open') : badge('neutral', 'Closed')}</td>
      <td>${ts(g.openedAt)}</td>
      <td>${ts(g.closedAt)}</td>
    </tr>`;

    const snapshotRow = (sn) => `<tr>
      <td class="num">${sn.generation == null ? nil('n/a') : num(sn.generation)}</td>
      <td class="mono truncate">${esc(sn.aggregateId ?? '')}</td>
      <td class="num">${num(sn.lastIncludedEventOrder)}</td>
      <td class="mono truncate">${esc(sn.aggregateImplementationType ?? '')}</td>
      <td class="truncate mono">${sn.snapshotPayload == null
            ? `<span class="nil" title="Enable 'Include snapshot payload' to load it">not loaded</span>`
            : esc(sn.snapshotPayload)}</td>
    </tr>`;

    const archivedRow = (a) => `<tr>
      <td class="num"><button class="link" data-archived-generation="${esc(String(a.generation))}">${esc(String(a.generation))}</button></td>
      <td>${a.archiveError ? badge('serious', a.status) : badge('good', a.status)}</td>
      <td>${a.format ? esc(a.format) : nil()}</td>
      <td class="num">${num(a.eventCount)}</td>
      <td class="truncate mono">${a.archiveLocation ? esc(a.archiveLocation) : nil()}</td>
      <td>${ts(a.archivedAt)}</td>
    </tr>`;

    let eventStreamCard = '';
    if (aggregateState.generation != null) {
        let stream = null;
        let streamError = null;
        try {
            stream = await api(`/aggregate-lifecycle/aggregate-types/${encodeURIComponent(type)}/logical-aggregates/${encodeURIComponent(logicalId)}/closing-books-generations/${encodeURIComponent(aggregateState.generation)}/event-stream`);
        } catch (e) {
            streamError = e;
        }
        const eventRow = (ev) => `<tr>
          <td class="num">${num(ev.eventOrder)}</td>
          <td class="num">${num(ev.globalEventOrder)}</td>
          <td class="num">${num(ev.eventRevision)}</td>
          <td>${ts(ev.timestamp)}</td>
          <td class="truncate mono">${ev.eventPayload ? esc(ev.eventPayload) : nil()}</td>
          <td class="actions"><button class="btn btn-sm" data-causation-event="${esc(ev.eventId)}">Causation</button></td>
        </tr>`;
        eventStreamCard = card(`Event stream · generation ${aggregateState.generation}`
                + (stream?.partialEventStream ? ' · truncated' : ''),
            stream
                ? table([{ label: 'Event order', num: true }, { label: 'Global order', num: true },
                         { label: 'Revision', num: true }, { label: 'Timestamp' }, { label: 'Payload' },
                         { label: '', width: '110px', sticky: true }],
                        (stream.events ?? []).map(eventRow), { empty: 'The generation holds no events' })
                : streamError?.status === 404
                    ? '<div class="empty">No such generation</div>'
                    : errorState(streamError, 'essentials_subscription_reader'),
            'GET /aggregate-lifecycle/aggregate-types/{aggregateType}/logical-aggregates/{logicalAggregateId}/closing-books-generations/{generation}/event-stream',
            true);
    }

    let archivedDetailCard = '';
    if (aggregateState.archivedGeneration != null) {
        let entry = null;
        let entryError = null;
        try {
            entry = await api(`/aggregate-archive/aggregate-types/${encodeURIComponent(type)}/logical-aggregates/${encodeURIComponent(logicalId)}/archived-generations/${encodeURIComponent(aggregateState.archivedGeneration)}`);
        } catch (e) {
            entryError = e;
        }
        /* Worth its own request rather than reusing the list row: the checksum, the stream aggregate id and above all
           archiveError are what an operator needs when an archive did not complete, and they do not belong in a table. */
        archivedDetailCard = card(`Archive entry · generation ${aggregateState.archivedGeneration}`,
            entry
                ? `<div class="kpi-row">
                     ${tile('Status', entry.archiveError ? badge('serious', entry.status) : badge('good', entry.status))}
                     ${tile('Events', num(entry.eventCount))}
                     ${tile('Format', entry.format ? esc(entry.format) : nil())}
                     ${tile('Archived', ts(entry.archivedAt), entry.closedAt ? `closed ${ts(entry.closedAt)}` : null)}
                   </div>
                   ${table([{ label: 'Field' }, { label: 'Value' }], [
                       `<tr><td>Stream aggregate id</td><td class="mono">${esc(entry.streamAggregateId)}</td></tr>`,
                       `<tr><td>Location</td><td class="mono truncate">${entry.archiveLocation ? esc(entry.archiveLocation) : nil()}</td></tr>`,
                       `<tr><td>Checksum</td><td class="mono truncate">${entry.checksum ? esc(entry.checksum) : nil()}</td></tr>`,
                       `<tr><td>Error</td><td class="mono truncate">${entry.archiveError ? esc(entry.archiveError) : nil('none')}</td></tr>`
                   ])}`
                : entryError?.status === 404
                    ? '<div class="empty">That generation has no archive entry</div>'
                    : errorState(entryError, 'essentials_subscription_reader'),
            'GET /aggregate-archive/aggregate-types/{aggregateType}/logical-aggregates/{logicalAggregateId}/archived-generations/{generation}',
            true);
    }

    return `
    ${toolbar}

    <div class="kpi-row">
      ${tile('Generations', generations ? num(generations.length) : nil())}
      ${tile('Current generation', currentGeneration != null ? num(currentGeneration) : nil(),
             notFound(1) ? 'none open' : null)}
      ${tile('Snapshots', snapshots ? num(snapshots.length) : nil())}
      ${tile('Archived generations', archived ? num(archived.length) : nil())}
    </div>

    ${card('Closing-books generations',
        generations
            ? table([{ label: 'Generation', num: true }, { label: 'Stream aggregate id' }, { label: 'State' },
                     { label: 'Opened' }, { label: 'Closed' }],
                    generations.map(generationRow), { empty: 'No generations exist for this logical aggregate' })
            : failure(0),
        'GET /aggregate-lifecycle/aggregate-types/{aggregateType}/logical-aggregates/{logicalAggregateId}/closing-books-generations', true)}

    ${eventStreamCard}

    ${card('Snapshots',
        snapshots
            ? `${snapshotNote}${table([{ label: 'Generation', num: true }, { label: 'Stream aggregate id' },
                                       { label: 'Last included event order', num: true }, { label: 'Implementation' },
                                       { label: 'Payload' }],
                                      snapshots.map(snapshotRow), { empty: 'No snapshots are stored for this aggregate' })}`
            : errorState(snapshotFailure.reason, 'essentials_subscription_reader'),
        'GET /aggregate-lifecycle/aggregate-types/{aggregateType}/aggregates/{aggregateId}/snapshots', true)}

    ${card('Archived generations',
        archived
            ? table([{ label: 'Generation', num: true }, { label: 'Status' }, { label: 'Format' },
                     { label: 'Events', num: true }, { label: 'Location' }, { label: 'Archived' }],
                    archived.map(archivedRow), { empty: 'Nothing has been archived for this logical aggregate' })
            : failure(2),
        'GET /aggregate-archive/aggregate-types/{aggregateType}/logical-aggregates/{logicalAggregateId}/archived-generations', true)}

    ${archivedDetailCard}`;
};


/* ── Shard-owned queues ──────────────────────────────────────────────────────────────────────
   A different engine with a different contract, so a separate view rather than a tab on the
   durable-queues one. Two things it shows that the other cannot, and one it cannot show:

   OWNERSHIP is the headline, not depth. Every shard has exactly one owning consumer, and the
   failure this engine actually has is a shard nobody owns — messages routed there are never
   delivered while depth looks merely busy. unownedShards is therefore the tile that turns red;
   a deep queue with every shard owned is a working queue under load.

   The two LANES are reported apart because they are separate owners with separate unit spaces:
   the unordered lane spans shardCount, the ordered lane its own fixed routing space, so a single
   combined figure would hide which half is unserved.

   There is no "browse queued messages" list. The engine reads per shard from a cursor and offers
   no listing of live messages, only dead letters and lookup by id — so the view offers exactly
   that rather than a page that would have to invent an order. */
/* lastRelease: the answer to the last "Release kept unit", shown above the cards until the next one. Kept across
   re-renders: the action re-renders the view as soon as the call returns. */
let shardOwnedState = { queue: null, lastRelease: null };

const keptReleaseOutcome = {
    RELEASED: () => badge('warning', 'Released'),
    ALREADY_TAKEN: () => badge('neutral', 'Already taken - nothing released'),
    BUSY: () => badge('neutral', 'Busy - nothing done, ask again'),
    CLAIM_WAIT_TIMED_OUT: () => badge('neutral', 'Waited too long for another release of its lease row - nothing charged or released, ask again')
};

const keptReleaseNotice = (release) => `<div class="notice">
      <strong>Release of kept ordered unit ${num(release.unit)} of instance <span class="mono">${esc(release.instanceId)}</span>,
        ${release.answeredBy.length
            ? `answered by the process with instance id(s) <span class="mono">${release.answeredBy.map(esc).join(', ')}</span>`
            : 'answered with no instance id: no queue of that name is registered on the process that took the request, or its implementation keeps no units'}:</strong>
      ${release.results.length
        ? release.results.map((r) => `<br>${(keptReleaseOutcome[r.outcome] ?? (() => badge('neutral', r.outcome)))()}
            lease row of instance <span class="mono">${esc(r.instanceId)}</span>${r.keysInHandler.length
                ? `; key(s) still in a handler: <span class="mono">${r.keysInHandler.map(esc).join(', ')}</span>,
                   the longest there for ${millis(r.longestInHandlerMillis)}`
                : ''}${r.charged
                ? `; ${num(r.charged)} message(s) in a handler charged an attempt`
                : ''}${(r.deadLetteredKeys ?? []).length
                ? `; ${num(r.deadLetteredKeys.length)} key(s) dead-lettered at their attempt limit:
                   <span class="mono">${r.deadLetteredKeys.map(esc).join(', ')}</span> - each is blocked behind its dead letters
                   until every dead letter of the key is resurrected (Resurrect key, under Dead-letter messages below) or deleted`
                : ''}`).join('')
        : `that process kept no such unit under that instance id with its lease row still held, so nothing was released.
           A kept unit lives in the memory of the process whose stop kept it: use the console of the instance named in
           the WARN that reported it, with the instance id that WARN names.`}</div>`;

const laneBar = (owned, total) => {
    const pct = total > 0 ? Math.round((owned / total) * 100) : 0;
    const tone = owned === total ? 'good' : owned === 0 ? 'critical' : 'warning';
    return `<span class="chip">${owned}/${total}</span> ${badge(tone, `${pct}%`)}`;
};

views.shardOwnedQueues = async () => {
    let names;
    try {
        names = await api('/shard-owned-queues');
    } catch (e) {
        return card('Shard-owned queues', errorState(e, 'essentials_queue_reader'), 'GET /shard-owned-queues', true);
    }
    if (!names.length) {
        return card('Shard-owned queues',
            `<div class="empty">No shard-owned queues are registered. A queue is registered by name with a
             shard count before it can be consumed — this engine will not invent one.</div>`,
            'GET /shard-owned-queues', true);
    }

    if (!shardOwnedState.queue || !names.includes(shardOwnedState.queue)) shardOwnedState.queue = names[0];
    const q = shardOwnedState.queue;

    const settled = await Promise.allSettled([
        api(`/shard-owned-queues/${encodeURIComponent(q)}/status`),
        api(`/shard-owned-queues/${encodeURIComponent(q)}/dead-letter-messages?offset=0&limit=100`),
        api(`/shard-owned-queues/${encodeURIComponent(q)}/statistics`)
    ]);
    const [status, deadLetters, stats] = settled.map((r) => (r.status === 'fulfilled' ? r.value : null));

    const dlqRow = (m) => `<tr data-shard-msg="${esc(m.id)}">
      <td><button class="link" data-shard-msg="${esc(m.id)}">${esc(m.id)}</button></td>
      <td>${m.lane === 'ordered' ? badge('neutral', 'ordered') : badge('neutral', 'unordered')}</td>
      <td class="mono">${m.key ? esc(m.key) : nil()}</td>
      <td class="truncate mono">${m.payload == null
            ? `<span class="nil" title="Requires essentials_queue_payload_reader">redacted</span>`
            : `<button class="link" data-shard-msg="${esc(m.id)}" title="View full payload">${esc(m.payload)}</button>`}</td>
      <td>${ts(m.enqueuedAt)}</td>
      <td class="num">${m.attempts}</td>
      <td class="truncate">${m.blockedByKeyOrder != null
            ? badge('warning', `blocked behind key_order ${m.blockedByKeyOrder}`)
            : (m.lastError ? badge('serious', m.lastError) : nil())}</td>
      <td class="actions">
        <button class="btn btn-sm" data-act="shardResurrect" data-name="${esc(m.id)}" ${CAN.writeQueues ? '' : 'disabled'}>Resurrect</button>
        ${m.key ? `<button class="btn btn-sm" data-act="shardResurrectKey" data-name="${esc(m.key)}"
                           title="Return every dead letter of this key, in key_order"
                           ${CAN.writeQueues ? '' : 'disabled'}>Resurrect key</button>` : ''}
        <button class="btn btn-sm btn-danger" data-act="shardDelete" data-name="${esc(m.id)}" ${CAN.writeQueues ? '' : 'disabled'}>Delete</button>
      </td>
    </tr>`;

    const cols = [
        { label: 'Message id' }, { label: 'Lane' }, { label: 'Key' }, { label: 'Payload' },
        { label: 'Enqueued' }, { label: 'Attempts', num: true }, { label: 'Last error' },
        { label: '', width: '290px', sticky: true }
    ];

    const ownership = status ? `
      <table class="table">
        <thead><tr><th>Lane</th><th>Owned</th><th>Depth</th></tr></thead>
        <tbody>
          <tr><td>Unordered</td><td>${laneBar(status.unorderedShardsOwned, status.shardCount)}</td>
              <td class="num">${num(status.unorderedDepth)}</td></tr>
          <tr><td>Ordered</td><td>${laneBar(status.orderedShardsOwned, status.orderedUnits)}</td>
              <td class="num">${num(status.orderedDepth)}</td></tr>
        </tbody>
      </table>`
        : errorState(settled[0].reason, 'essentials_queue_reader');

    return `
    <div class="toolbar">
      <label>Queue
        <select id="shardQueueSelect">${names.map((n) => `<option ${n === q ? 'selected' : ''}>${esc(n)}</option>`).join('')}</select>
      </label>
      <label><input type="text" id="shardMessageLookup" placeholder="Find by message id (u-3-1042)" size="28"></label>
      <div class="spacer"></div>
      <button class="btn btn-sm" data-act="shardReleaseKept" data-name="${esc(q)}" data-units="${status ? status.orderedUnits : ''}"
              title="Release an ordered unit a stop kept behind a hung handler, on the instance serving this console"
              ${CAN.writeQueues ? '' : 'disabled'}>Release kept unit</button>
      <button class="btn btn-sm btn-danger" data-act="shardPurge" data-name="${esc(q)}" ${CAN.writeQueues ? '' : 'disabled'}>Purge queue</button>
    </div>

    ${shardOwnedState.lastRelease && shardOwnedState.lastRelease.queue === q ? keptReleaseNotice(shardOwnedState.lastRelease) : ''}

    <div class="kpi-row">
      ${tile('Unowned units', status ? num(status.unownedShards) : nil(),
             'Cluster-wide. Messages routed here are never delivered', status ? status.unownedShards > 0 : false)}
      ${tile('Unordered depth', status ? num(status.unorderedDepth) : nil())}
      ${tile('Ordered depth', status ? num(status.orderedDepth) : nil())}
      ${tile('Dead letters', status ? num(status.deadLetteredDepth) : nil(), null,
             status ? status.deadLetteredDepth > 0 : false)}
      ${tile('Instances', status ? `${num(status.liveInstances)}` : nil(),
             status ? `of at most ${status.maxInstances}` : null)}
    </div>

    ${card('Ownership — across the cluster', ownership
        + `<p class="hint">Units with a live owner <em>anywhere</em>, not this instance's share. Read it with
             the delivery counters below, which are this instance's alone: a queue can be fully owned here
             and delivering nothing in the instance you are looking at, because another one holds it.
             A queue consumed through an exclusive subscription — an <code>EventProcessor</code>'s inbox —
             is held by one instance cluster-wide by design, so its siblings consume none of it.</p>`,
        'GET /shard-owned-queues/{queueName}/status', true)}

    ${card('Delivery — this instance', stats
        ? (stats.runningInThisInstance
            ? `<div class="kpi-row">
                 ${tile('Delivered', num(stats.delivered))}
                 ${tile('Handler failures', num(stats.handlerFailures), null, stats.handlerFailures > 0)}
                 ${tile('Retries', `${num(stats.retriesDispatched)} <span class="tile-sub" style="font-size:13px">of ${num(stats.retriesScheduled)} scheduled</span>`)}
                 ${tile('Dead-lettered', num(stats.deadLettered), null, stats.deadLettered > 0)}
                 ${tile('Order violations', num(stats.orderViolations),
                        'A key delivered below its highest key_order so far — see the WARN naming the key', stats.orderViolations > 0)}
               </div>
               <div class="kpi-row">
                 ${tile('Keys blocked', num(stats.keysBlockedByDeadLetter),
                        'A key stopped behind a dead letter and delivers nothing until it is resurrected',
                        stats.keysBlockedByDeadLetter > 0)}
                 ${tile('Parked behind a block', num(stats.messagesPoisonedBehindDeadLetter),
                        'Dead-lettered without ever reaching a handler — large against "Dead-lettered" means ONE message is broken, not the handler',
                        stats.messagesPoisonedBehindDeadLetter > 0)}
               </div>
               <div class="kpi-row">
                 ${tile('Sweep recoveries', num(stats.sweepRecoveries),
                        'Found by the backstop, not the cursor — normal under backlog')}
                 ${tile('Units acquired', num(stats.shardsAcquired))}
                 ${tile('Units released', num(stats.shardsReleased))}
                 ${tile('Leases lost', num(stats.leasesLost),
                        'Rebalancing if during one, fencing if not', stats.leasesLost > 0)}
                 ${tile('Watermark capped', num(stats.watermarkCapped),
                        'Ordered cursor advanced on the clock, not on proof', stats.watermarkCapped > 0)}
               </div>
               <p class="hint">Counted in memory by this instance since it started, and reset by a restart.
                  Another instance serving the same queue reports different numbers, and both are right.</p>
               <p class="hint"><strong>What "delivered" means depends on who feeds the queue.</strong> An
                  <code>EventProcessor</code> forwards every event through its inbox, so there the count is
                  the event rate. A <code>ViewEventProcessor</code> handles events inline and queues only
                  what it could not — a retry, or work held behind one — so there a rising count is a
                  signal, and zero is the healthy state rather than a silent projection.</p>`
            : `<div class="empty">This instance consumes none of this queue, so it has no counters for it.
                 That is not a stalled queue — check <strong>Unowned units</strong> above, which reads the
                 database and covers the whole cluster.</div>`)
        : errorState(settled[2].reason, 'essentials_queue_reader'),
        'GET /shard-owned-queues/{queueName}/statistics', true)}

    ${card('Dead-letter messages',
        deadLetters ? table(cols, deadLetters.map(dlqRow), { empty: 'No dead-letter messages' })
                    : errorState(settled[1].reason, 'essentials_queue_reader'),
        'GET /shard-owned-queues/{queueName}/dead-letter-messages', true)}`;
};


/* The shard-owned engine addresses a message by (queueName, messageId): a MessageId is
   (lane, shard, sequence) and sequences are per shard, so "u-0-1" exists in every queue. There is
   deliberately no resolve-queue-from-id endpoint to fall back on — the queue is part of the address,
   not a convenience — so this drawer always takes both. */
async function openShardOwnedDrawer(queueName, id) {
    const drawer = document.getElementById('drawer');
    drawer.innerHTML = `<div class="drawer-head"><div class="drawer-title" id="drawerTitle">Message detail</div>
      <button class="btn btn-sm" id="drawerClose">Close</button></div>
      <div class="drawer-body">${loadingRows(4, ['60%', '90%', '40%', '70%'])}</div>`;
    drawer.classList.add('is-open');
    document.getElementById('scrim').classList.add('is-open');
    document.querySelectorAll('tbody tr[data-shard-msg]').forEach((tr) => tr.classList.toggle('is-selected', tr.dataset.shardMsg === id));

    let m;
    try {
        m = await api(`/shard-owned-queues/${encodeURIComponent(queueName)}/messages/${encodeURIComponent(id)}`);
    } catch (e) {
        drawer.querySelector('.drawer-body').innerHTML = errorState(e, 'essentials_queue_reader');
        return;
    }
    drawerPayload = m.payload;

    const kvItem = (k, v) => `<div class="kv-item"><span class="kv-key">${esc(k)}</span><span class="kv-val">${v}</span></div>`;
    drawer.innerHTML = `<div class="drawer-head"><div class="drawer-title">Message detail</div>
        <button class="btn btn-sm" id="drawerClose">Close</button></div>
      <div class="drawer-body">
        <div class="kv">
          ${kvItem('Id', `<span class="mono">${esc(m.id)}</span>`)}
          ${kvItem('Queue', esc(String(m.queueName)))}
          ${kvItem('Lane', badge('neutral', esc(m.lane)))}
          ${kvItem('Shard', String(m.shard))}
          ${kvItem('Sequence', String(m.sequence))}
          ${kvItem('Key', m.key ? `<span class="mono">${esc(m.key)}</span>` : nil())}
          ${kvItem('Attempts', String(m.attempts))}
          ${kvItem('Enqueued', ts(m.enqueuedAt))}
          ${kvItem('Visible at', ts(m.visibleAt))}
          ${kvItem('State', m.isDeadLetter ? badge('critical', 'Dead letter') : badge('neutral', 'Queued'))}
          ${kvItem('Last error', m.lastError ? badge('serious', esc(m.lastError)) : nil())}
        </div>
        ${card('Payload', m.payload == null
            ? `<div class="empty">Withheld — requires essentials_queue_payload_reader</div>`
            : `<pre class="payload mono">${esc(m.payload)}</pre>
               <button class="btn btn-sm" data-copy="1">Copy</button>`,
            'GET /shard-owned-queues/{queueName}/messages/{messageId}', true)}
        <div class="drawer-actions">
          <button class="btn btn-sm" data-act="shardRetry" data-name="${esc(m.id)}" ${CAN.writeQueues ? '' : 'disabled'}>Retry now</button>
          ${m.isDeadLetter
            ? `<button class="btn btn-sm" data-act="shardResurrect" data-name="${esc(m.id)}" ${CAN.writeQueues ? '' : 'disabled'}>Resurrect</button>`
            : `<button class="btn btn-sm" data-act="shardDlq" data-name="${esc(m.id)}" ${CAN.writeQueues ? '' : 'disabled'}>Dead-letter</button>`}
          <button class="btn btn-sm btn-danger" data-act="shardDelete" data-name="${esc(m.id)}" ${CAN.writeQueues ? '' : 'disabled'}>Delete</button>
        </div>
      </div>`;
}

/* ── Event-log subscriptions ─────────────────────────────────────────────────────────────────
   The new event store engine's subscriptions, read from the database, so any instance answers for all of them. A
   subscription is keyed by (subscriber, aggregate type, instance name); an exclusive subscription's instance name is
   empty, and the contract takes it as an optional instanceName query parameter rather than a path segment. The engine
   is optional: without it every path answers 404, which the list shows through errorState like any absent area. */
let eventLogState = { aggregateType: '', selected: null, after: 0, previous: [], lastRequest: null };

const PARKED_PAGE_SIZE = 50;

const sameEventLogKey = (a, b) => a && b && a.subscriber === b.subscriber && a.aggregateType === b.aggregateType
    && a.instanceName === b.instanceName;

/* The data attributes every write action and the row selection read the key from (actions get the button's dataset). */
const eventLogKeyAttrs = (k) => `data-el-subscriber="${esc(k.subscriber)}" data-el-aggregate-type="${esc(k.aggregateType)}"
      data-el-instance="${esc(k.instanceName ?? '')}"`;

const eventLogKeyOf = (data) => ({ subscriber: data.elSubscriber, aggregateType: data.elAggregateType, instanceName: data.elInstance ?? '' });

const eventLogKeyLabel = (k) => `<code class="mono">${esc(k.subscriber)}</code> on <code class="mono">${esc(k.aggregateType)}</code>${k.instanceName
    ? `, instance <code class="mono">${esc(k.instanceName)}</code>` : ' (exclusive)'}`;

/* Not a field of the contract: a reading of the row's own fields, worst first. */
function eventLogStatus(s) {
    /* Terminal heads need an operator's retry or discard; retrying heads heal on their own once the cause is gone. */
    if (s.terminalHeads > 0) {
        return badge('serious', `${num(s.terminalHeads)} terminal - needs action`)
            + (s.retryingHeads > 0 ? ` ${badge('warning', `${num(s.retryingHeads)} retrying`)}` : '');
    }
    if (s.retryingHeads > 0) return badge('warning', `${num(s.retryingHeads)} retrying - self-healing`);
    if (s.parkedHeads > 0) return badge('serious', `${num(s.parkedHeads)} parked`);
    if (!s.exclusive) return badge('neutral', 'Per instance');
    if (s.leaseOwner == null) return badge('warning', 'Not leased');
    return badge('good', 'Leased');
}

/* How long ago an ISO timestamp was, from this browser's clock: "45 s", "12 min", "3 h", "2 d". */
function age(v) {
    if (v == null) return nil();
    const seconds = Math.max(0, Math.round((Date.now() - Date.parse(v)) / 1000));
    const text = seconds < 60 ? `${seconds} s` : seconds < 3600 ? `${Math.floor(seconds / 60)} min`
        : seconds < 86400 ? `${Math.floor(seconds / 3600)} h` : `${Math.floor(seconds / 86400)} d`;
    return `<span title="${ts(v)}">${text}</span>`;
}

const bulkOutcome = (bulk) => {
    if (!bulk?.subscriptionFound) return badge('warning', 'No such subscription');
    if (!bulk.requested) return badge('neutral', 'Nothing parked - no head to request');
    return badge('neutral', `Stored on ${num(bulk.requested)} parked head${bulk.requested === 1 ? '' : 's'}; ${bulk.nudgedLocally
        ? 'the instance that took the request runs the subscription and is serving them now'
        : 'the instance running the subscription serves them at its next parked check'}`);
};

const parkedRequestOutcome = {
    ACCEPTED: () => badge('neutral', 'Accepted - stored on the parked head; the instance running the subscription serves it at its next parked check'),
    DONE: () => badge('good', 'Done - served by the instance that took the request'),
    FAILED: () => badge('serious', 'Failed again - the instance that took the request retried it, and it stays parked'),
    NOT_A_HEAD: () => badge('warning', 'Not a parked head - nothing parked heads its aggregate at that global order any more'),
    NO_SUCH_SUBSCRIPTION: () => badge('warning', 'No such subscription')
};

views.eventLogSubscriptions = async () => {
    const filter = eventLogState.aggregateType;
    let subs;
    try {
        /* Two literal calls: an empty aggregateType would filter for the empty type rather than none. */
        subs = await (filter ? api(`/event-log/subscriptions?aggregateType=${encodeURIComponent(filter)}`)
                             : api('/event-log/subscriptions'));
    } catch (e) {
        return card('Event-log subscriptions', errorState(e, 'essentials_subscription_reader'), 'GET /event-log/subscriptions', true);
    }

    const selected = eventLogState.selected;
    const row = (s) => {
        const key = { subscriber: s.subscriber, aggregateType: s.aggregateType, instanceName: s.instanceName ?? '' };
        const isSelected = sameEventLogKey(key, selected);
        return `<tr${isSelected ? ' class="is-selected"' : ''}>
      <td><button class="link" data-el-select="1" ${eventLogKeyAttrs(key)} ${isSelected ? 'aria-current="true"' : ''}
            title="Show its parked events and operations">${esc(s.subscriber)}</button></td>
      <td>${esc(s.aggregateType)}</td>
      <td>${s.exclusive ? nil('exclusive') : `<span class="mono">${esc(s.instanceName)}</span>`}</td>
      <td>${badge('neutral', s.consistencyMode)}</td>
      <td>${esc(s.progressModel)}</td>
      <td>${eventLogStatus(s)}</td>
      <td class="num">${num(s.resumePoint)}</td>
      <td class="num">${s.lag == null ? nil('unknown') : num(s.lag)}</td>
      <td>${s.leaseOwner ? `<span class="mono" title="${s.leaseUntil ? 'until ' + esc(s.leaseUntil) : ''}">${esc(s.leaseOwner)}</span>` : nil()}</td>
      <td class="num">${num(s.fence)}</td>
      <td class="num">${s.parkedTotal > 0 ? `${num(s.parkedTotal)} <span class="nil">(${num(s.parkedHeads)} head${s.parkedHeads === 1 ? '' : 's'})</span>` : num(0)}</td>
      <td class="num">${s.retryingHeads > 0 || s.terminalHeads > 0
            ? `${num(s.retryingHeads)} <span class="nil">/</span> ${num(s.terminalHeads)}` : nil()}</td>
      <td>${age(s.oldestParkedAt)}</td>
    </tr>`;
    };

    const cols = [
        { label: 'Subscriber' }, { label: 'Aggregate type' }, { label: 'Instance' }, { label: 'Mode' },
        { label: 'Progress model' }, { label: 'Status' }, { label: 'Resume point', num: true }, { label: 'Lag', num: true },
        { label: 'Lease owner' }, { label: 'Fence', num: true }, { label: 'Parked', num: true },
        { label: 'Retrying / terminal', num: true }, { label: 'Oldest parked' }
    ];

    const toolbar = `
    <div class="toolbar">
      <label for="eventLogTypeFilter">Aggregate type</label>
      <input type="text" id="eventLogTypeFilter" placeholder="All - press Enter to filter" size="28"
             value="${esc(filter)}" autocomplete="off" spellcheck="false">
      ${filter ? `<button class="btn btn-sm" data-el-clear-filter="1">Show all</button>` : ''}
      <div class="spacer"></div>
      <span class="chip">${num(subs.length)} subscription${subs.length === 1 ? '' : 's'}</span>
    </div>`;

    const list = card('Subscriptions — every instance, from the database',
        table(cols, subs.map(row), {
            empty: filter ? `No event-log subscription of aggregate type ${filter}` : 'No event-log subscriptions yet'
        })
        + `<p class="hint">Read from the database, so this covers every instance, not only the one serving this console.
             An exclusive subscription is run by the instance holding its lease; a per-instance one by the instance it
             names. Lag counts the global orders of the aggregate type past the resume point. A retrying parked head is
             retried by the engine on its own and heals once its cause is gone; a terminal one (a ParkEventException or
             malformed JSON) needs an operator's retry or discard. At most the event log's admin list limit of rows is
             shown.</p>`,
        'GET /event-log/subscriptions', true);

    return toolbar + list + (selected ? await eventLogDetail(selected) : '');
};

async function eventLogDetail(k) {
    const sub = encodeURIComponent(k.subscriber);
    const type = encodeURIComponent(k.aggregateType);
    const instance = encodeURIComponent(k.instanceName);
    const settled = await Promise.allSettled([
        api(`/event-log/subscriptions/${sub}/aggregate-types/${type}?instanceName=${instance}`),
        api(`/event-log/subscriptions/${sub}/aggregate-types/${type}/parked-events?instanceName=${instance}&afterGlobalOrder=${eventLogState.after}&limit=${PARKED_PAGE_SIZE}`)
    ]);
    const [s, page] = settled.map((r) => (r.status === 'fulfilled' ? r.value : null));
    const heading = `<h2 class="card-title" id="eventLogDetailTitle" tabindex="-1" style="margin:16px 0 8px">${eventLogKeyLabel(k)}</h2>`;

    if (!s) {
        return heading + card('Subscription', errorState(settled[0].reason, 'essentials_subscription_reader'),
            'GET /event-log/subscriptions/{subscriber}/aggregate-types/{aggregateType}', true);
    }

    const kvItem = (key, v) => `<div class="kv-item"><span class="kv-key">${esc(key)}</span><span class="kv-val">${v}</span></div>`;
    const writeDisabled = CAN.writeSubscriptions ? '' : 'disabled title="Requires essentials_subscription_writer"';
    const request = eventLogState.lastRequest && sameEventLogKey(eventLogState.lastRequest.key, k) ? eventLogState.lastRequest : null;

    const parkedRow = (p) => {
        const head = p.blockedBy == null;
        return `<tr>
      <td class="num">${num(p.globalOrder)}</td>
      <td class="mono">${esc(p.aggregateId)}</td>
      <td>${head ? `${badge('serious', 'Parked head')} ${p.terminal ? badge('serious', 'Terminal - needs action')
            : badge('warning', 'Retrying - self-healing')}` : `${badge('neutral', 'Held behind')} ${num(p.blockedBy)}`}</td>
      <td class="num">${num(p.attempts)}</td>
      <td class="num">${head ? num(p.retries) : nil()}</td>
      <td>${head && !p.terminal ? ts(p.nextRetryAt) : nil()}</td>
      <td>${ts(p.lastFailedAt)}</td>
      <td class="truncate" title="${esc(p.errorMessage ?? '')}">${p.errorType ? esc(p.errorType) : nil()}${p.errorMessage
            ? `<br><span class="nil">${esc(p.errorMessage)}</span>` : ''}</td>
      <td>${ts(p.parkedAt)}</td>
      <td>${p.requested ? `${badge('warning', p.requested)} <span class="nil">${ts(p.requestedAt)}</span>` : nil()}</td>
      <td class="actions">${head ? `
        <button class="btn btn-sm" data-act="eventLogRetry" data-name="${esc(p.globalOrder)}" ${eventLogKeyAttrs(k)}
                aria-label="Retry parked head ${esc(p.globalOrder)}" ${writeDisabled}>Retry</button>
        <button class="btn btn-sm btn-danger" data-act="eventLogDiscard" data-name="${esc(p.globalOrder)}" ${eventLogKeyAttrs(k)}
                aria-label="Discard parked head ${esc(p.globalOrder)}" ${writeDisabled}>Discard</button>` : ''}</td>
    </tr>`;
    };

    const parkedCols = [
        { label: 'Global order', num: true }, { label: 'Aggregate id' }, { label: 'Role' }, { label: 'Attempts', num: true },
        { label: 'Retries', num: true }, { label: 'Next retry' }, { label: 'Last failed' }, { label: 'Last error' }, { label: 'Parked' }, { label: 'Waiting request' }, { label: '', width: '170px', sticky: true }
    ];

    const pager = page ? `<div class="toolbar" style="margin:8px 12px">
        <span class="chip">${eventLogState.after > 0 ? `after global order ${num(eventLogState.after)}` : 'first page'}</span>
        <div class="spacer"></div>
        <button class="btn btn-sm" data-el-page="first" ${eventLogState.after > 0 ? '' : 'disabled'}>First page</button>
        <button class="btn btn-sm" data-el-page="previous" ${eventLogState.previous.length ? '' : 'disabled'}>Previous page</button>
        <button class="btn btn-sm" data-el-page="next" data-el-next="${page.nextAfter ?? ''}" ${page.nextAfter == null ? 'disabled' : ''}>Next page</button>
      </div>` : '';

    return `${heading}
    ${request ? `<div class="banner banner-info"><span aria-hidden="true">○</span><div>
        ${request.bulk !== undefined
            ? `<strong>${esc(request.action)} of the parked heads:</strong> ${bulkOutcome(request.bulk)}`
            : `<strong>${esc(request.action)} of the parked head at global order ${num(request.globalOrder)}:</strong>
        ${(parkedRequestOutcome[request.result] ?? (() => badge('neutral', request.result)))()}`}</div></div>` : ''}

    <div class="toolbar">
      <div class="spacer"></div>
      <button class="btn btn-sm" data-act="eventLogRetryAll" data-name="${esc(k.subscriber)}" ${eventLogKeyAttrs(k)}
              data-el-parked-heads="${esc(s.parkedHeads)}" ${writeDisabled || (s.parkedHeads > 0 ? '' : 'disabled title="Nothing parked"')}>Retry all parked</button>
      <button class="btn btn-sm btn-danger" data-act="eventLogDiscardAll" data-name="${esc(k.subscriber)}" ${eventLogKeyAttrs(k)}
              data-el-parked-heads="${esc(s.parkedHeads)}" ${writeDisabled || (s.parkedHeads > 0 ? '' : 'disabled title="Nothing parked"')}>Discard all parked</button>
      <button class="btn btn-sm btn-danger" data-act="eventLogReset" data-name="${esc(k.subscriber)}" ${eventLogKeyAttrs(k)}
              data-el-resume-point="${esc(s.resumePoint)}" data-el-lag="${s.lag ?? ''}" ${writeDisabled}>Reset resume point</button>
      ${s.exclusive ? '' : `<button class="btn btn-sm btn-danger" data-act="eventLogDeleteInstance" data-name="${esc(k.subscriber)}"
              ${eventLogKeyAttrs(k)} title="Only a retired instance's row: not leased, and not run by the instance taking the request"
              ${writeDisabled}>Delete retired instance</button>`}
      <button class="btn btn-sm" data-el-close="1">Close</button>
    </div>

    ${card('Subscription', `<div class="kv">
        ${kvItem('Subscriber', `<span class="mono">${esc(s.subscriber)}</span>`)}
        ${kvItem('Aggregate type', esc(s.aggregateType))}
        ${kvItem('Instance', s.exclusive ? nil('exclusive') : `<span class="mono">${esc(s.instanceName)}</span>`)}
        ${kvItem('Mode', badge('neutral', s.consistencyMode))}
        ${kvItem('Progress model', esc(s.progressModel))}
        ${kvItem('Status', eventLogStatus(s))}
        ${kvItem('Resume point', num(s.resumePoint))}
        ${kvItem('Lag', s.lag == null ? nil('unknown') : num(s.lag))}
        ${kvItem('Reset epoch', num(s.resetEpoch))}
        ${kvItem('Lease owner', s.leaseOwner ? `<span class="mono">${esc(s.leaseOwner)}</span>` : nil())}
        ${kvItem('Lease until', ts(s.leaseUntil))}
        ${kvItem('Fence', num(s.fence))}
        ${kvItem('Parked', `${num(s.parkedTotal)} (${num(s.parkedHeads)} head${s.parkedHeads === 1 ? '' : 's'})`)}
        ${kvItem('Retrying heads', `${num(s.retryingHeads)} <span class="nil">self-healing</span>`)}
        ${kvItem('Terminal heads', s.terminalHeads > 0 ? `${badge('serious', num(s.terminalHeads))} <span class="nil">need action</span>` : num(0))}
        ${kvItem('Oldest parked', s.oldestParkedAt ? `${age(s.oldestParkedAt)} <span class="nil">ago</span>` : nil())}
        ${kvItem('Next automatic retry', ts(s.nextRetryAt))}
        ${kvItem('Most retries of a head', num(s.maxRetries))}
        ${kvItem('Last failure', ts(s.lastFailedAt))}
        ${kvItem('Filter digest', s.filterDigest ? `<span class="mono">${esc(s.filterDigest)}</span>` : nil())}
        ${kvItem('Updated', ts(s.updatedAt))}
      </div>`, 'GET /event-log/subscriptions/{subscriber}/aggregate-types/{aggregateType}')}

    ${card('Parked events', page
        ? table(parkedCols, page.events.map(parkedRow), { empty: eventLogState.after > 0 ? 'No more parked events' : 'No parked events' })
          + pager
          + `<p class="hint">A parked head is an event whose handling failed; the later events of its aggregate are held
               behind it and are handled once it is retried successfully or discarded. A retrying head is retried by the
               engine on its own, with a growing wait between retries, and heals once its cause is gone; a terminal head
               (its latest failure was a ParkEventException or malformed JSON) is never retried automatically and needs
               an operator's retry or discard. A request is stored on the head and served by the instance running the
               subscription.</p>`
        : errorState(settled[1].reason, 'essentials_subscription_reader'),
        'GET /event-log/subscriptions/{subscriber}/aggregate-types/{aggregateType}/parked-events', true)}`;
}

/* ── Event causation ─────────────────────────────────────────────────────────────────────────
   "Why did this happen?" walks back through recorded causes; "what did it cause?" lists direct effects and needs the
   opt-in caused-by-event-id index, so a 409 there is explained rather than shown as a failure. Event ids are links:
   following one re-centres the view on that event. Payloads are deliberately not part of these operations. */
let causationState = { eventId: '', aggregateType: '', aggregateId: '' };

/* A persisted event type is "FQCN:" plus the fully qualified class name - far too long for a table cell. The label
   shows the simple class name (nested-class part included) and keeps the full type in the tooltip. An event *name*
   (a named, not typed, event) is shown as it is. */
function eventTypeLabel(eventType) {
    if (eventType == null) return nil();
    const full = String(eventType).replace(/^FQCN:/, '');
    const simple = full.includes('.') ? full.slice(full.lastIndexOf('.') + 1).replace(/\$/g, '.') : full;
    return `<span class="badge badge-neutral event-type" title="${esc(full)}">${esc(simple)}</span>`;
}

const causationLink = (id) => (id == null ? nil('none recorded')
    : `<button class="link mono" data-causation-event="${esc(id)}" title="Show causation for this event">${esc(String(id).slice(0, 18))}…</button>`);

const causationRow = (ev, index) => `<tr${index === 0 ? ' class="is-selected"' : ''}>
  <td class="num">${index == null ? '' : num(index)}</td>
  <td>${causationLink(ev.eventId)}</td>
  <td>${eventTypeLabel(ev.eventType)}</td>
  <td>${esc(ev.aggregateType)}</td>
  <td class="truncate mono">${esc(ev.aggregateId)}</td>
  <td class="num">${num(ev.eventOrder)}</td>
  <td>${ts(ev.timestamp)}</td>
  <td>${causationLink(ev.causedByEventId)}</td>
</tr>`;

const causationCols = (first) => [
    { label: first, num: true, width: '60px' }, { label: 'Event id' }, { label: 'Event type' }, { label: 'Aggregate type' },
    { label: 'Aggregate id' }, { label: 'Event order', num: true }, { label: 'Timestamp' }, { label: 'Caused by' }
];

views.causation = async () => {
    const eventId       = causationState.eventId.trim();
    const aggregateType = causationState.aggregateType.trim();
    const aggregateId   = causationState.aggregateId.trim();

    /* Aggregate type suggestions come from the subscriptions, the one listing of aggregate types the API has. A failure
       only loses the suggestions - the field still accepts any type. */
    let knownTypes = [];
    try {
        knownTypes = [...new Set((await api('/event-store/subscriptions')).map((s) => s.aggregateType))].sort();
    } catch (e) { /* suggestions are optional */ }

    const toolbar = `
    <div class="toolbar">
      <label><input type="text" id="causationAggregateType" list="causationAggregateTypes" placeholder="Aggregate type" size="18"
                    value="${esc(aggregateType)}"></label>
      <datalist id="causationAggregateTypes">${knownTypes.map((t) => `<option value="${esc(t)}">`).join('')}</datalist>
      <label><input type="text" id="causationAggregateId" placeholder="Aggregate id" size="26" value="${esc(aggregateId)}"></label>
      <span class="chip">or</span>
      <label><input type="text" id="causationEventInput" placeholder="Event id" size="38" value="${esc(eventId)}"></label>
      <div class="spacer"></div>
      <span class="chip">identity and cause only · no payloads</span>
    </div>`;

    let aggregateCard = '';
    if (aggregateType && aggregateId) {
        let events = null;
        let eventsError = null;
        try {
            events = await api(`/event-store/aggregate-types/${encodeURIComponent(aggregateType)}/aggregates/${encodeURIComponent(aggregateId)}/events?limit=100`);
        } catch (e) {
            eventsError = e;
        }
        aggregateCard = card(`Events of ${aggregateType} ${aggregateId} · most recent 100, pick one to walk its causation`,
            events
                ? table(causationCols(''), events.map((ev) => causationRow(ev, null)),
                        { empty: 'No events - check the aggregate type is registered with this event store, and the id' })
                : errorState(eventsError, 'essentials_subscription_reader'),
            'GET /event-store/aggregate-types/{aggregateType}/aggregates/{aggregateId}/events', true);
    }

    if (!eventId) {
        return toolbar + (aggregateCard || card('Event causation',
            `<div class="empty"><div class="empty-icon" aria-hidden="true">◌</div>
             <div>Enter an aggregate type and id to list its events, or an event id, to see why an event happened and
                  what it caused</div></div>`, null, true));
    }

    let event;
    try {
        event = await api(`/event-store/events/${encodeURIComponent(eventId)}`);
    } catch (e) {
        return toolbar + aggregateCard + card('Event causation',
            e.status === 404 ? '<div class="empty">No registered event stream holds an event with that id</div>'
                             : errorState(e, 'essentials_subscription_reader'),
            'GET /event-store/events/{eventId}', true);
    }

    let chain;
    try {
        chain = await api(`/event-store/events/${encodeURIComponent(eventId)}/causation-chain?maxDepth=20`);
    } catch (e) {
        return toolbar + aggregateCard + card('Causation', errorState(e, 'essentials_subscription_reader'),
            'GET /event-store/events/{eventId}/causation-chain', true);
    }
    const treeCard = await causationTreeCard(eventId, chain);
    return toolbar + aggregateCard + `
    <div class="kpi-row">
      ${tile('Event type', eventTypeLabel(event.eventType), esc(event.aggregateType))}
      ${tile('Aggregate', `<span class="mono">${esc(String(event.aggregateId).slice(0, 18))}</span>`, `event order ${num(event.eventOrder)}`)}
      ${tile('Persisted', ts(event.timestamp), `global order ${num(event.globalEventOrder)}`)}
      ${tile('Caused by', event.causedByEventId ? causationLink(event.causedByEventId) : nil('none recorded'),
             event.causedByEventId ? 'follow to walk back' : 'started by a request, a schedule or a person')}
    </div>
    ${treeCard}`;
};

/* ── Causation tree ──────────────────────────────────────────────────────────────────────────
   The whole flow the looked-up event belongs to: rooted at the start of its chain, with the path down to the event
   expanded and the event highlighted. Every other branch expands on click, one level at a time - a busy event can
   have caused thousands - and each node's effects are fetched once and kept while the page stays on that event. */
let causationTree = { forEventId: null, children: new Map(), expanded: new Set(), indexDisabled: false };

const TREE_CHILD_LIMIT = 50;

async function loadCausedEvents(id) {
    if (causationTree.children.has(id)) return;
    try {
        causationTree.children.set(id, await api(`/event-store/events/${encodeURIComponent(id)}/caused-events`));
    } catch (e) {
        if (e.status === 409) {
            causationTree.indexDisabled = true;
            return;
        }
        throw e;
    }
}

async function causationTreeCard(eventId, chain) {
    const path = [...chain].reverse();   // root first, the looked-up event last
    if (causationTree.forEventId !== eventId) {
        causationTree = { forEventId: eventId, children: new Map(), expanded: new Set(path.map((ev) => ev.eventId)), indexDisabled: false };
    }
    try {
        // The path's own levels, so the siblings along the way are visible; then whatever the user expanded
        for (const id of causationTree.expanded) {
            if (causationTree.indexDisabled) break;
            await loadCausedEvents(id);
        }
    } catch (e) {
        return card('Causation', errorState(e, 'essentials_subscription_reader'), 'GET /event-store/events/{eventId}/caused-events', true);
    }

    const onPath = new Map(path.map((ev, i) => [ev.eventId, path[i + 1]]));   // path node -> its child on the path
    const rows = [];
    const addRow = (ev, depth) => {
        const kids = causationTree.indexDisabled ? (onPath.get(ev.eventId) ? [onPath.get(ev.eventId)] : [])
                                                 : causationTree.children.get(ev.eventId);
        const open = causationTree.expanded.has(ev.eventId);
        const toggle = kids && kids.length === 0
            ? `<span class="tree-leaf" aria-hidden="true">·</span>`
            : `<button class="tree-toggle" data-causation-expand="${esc(ev.eventId)}" aria-expanded="${open}"
                       title="${open ? 'Collapse' : 'Show what this event caused'}">${open ? '▾' : '▸'}</button>`;
        rows.push(`<tr${ev.eventId === eventId ? ' class="is-selected"' : ''}>
          <td><div class="tree-cell" style="padding-left:${depth * 18}px">${toggle} ${eventTypeLabel(ev.eventType)}</div></td>
          <td>${esc(ev.aggregateType)}</td>
          <td class="truncate mono">${esc(ev.aggregateId)}</td>
          <td class="num">${num(ev.eventOrder)}</td>
          <td>${ts(ev.timestamp)}</td>
          <td>${causationLink(ev.eventId)}</td>
        </tr>`);
        if (open && kids) {
            kids.slice(0, TREE_CHILD_LIMIT).forEach((kid) => addRow(kid, depth + 1));
            if (kids.length > TREE_CHILD_LIMIT) {
                rows.push(`<tr><td colspan="6"><div class="tree-cell" style="padding-left:${(depth + 1) * 18}px">
                  <span class="nil">… ${num(kids.length - TREE_CHILD_LIMIT)} more not shown</span></div></td></tr>`);
            }
        }
    };
    addRow(path[0], 0);

    const notes = [];
    if (path[0].causedByEventId) {
        notes.push(`<div class="notice">This is not the root: the first event's cause was not found in a registered event
          stream, or the chain is longer than 20 steps.</div>`);
    }
    if (causationTree.indexDisabled) {
        notes.push(`<div class="notice"><strong>Only the chain is shown.</strong> Showing everything each event caused needs
          the caused-by-event-id index. Enable it with <code class="mono">essentials.eventstore.causation.index-enabled=true</code>;
          on large existing event tables, build the index concurrently first.</div>`);
    }
    return card('Causation · from the root of the chain, the selected event highlighted',
        notes.join('') + table([{ label: 'Event' }, { label: 'Aggregate type' }, { label: 'Aggregate id' },
                                { label: 'Event order', num: true }, { label: 'Timestamp' }, { label: 'Event id' }], rows),
        'GET /event-store/events/{eventId}/causation-chain · GET /event-store/events/{eventId}/caused-events', true);
}

const titles = {
    overview: ['Dashboard', 'Current state of the Essentials infrastructure'],
    locks: ['Fenced locks', 'Distributed locks held across service instances'],
    queues: ['Durable queues', 'Queued and dead-letter messages, delivery statistics'],
    shardOwnedQueues: ['Shard-owned queues', 'Per-lane depth, shard ownership and dead letters'],
    eventLogSubscriptions: ['Event-log subscriptions', 'Subscriptions of the new event store engine, their parked events and resume points'],
    scheduler: ['Scheduler', 'pg_cron jobs, run history and executor jobs'],
    subscriptions: ['Subscriptions', 'Event-store subscription resume points'],
    cdc: ['Change Data Capture', 'Replication slot, tailer and dispatcher state'],
    postgresql: ['PostgreSQL statistics', 'Query, size, activity and cache statistics'],
    aggregates: ['Aggregates', 'Snapshot and closing-books policies and statistics'],
    aggregateLookup: ['Aggregate lookup', 'Generations, snapshots and archives of one logical aggregate'],
    causation: ['Event causation', 'Why an event happened, and what it caused']
};

let currentView = 'overview';

/* Views added through EssentialsAdmin.registerView, by id. Their render gets a context object. */
const contributed = new Set();

async function render(view) {
    const host = document.querySelector(`.section[data-section="${view}"]`);
    host.innerHTML = loadingRows(5, ['26%', '18%', '22%', '14%']);
    if (!contributed.has(view)) {
        host.innerHTML = await views[view]();
    } else {
        /* A contributed view must never blank the console: a throw becomes the usual in-card state. */
        try {
            const granted = new Set((host.dataset.granted || '').split(' ').filter(Boolean));
            host.innerHTML = (await views[view]({ host, can: (name) => granted.has(name), refresh: () => render(view) })) ?? '';
        } catch (err) {
            host.innerHTML = errorState(err && typeof err.status === 'number' ? err : { status: 500, message: String(err?.message ?? err) });
        }
    }
    document.getElementById('stamp').textContent = 'updated ' + new Date().toTimeString().slice(0, 8);
}

async function show(view) {
    currentView = view;
    document.querySelectorAll('.nav-item').forEach((b) =>
        b.dataset.view === view ? b.setAttribute('aria-current', 'page') : b.removeAttribute('aria-current'));
    document.querySelectorAll('.section').forEach((s) => s.classList.toggle('is-active', s.dataset.section === view));
    if (!views[view]) {
        /* A contributed nav entry whose script failed to load, or never called registerView. */
        document.getElementById('pageTitle').textContent = 'View not available';
        document.getElementById('pageSub').textContent = '';
        const host = document.querySelector(`.section[data-section="${view}"]`);
        if (host) {
            host.innerHTML = `<div class="state state-5xx"><div class="state-icon" aria-hidden="true">■</div>
              <div class="state-title">View not loaded</div>
              <div class="state-detail">The script for this view did not register it. Check the browser console and the application logs.</div></div>`;
        }
        return;
    }
    document.getElementById('pageTitle').textContent = titles[view][0];
    document.getElementById('pageSub').textContent = titles[view][1];
    await render(view);
}

/* ── Extension API ───────────────────────────────────────────────────────────────────────────
   The only surface a contributed view (ContributedAdminView) may use. Everything else in this file is an
   internal and may change in any release; what is on this object is kept stable and only ever added to.

   EssentialsAdmin.registerView(id, { title, subtitle?, render })
     id       the ContributedAdminView id; its nav entry and section are already rendered by the server
     title    page title, set as text
     subtitle optional page subtitle, set as text
     render   async (ctx) => html string, called on every show and refresh, rendered into the view's section.
              ctx.host    the view's section element; listeners attached to it survive re-renders
              ctx.can(n)  whether the viewer holds the capability n declared by ContributedAdminView.capabilities()
              ctx.refresh re-renders the view
              Escape every value from the API with esc() before putting it in the returned HTML.
              A throw (e.g. from api()) is shown with errorState(). */
const ID_PATTERN = /^[a-z][a-zA-Z0-9-]{0,63}$/;

function registerView(id, spec) {
    if (typeof id !== 'string' || !ID_PATTERN.test(id)) throw new Error(`EssentialsAdmin.registerView: invalid id '${id}'`);
    if (views[id]) throw new Error(`EssentialsAdmin.registerView: '${id}' is already registered`);
    if (!spec || typeof spec.render !== 'function') throw new Error(`EssentialsAdmin.registerView('${id}'): render must be a function`);
    if (typeof spec.title !== 'string') throw new Error(`EssentialsAdmin.registerView('${id}'): title must be a string`);
    if (!document.querySelector(`.section[data-section="${id}"]`)) {
        throw new Error(`EssentialsAdmin.registerView('${id}'): no section rendered for this id - is it a ContributedAdminView bean?`);
    }
    contributed.add(id);
    views[id] = spec.render;
    titles[id] = [spec.title, typeof spec.subtitle === 'string' ? spec.subtitle : ''];
    if (currentView === id) show(id);
}

window.EssentialsAdmin = Object.freeze({
    /** Bumped only when something is added; nothing on this object is removed or changed within a major. */
    apiVersion: 1,
    registerView,
    /** Base path of the admin API, e.g. /api/essentials/admin/v1. api() already prefixes it. */
    apiBasePath: API,
    api, esc, nil, num, millis, ts, epoch, badge, bar, table, card, tile, loadingRows, errorState,
    openDialog, closeDialog
});

document.getElementById('nav').addEventListener('click', (e) => {
    const b = e.target.closest('.nav-item');
    if (b && !b.disabled) show(b.dataset.view);
});

document.getElementById('refreshBtn').addEventListener('click', () => render(currentView));

document.getElementById('themeBtn').addEventListener('click', (e) => {
    const dark = document.documentElement.getAttribute('data-theme') === 'dark';
    document.documentElement.setAttribute('data-theme', dark ? 'light' : 'dark');
    e.target.textContent = dark ? 'Dark' : 'Light';
});

document.addEventListener('click', async (e) => {
    if (e.target.closest('#drawerClose') || e.target.closest('#scrim')) return closeDrawer();
    if (e.target.closest('#dialogCancel') || e.target.closest('#modalScrim')) return closeDialog();

    if (e.target.closest('#dialogConfirm')) {
        const fn = dialogConfirm;
        closeDialog();
        await fn?.();
        return;
    }

    const expandTarget = e.target.closest('[data-causation-expand]');
    if (expandTarget) {
        const id = expandTarget.dataset.causationExpand;
        if (causationTree.expanded.has(id)) causationTree.expanded.delete(id);
        else causationTree.expanded.add(id);
        return render('causation');
    }

    const aggregateCausationTarget = e.target.closest('[data-causation-aggregate-type]');
    if (aggregateCausationTarget) {
        causationState = { eventId: '',
                           aggregateType: aggregateCausationTarget.dataset.causationAggregateType,
                           aggregateId: aggregateCausationTarget.dataset.causationAggregateId };
        return show('causation');
    }

    const causationTarget = e.target.closest('[data-causation-event]');
    if (causationTarget) {
        causationState.eventId = causationTarget.dataset.causationEvent;
        return show('causation');
    }

    if (e.target.closest('[data-copy]')) {
        const btn = e.target.closest('[data-copy]');
        navigator.clipboard?.writeText(drawerPayload ?? '').catch(() => {});
        btn.textContent = 'Copied';
        setTimeout(() => { btn.textContent = 'Copy'; }, 1200);
        return;
    }

    const archivedButton = e.target.closest('[data-archived-generation]');
    if (archivedButton) {
        const picked = Number(archivedButton.dataset.archivedGeneration);
        aggregateState.archivedGeneration = aggregateState.archivedGeneration === picked ? null : picked;
        return render('aggregateLookup');
    }

    const generationButton = e.target.closest('[data-generation]');
    if (generationButton) {
        /* Toggle: clicking the shown generation again collapses the event-stream card. */
        const picked = Number(generationButton.dataset.generation);
        aggregateState.generation = aggregateState.generation === picked ? null : picked;
        return render('aggregateLookup');
    }

    if (e.target.closest('[data-retry]')) return render(currentView);

    const eventLogSelect = e.target.closest('[data-el-select]');
    if (eventLogSelect) {
        const picked = eventLogKeyOf(eventLogSelect.dataset);
        if (!sameEventLogKey(picked, eventLogState.selected)) {
            eventLogState = { ...eventLogState, selected: picked, after: 0, previous: [], lastRequest: null };
        }
        await render('eventLogSubscriptions');
        document.getElementById('eventLogDetailTitle')?.focus();
        return;
    }
    const eventLogPage = e.target.closest('[data-el-page]');
    if (eventLogPage && !eventLogPage.disabled) {
        const to = eventLogPage.dataset.elPage;
        if (to === 'next') {
            eventLogState.previous.push(eventLogState.after);
            eventLogState.after = Number(eventLogPage.dataset.elNext);
        } else if (to === 'previous') {
            eventLogState.after = eventLogState.previous.pop() ?? 0;
        } else {
            eventLogState.after = 0;
            eventLogState.previous = [];
        }
        await render('eventLogSubscriptions');
        document.querySelector(`[data-el-page="${to}"]:not([disabled])`)?.focus();
        return;
    }
    if (e.target.closest('[data-el-close]')) {
        eventLogState = { ...eventLogState, selected: null, after: 0, previous: [], lastRequest: null };
        return render('eventLogSubscriptions');
    }
    if (e.target.closest('[data-el-clear-filter]')) {
        eventLogState.aggregateType = '';
        return render('eventLogSubscriptions');
    }

    const act = e.target.closest('[data-act]');
    if (act && !act.disabled) {
        const spec = actions[act.dataset.act]?.(act.dataset.name, act.dataset);
        if (spec) {
            openDialog({
                ...spec,
                onConfirm: async () => {
                    try {
                        await spec.run();
                    } catch (err) {
                        openDialog({
                            title: 'Operation failed', danger: false, confirmLabel: 'Close',
                            body: errorState(err)
                        });
                        return;
                    }
                    closeDrawer();
                    await render(currentView);
                }
            });
        }
        return;
    }

    /* On-demand highest global order — one call per click, never eagerly. */
    const hi = e.target.closest('[data-hi]');
    if (hi) {
        const cell = document.getElementById('hi' + hi.dataset.hi);
        cell.innerHTML = '<span class="skeleton" style="display:inline-block;width:64px"></span>';
        try {
            const r = await api(`/event-store/aggregate-types/${encodeURIComponent(hi.dataset.agg)}/highest-global-event-order`);
            cell.textContent = num(r.globalEventOrder);
        } catch (err) {
            cell.innerHTML = err.status === 404 ? nil('no events') : badge('critical', String(err.status));
        }
        return;
    }

    const subStats = e.target.closest('[data-sub-agg]');
    if (subStats) {
        await openSubscriptionDrawer(subStats.dataset.sub, subStats.dataset.subAgg);
        return;
    }

    const runs = e.target.closest('[data-runs]');
    if (runs) {
        const host = document.getElementById('runDetails');
        host.innerHTML = card('Run details', loadingRows(3, ['20%', '30%', '25%']), null, true);
        try {
            const details = await api(`/scheduler/pg-cron-jobs/${runs.dataset.runs}/run-details?startIndex=0&pageSize=100`);
            const count = await api(`/scheduler/pg-cron-jobs/${runs.dataset.runs}/run-details/count`).catch(() => null);
            host.innerHTML = card(`Run details — job ${esc(runs.dataset.job)}`, table([
                { label: 'Run', num: true }, { label: 'Job', num: true }, { label: 'Status' }, { label: 'Started' },
                { label: 'Ended' }, { label: 'Message' }, { label: 'User' }
            ], details.map((r) => `<tr>
                <td class="num">${r.runId}</td><td class="num">${r.jobId}</td>
                <td>${r.status === 'succeeded' ? badge('good', 'Succeeded') : badge('critical', esc(r.status ?? 'unknown'))}</td>
                <td>${ts(r.startTime)}</td><td>${ts(r.endTime)}</td>
                <td class="truncate" title="${esc(r.returnMessage ?? '')}">${r.returnMessage ? esc(r.returnMessage) : nil()}</td>
                <td>${esc(r.username ?? '—')}</td></tr>`), { empty: 'This job has not run yet' }),
                count ? `${count.total} runs` : null, true);
        } catch (err) {
            host.innerHTML = card('Run details', errorState(err, 'essentials_scheduler_reader'), null, true);
        }
        return;
    }

    const scrollTarget = e.target.closest('[data-scroll]');
    if (scrollTarget) {
        document.getElementById(scrollTarget.dataset.scroll)?.scrollIntoView({ behavior: 'smooth', block: 'start' });
        return;
    }

    const trigger = e.target.closest('[data-msg]');
    if (trigger && !e.target.closest('.actions')) openDrawer(trigger.dataset.msg);
});

document.addEventListener('change', (e) => {
    if (e.target.id === 'aggregateTypeSelect') {
        aggregateState.type = e.target.value;
        aggregateState.generation = null;
        aggregateState.archivedGeneration = null;
        return render('aggregateLookup');
    }
    if (e.target.id === 'includePayloadToggle') {
        aggregateState.includePayload = e.target.checked;
        return render('aggregateLookup');
    }
    if (e.target.id === 'queueSelect') { queueState.queue = e.target.value; render('queues'); }
    if (e.target.id === 'shardQueueSelect') { shardOwnedState.queue = e.target.value; render('shardOwnedQueues'); }
    if (e.target.id === 'sortSelect') { queueState.sortOrder = e.target.value; render('queues'); }
    if (e.target.id === 'pgOrderSelect') { pgState.orderBy = e.target.value; render('postgresql'); }
    if (e.target.id === 'pgLimitSelect') { pgState.limit = Number(e.target.value); render('postgresql'); }
});

/*
 * Finding a message by entry id when you do not know which queue holds it — the reason
 * GET /durable-queues/messages/{queueEntryId}/queue-name exists. Resolve the owning queue, switch to
 * it, then open the message detail.
 */
document.addEventListener('keydown', (e) => {
    if (e.key !== 'Enter' || e.target.id !== 'aggregateIdInput') return;
    aggregateState.logicalId = e.target.value;
    aggregateState.generation = null;
    aggregateState.archivedGeneration = null;
    render('aggregateLookup');
});

document.addEventListener('keydown', (e) => {
    if (e.key !== 'Enter' || e.target.id !== 'causationEventInput') return;
    causationState.eventId = e.target.value;
    render('causation');
});

document.addEventListener('keydown', (e) => {
    if (e.key !== 'Enter' || (e.target.id !== 'causationAggregateType' && e.target.id !== 'causationAggregateId')) return;
    causationState.aggregateType = document.getElementById('causationAggregateType').value;
    causationState.aggregateId = document.getElementById('causationAggregateId').value;
    causationState.eventId = '';
    render('causation');
});

document.addEventListener('keydown', (e) => {
    if (e.key !== 'Enter' || e.target.id !== 'eventLogTypeFilter') return;
    eventLogState.aggregateType = e.target.value.trim();
    render('eventLogSubscriptions').then(() => document.getElementById('eventLogTypeFilter')?.focus());
});

document.addEventListener('keydown', async (e) => {
    if (e.key !== 'Enter' || e.target.id !== 'shardMessageLookup') return;
    const wanted = e.target.value.trim();
    if (!wanted) return;
    await openShardOwnedDrawer(shardOwnedState.queue, wanted);
});

document.addEventListener('keydown', async (e) => {
    if (e.key !== 'Enter' || e.target.id !== 'entryLookup') return;
    const id = e.target.value.trim();
    if (!id) return;

    e.target.disabled = true;
    try {
        const owner = await api(`/durable-queues/messages/${encodeURIComponent(id)}/queue-name`);
        if (owner?.queueName && owner.queueName !== queueState.queue) {
            queueState.queue = owner.queueName;
            await render('queues');
        }
        await openDrawer(id);
    } catch (err) {
        openDialog({
            title: err.status === 404 ? 'No such message' : 'Lookup failed',
            danger: false,
            confirmLabel: 'Close',
            body: err.status === 404
                ? `<p>No queue holds a message with entry id <code class="mono">${esc(id)}</code>. It may already have
                   been delivered and removed.</p>`
                : errorState(err, 'essentials_queue_reader')
        });
    } finally {
        const input = document.getElementById('entryLookup');
        if (input) input.disabled = false;
    }
});

document.addEventListener('click', (e) => {
    const shardMsg = e.target.closest('[data-shard-msg]');
    if (shardMsg && !e.target.closest('[data-act]')) {
        openShardOwnedDrawer(shardOwnedState.queue, shardMsg.dataset.shardMsg);
        return;
    }
    const tab = e.target.closest('[data-qtab]');
    if (tab) { queueState.tab = tab.dataset.qtab; render('queues'); }
});

document.addEventListener('keydown', (e) => {
    if (e.key !== 'Escape') return;
    /* Innermost layer first: a dialog over the drawer must not close both at once. */
    if (document.getElementById('modal').classList.contains('is-open')) closeDialog();
    else closeDrawer();
});

show('overview');
