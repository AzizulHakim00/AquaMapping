const get = id => document.getElementById(id);
const select = selector => [...document.querySelectorAll(selector)];
const isOperator = document.body.dataset.operator === 'true';
const csrfToken = document.querySelector('meta[name="csrf-token"]').content;
const csrfHeader = document.querySelector('meta[name="csrf-header"]').content;
const rows = document.body.dataset.hardware === 'true' ? 3 : 4;
const cells = Array.from({ length: rows * rows }, (_, i) =>
    String.fromCharCode(65 + Math.floor(i / rows)) + (i % rows + 1));
const metrics = { ph: 'pH', turbidity: 'Relative turbidity', temperature: 'Water temperature' };
const timestamp = new Intl.DateTimeFormat('en-GB', {
    timeZone: 'Asia/Dhaka', dateStyle: 'medium', timeStyle: 'medium'
});

let session;
let point;
let activeMetric = 'ph';
let view = 'monitor';
let state;
const surveyRoute = ['D2', 'D1', 'C1', 'C2', 'C3', 'D3', 'D4', 'C4',
    'B4', 'B3', 'B2', 'B1', 'A1', 'A2', 'A3', 'A4'];
let continuousSurvey;
let lastVersion;
let gesture;
let captureId;
let captureStarting = false;
let settingsDirty = false;
let filters = new URLSearchParams();
let page = 0;
let monitorRequest = 0;
let mapsRequest = 0;
let logRequest = 0;

function format(value, metric) {
    if (!Number.isFinite(value)) return '—';
    return value.toFixed(metric === 'turbidity' ? 1 : 2) + (metric === 'temperature' ? ' °C' : '');
}

class RequestError extends Error {
    constructor(message, status) {
        super(message);
        this.status = status;
    }
}

async function api(path, { method = 'GET', body, keepalive = false } = {}) {
    const headers = { Accept: 'application/json' };
    if (method === 'POST') {
        headers[csrfHeader] = csrfToken;
        headers['Content-Type'] = 'application/json';
    }
    let response;
    try {
        response = await fetch('/api' + path, {
            method, headers, body: body === undefined ? undefined : JSON.stringify(body),
            cache: 'no-store', keepalive, signal: AbortSignal.timeout(keepalive ? 900 : 3500)
        });
    } catch {
        throw new RequestError('Connection unavailable. Check that AquaMapper is running.', 0);
    }
    if (response.status === 401) {
        location.assign('/login');
        throw new RequestError('Your sign-in expired.', 401);
    }
    if (!response.ok) {
        const error = await response.json().catch(() => ({}));
        throw new RequestError(error.message || 'The request could not be completed.', response.status);
    }
    return response.status === 204 ? undefined : response.json();
}

const post = (path, body, keepalive = false) => api(path, { method: 'POST', body, keepalive });
const sessionPath = () => '/sessions/' + session;

function notify(message, error = false) {
    const banner = get('global-notice');
    banner.textContent = message;
    banner.hidden = !message;
    banner.classList.toggle('error', error);
}

function captureFeedback(message, error = false) {
    const status = get('capture-status');
    if (status.textContent !== message) status.textContent = message;
    status.classList.toggle('error-text', error);
}

function renderState(next) {
    state = next;
    const connection = get('connection');
    connection.textContent = next.connected ? 'Connected' : 'Disconnected';
    connection.dataset.connected = next.connected;
    for (const metric of Object.keys(metrics)) {
        const live = get('live-' + metric);
        const actual = next.reading?.[metric];
        live.textContent = next.connected ? format(actual, metric) : '—';
        live.title = next.connected && Number.isFinite(actual) ? metrics[metric] : 'Reading unavailable';
    }
    get('last-reading').textContent = next.lastReadingAt
        ? 'Last reading: ' + timestamp.format(new Date(next.lastReadingAt))
        : 'Waiting for first reading.';
    if (get('ph-mv')) {
        for (const [field, id] of [['phMv', 'ph-mv'], ['turbidityMv', 'turbidity-mv']]) {
            const mv = next.connected ? next.reading?.[field] : null;
            get(id).textContent = Number.isFinite(mv) ? Math.round(mv) + ' mV' : '—';
        }
        get('driver-status').textContent = !next.connected ? 'Disconnected' : next.driveEnabled ? 'Enabled' : 'Disabled';
    }
    if (!settingsDirty && next.faults) {
        Object.entries(next.faults).forEach(([name, enabled]) => {
            get('simulate').elements[name].checked = enabled;
        });
    }
    updateControls();
}

function updateControls() {
    const capturing = state?.capture?.status === 'PENDING' || captureStarting || Boolean(captureId);
    const connected = state?.connected === true;
    const direction = gesture?.direction || state?.direction;
    const moving = Boolean(gesture || state?.moving);
    const driveEnabled = state?.driveEnabled === true;
    get('motion-state').textContent = !connected ? 'Disconnected' : capturing ? 'Capturing'
        : moving ? 'Moving' : driveEnabled ? 'Stopped' : 'Motors locked';
    for (const button of select('[data-direction]')) {
        button.disabled = !isOperator || !connected || !driveEnabled || capturing || Boolean(continuousSurvey);
        button.classList.toggle('active', direction === button.dataset.direction && connected);
    }
    get('pond-controls').hidden = !state?.pond;
    get('pond-go').disabled = !isOperator || !connected || capturing || moving || !point || Boolean(continuousSurvey);
    get('pond-survey').disabled = !isOperator || !connected || (!continuousSurvey && (capturing || moving || !session));
    get('pond-survey').textContent = continuousSurvey ? 'Stop continuous survey' : 'Start continuous survey';
    if (state?.pond) {
        get('pond-position').textContent = state.pond.arrived
            ? '3D pond: arrived at ' + state.pond.arrived
            : '3D pond: ' + state.pond.distance.toFixed(1) + ' m from ' + state.pond.point;
    }
    get('stop').disabled = !isOperator || !connected;
    get('power').disabled = !isOperator || !connected || !driveEnabled || capturing || moving;
    const readingsAvailable = Object.keys(metrics).some(metric => Number.isFinite(state?.reading?.[metric]));
    get('capture').disabled = !isOperator || !connected || capturing || moving ||
        !session || !point || !readingsAvailable || Boolean(continuousSurvey);
    get('cancel').hidden = !isOperator || !captureId;
    get('cancel').disabled = captureStarting;
    for (const dropdown of select('.session-select')) dropdown.disabled = capturing || Boolean(continuousSurvey);
}

function buildGrid(grid, legend, summary, metric, selected, onSelect) {
    const values = summary?.cells || cells.map(cell => ({ cell, mean: null, readings: 0, samples: 0 }));
    const focused = document.activeElement?.dataset.cell;
    const restoreFocus = grid.contains(document.activeElement);
    grid.replaceChildren(...values.map(value => {
        const button = document.createElement('button');
        button.type = 'button';
        button.className = 'cell';
        button.dataset.cell = value.cell;
        button.setAttribute('aria-pressed', value.cell === selected);
        const label = document.createElement('span');
        label.className = 'cell-id';
        label.textContent = value.cell;
        const display = document.createElement('strong');
        display.className = 'cell-value';
        display.textContent = format(value.mean, metric);
        const count = document.createElement('span');
        count.className = 'cell-meta';
        count.textContent = value.readings === 0
            ? (value.samples ? 'No reading' : 'No samples')
            : value.readings + (value.readings === 1 ? ' reading' : ' readings');
        button.setAttribute('aria-label', [value.cell, metrics[metric], display.textContent, count.textContent].join(', '));
        if (value.mean !== null) {
            const span = summary.max - summary.min;
            button.dataset.level = span === 0 ? 2 : Math.round((value.mean - summary.min) * 4 / span);
        }
        button.append(label, display, count);
        button.addEventListener('click', () => onSelect(value, metric));
        return button;
    }));
    if (restoreFocus) [...grid.children].find(cell => cell.dataset.cell === focused)?.focus();
    if (!summary || summary.min === null) {
        legend.textContent = 'No readings for this metric yet';
        return;
    }
    const scale = document.createElement('span');
    scale.className = 'scale';
    scale.setAttribute('aria-hidden', 'true');
    legend.replaceChildren('Low ' + format(summary.min, metric), scale, 'High ' + format(summary.max, metric));
}

function choosePoint(cell, surveyAction = false) {
    if (continuousSurvey && !surveyAction) return;
    point = cell;
    get('selected-point').textContent = cell ? cell + ' selected' : 'Choose a point';
    if (!captureId) captureFeedback('');
    for (const button of get('monitor-grid').children) {
        button.setAttribute('aria-pressed', button.dataset.cell === point);
    }
    updateControls();
}

async function refreshMonitor() {
    if (!session) return;
    const request = ++monitorRequest;
    const metric = activeMetric;
    const grid = get('monitor-grid');
    const legend = get('monitor-legend');
    try {
        const summary = await api(sessionPath() + '/map/' + metric);
        if (request !== monitorRequest) return;
        buildGrid(grid, legend, summary, metric, point, value => choosePoint(value.cell));
    } catch (error) {
        if (request === monitorRequest) notify(error.message, true);
    }
}

async function refreshMaps() {
    if (!session) return;
    const request = ++mapsRequest;
    const path = sessionPath();
    try {
        const data = await Promise.all(Object.keys(metrics).map(metric => api(path + '/map/' + metric)));
        if (request !== mapsRequest) return;
        select('[data-map]').forEach((panel, index) => {
            buildGrid(panel.querySelector('.grid'), panel.querySelector('.legend'), data[index], panel.dataset.map, '',
                (cell, metric) => {
                    for (const button of panel.querySelectorAll('.cell')) {
                        button.setAttribute('aria-pressed', button.dataset.cell === cell.cell);
                    }
                    get('map-detail').textContent =
                        cell.cell + ' · ' + metrics[metric] + ' · ' + format(cell.mean, metric) +
                        ' · ' + cell.readings + ' of ' + cell.samples + ' samples have this reading.';
                });
        });
    } catch (error) {
        if (request === mapsRequest) notify(error.message, true);
    }
}

async function refreshLog() {
    if (!session) return;
    const request = ++logRequest;
    const search = new URLSearchParams(filters);
    const path = sessionPath();
    search.set('page', page);
    get('export').href = '/api' + path + '/csv?' + filters;
    try {
        const result = await api(path + '/samples?' + search);
        if (request !== logRequest) return;
        get('page-number').textContent = 'Page ' + (page + 1);
        get('previous').disabled = page === 0;
        get('next').disabled = !result.hasNext;
        const rows = result.samples.map(sample => {
            const row = document.createElement('tr');
            const missing = Object.keys(metrics).filter(metric => sample[metric] == null).map(metric => metrics[metric]);
            for (const value of [
                sample.cell, timestamp.format(new Date(sample.capturedAt)), format(sample.ph, 'ph'),
                format(sample.turbidity, 'turbidity'), format(sample.temperature, 'temperature'),
                missing.length ? 'Unavailable: ' + missing.join(', ') : 'Complete'
            ]) {
                const cell = row.insertCell();
                cell.textContent = value;
            }
            return row;
        });
        if (!rows.length) {
            const row = document.createElement('tr');
            const cell = row.insertCell();
            cell.colSpan = 6;
            cell.textContent = filters.size ? 'No samples match these filters.' : 'No samples in this session yet.';
            rows.push(row);
        }
        get('sample-rows').replaceChildren(...rows);
    } catch (error) {
        if (request === logRequest) notify(error.message, true);
    }
}

function refreshView() {
    if (view === 'monitor') return refreshMonitor();
    if (view === 'maps') return refreshMaps();
    if (view === 'samples') return refreshLog();
}

async function loadSessions(selected) {
    const sessions = await api('/sessions');
    session = sessions.find(item => item.id === (selected || session))?.id || sessions[0]?.id;
    for (const dropdown of select('.session-select')) {
        dropdown.replaceChildren(...sessions.map(item => new Option(item.name, item.id)));
        dropdown.value = session;
    }
    updateControls();
    await refreshView();
}

function changeView() {
    const target = location.hash.slice(1);
    if (target === 'content') {
        get('content').focus();
        return;
    }
    const next = ['monitor', 'maps', 'samples', 'settings'].includes(target) ? target : 'monitor';
    const viewChanged = next !== view;
    if (view === 'monitor' && viewChanged && !gesture?.run) stopGesture();
    view = next;
    select('.view').forEach(section => { section.hidden = section.id !== view; });
    if (viewChanged) window.scrollTo(0, 0);
    select('[data-view]').forEach(link => {
        if (link.dataset.view === view) link.setAttribute('aria-current', 'page');
        else link.removeAttribute('aria-current');
    });
    notify('');
    refreshView();
}

async function poll() {
    try {
        const next = await api('/state');
        if (!next.connected) {
            stopContinuous('Survey stopped: simulator disconnected.', true);
            stopGesture();
        }
        const arrived = gesture?.target && next.pond?.arrivedMotion === gesture.id ? gesture : undefined;
        renderState(next);
        if (arrived) {
            stopGesture();
            if (arrived.run && continuousSurvey === arrived.run) {
                beginCapture(arrived.run);
            } else if (!arrived.run) {
                notify('Arrived at ' + next.pond.arrived + '. Ready to sample.');
            }
        }
        if (captureId && !captureStarting) {
            if (next.capture?.id === captureId) showCapture(next.capture);
            else {
                try { showCapture(await api('/capture/' + captureId)); }
                catch (error) {
                    if (error.status === 404) {
                        stopContinuous('Survey stopped: capture could not be confirmed.', true);
                        resetCapture('Capture could not be confirmed. Try again.', true);
                    }
                }
            }
        }
        if (lastVersion !== undefined && lastVersion !== next.sampleVersion) refreshView();
        lastVersion = next.sampleVersion;
    } catch {
        stopContinuous('Survey stopped: connection unavailable.', true);
        stopGesture();
        renderState({ ...state, connected: false, direction: null, moving: false, driveEnabled: false });
    } finally {
        setTimeout(poll, 420);
    }
}

async function startGesture(direction, pointerId, target, run) {
    if (gesture || !isOperator || !state?.connected) return;
    const current = { id: crypto.randomUUID(), direction, pointerId, target, run };
    gesture = current;
    updateControls();
    try {
        notify('');
        const power = Number(get('power').value);
        await post('/drive/start', { id: current.id, direction, target, power: target ? Math.max(20, power) : power });
        if (gesture === current) current.timer = setTimeout(() => heartbeat(current), 150);
    } catch (error) {
        if (gesture === current) {
            stopGesture();
            if (current.run) stopContinuous(error.message, true);
            notify(error.message, true);
        }
    }
}

async function heartbeat(current) {
    if (gesture !== current) return;
    try {
        await post('/drive/' + current.id + '/heartbeat', {});
        if (gesture === current) current.timer = setTimeout(() => heartbeat(current), 150);
    } catch (error) {
        if (gesture === current) {
            stopGesture();
            if (current.run) stopContinuous(error.message, true);
            notify(error.message, true);
        }
    }
}

function stopGesture(emergency = false) {
    const previous = gesture;
    if (!previous && !emergency) return;
    gesture = undefined;
    clearTimeout(previous?.timer);
    const id = emergency ? null : previous.id;
    post('/drive/stop', { id }, true).catch(error => {
        if (emergency) notify(error.message, true);
    });
    if (emergency && previous) post('/drive/stop', { id: previous.id }, true).catch(() => {});
    updateControls();
}

for (const button of select('[data-direction]')) {
    button.addEventListener('pointerdown', event => {
        if (event.button !== 0 || !event.isPrimary || gesture) return;
        event.preventDefault();
        button.focus({ preventScroll: true });
        button.setPointerCapture(event.pointerId);
        startGesture(button.dataset.direction, event.pointerId);
    });
    for (const eventName of ['pointerup', 'pointercancel', 'lostpointercapture']) {
        button.addEventListener(eventName, event => {
            if (gesture?.pointerId === event.pointerId) stopGesture();
        });
    }
    button.addEventListener('keydown', event => {
        if (event.key !== ' ' && event.key !== 'Enter') return;
        event.preventDefault();
        if (!event.repeat) startGesture(button.dataset.direction, 'keyboard');
    });
    button.addEventListener('keyup', event => {
        if ((event.key === ' ' || event.key === 'Enter') && gesture?.pointerId === 'keyboard') stopGesture();
    });
    button.addEventListener('blur', () => {
        if (gesture?.pointerId === 'keyboard') stopGesture();
    });
}
const pondKeys = {
    ArrowUp: 'FORWARD', ArrowDown: 'REVERSE', ArrowLeft: 'LEFT', ArrowRight: 'RIGHT'
};
window.addEventListener('keydown', event => {
    if (view !== 'monitor' || !state?.pond || !isOperator || event.altKey || event.ctrlKey || event.metaKey) return;
    if (event.key === 'Escape' && (gesture || continuousSurvey)) {
        event.preventDefault();
        stopContinuous('Continuous survey stopped.');
        stopGesture(true);
        return;
    }
    if (event.target instanceof HTMLElement && event.target.closest('input, select, textarea, [contenteditable], [role="textbox"]')) return;
    const direction = pondKeys[event.key];
    if (!direction) return;
    event.preventDefault();
    if (event.repeat || gesture || continuousSurvey) return;
    if (!document.querySelector('[data-direction="' + direction + '"]').disabled) {
        startGesture(direction, event.key);
    }
});
window.addEventListener('keyup', event => {
    if (pondKeys[event.key] && gesture?.pointerId === event.key) {
        event.preventDefault();
        stopGesture();
    }
});

get('pond-go').addEventListener('click', () => {
    if (point && state?.pond) startGesture(null, 'pond', point);
});
function stopContinuous(message, error = false) {
    const run = continuousSurvey;
    if (!run) return;
    continuousSurvey = undefined;
    clearTimeout(run.timer);
    if (gesture?.run === run) stopGesture();
    if (run.capture && !captureStarting) {
        post('/capture/' + run.capture + '/cancel', {}, true).catch(() => {});
    }
    get('pond-survey-status').textContent = message;
    if (error) notify(message, true);
    updateControls();
}

function nextSurveyPoint(run) {
    if (continuousSurvey !== run) return;
    const cell = surveyRoute[run.index];
    choosePoint(cell, true);
    get('pond-survey-status').textContent = 'Pass ' + run.pass + ' · Navigating to ' + cell;
    startGesture(null, 'survey', cell, run);
}

get('pond-survey').addEventListener('click', () => {
    if (continuousSurvey) {
        stopContinuous('Continuous survey stopped.');
    } else if (isOperator && state?.pond && state.connected && session) {
        continuousSurvey = {index: 0, pass: 1};
        nextSurveyPoint(continuousSurvey);
    }
});
get('stop').addEventListener('click', () => {
    stopContinuous('Continuous survey stopped.');
    stopGesture(true);
});
function leaveControls() {
    stopContinuous('Survey stopped when the dashboard lost focus.');
    stopGesture();
}
window.addEventListener('blur', leaveControls);
window.addEventListener('pagehide', leaveControls);
document.addEventListener('visibilitychange', () => { if (document.hidden) leaveControls(); });
get('power').addEventListener('input', event => { get('power-value').value = event.target.value + '%'; });

function resetCapture(message, error) {
    captureId = undefined;
    captureFeedback(message, error);
    updateControls();
}

function showCapture(capture) {
    if (!capture || capture.id !== captureId) return;
    if (capture.status === 'PENDING') {
        captureFeedback(capture.message);
        return;
    }
    const run = continuousSurvey;
    resetCapture(capture.message, capture.status === 'FAILED');
    if (!run || run.capture !== capture.id) return;
    run.capture = undefined;
    if (capture.status !== 'SAVED') {
        stopContinuous(capture.message, capture.status === 'FAILED');
        return;
    }
    run.index += 1;
    let wait = 550;
    if (run.index === surveyRoute.length) {
        get('pond-survey-status').textContent = 'Pass ' + run.pass + ' saved. Next pass starts in 6 seconds.';
        run.index = 0;
        run.pass += 1;
        wait = 6000;
    }
    run.timer = setTimeout(() => nextSurveyPoint(run), wait);
}

async function beginCapture(run) {
    const id = crypto.randomUUID();
    captureId = id;
    if (run) {
        run.capture = id;
        get('pond-survey-status').textContent = 'Pass ' + run.pass + ' · Collecting at ' + point;
    }
    captureStarting = true;
    captureFeedback('Starting capture…');
    updateControls();
    try {
        showCapture(await post('/capture', { id, sessionId: session, cell: point }));
    } catch (error) {
        if (error.status === 0) captureFeedback('Checking whether the capture started…');
        else {
            if (run && continuousSurvey === run) stopContinuous(error.message, true);
            resetCapture(error.message, true);
        }
    } finally {
        captureStarting = false;
        if (run && continuousSurvey !== run && captureId === id) {
            post('/capture/' + id + '/cancel', {}, true).catch(() => {});
        }
        updateControls();
    }
}
get('capture').addEventListener('click', () => beginCapture());
get('cancel').addEventListener('click', async () => {
    try {
        await post('/capture/' + captureId + '/cancel', {});
    } catch (error) {
        captureFeedback(error.message, true);
    }
});

get('metric-switch').addEventListener('click', event => {
    const button = event.target.closest('[data-metric]');
    if (!button) return;
    activeMetric = button.dataset.metric;
    select('[data-metric]').forEach(item => item.setAttribute('aria-pressed', item === button));
    refreshMonitor();
});
for (const dropdown of select('.session-select')) {
    dropdown.addEventListener('change', event => {
        session = event.target.value;
        select('.session-select').forEach(item => { item.value = session; });
        page = 0;
        choosePoint(null);
        get('map-detail').textContent = 'Select a point to see its sample count.';
        refreshView();
    });
}

get('filters').addEventListener('submit', event => {
    event.preventDefault();
    const next = new FormData(event.target);
    if (next.get('from') && next.get('to') && next.get('from') > next.get('to')) {
        notify('The end date must be on or after the start date.', true);
        return;
    }
    notify('');
    filters = new URLSearchParams([...next].filter(([, value]) => value));
    page = 0;
    refreshLog();
});
get('filters').addEventListener('reset', () => {
    notify('');
    filters = new URLSearchParams();
    page = 0;
    refreshLog();
});
get('previous').addEventListener('click', () => { page--; refreshLog(); });
get('next').addEventListener('click', () => { page++; refreshLog(); });
get('point-filter').append(...cells.map(cell => new Option(cell, cell)));

get('simulate')?.addEventListener('change', () => { settingsDirty = true; });
get('simulate')?.addEventListener('submit', async event => {
    event.preventDefault();
    const form = event.target;
    const data = {};
    for (const input of form.querySelectorAll('input')) data[input.name] = input.checked;
    const button = form.querySelector('button');
    button.disabled = true;
    try {
        const updated = await post('/simulator/faults', data);
        settingsDirty = false;
        renderState(updated);
        notify('Simulator settings applied.');
    } catch (error) {
        settingsDirty = true;
        notify(error.message, true);
    } finally {
        button.disabled = false;
    }
});
get('new-session')?.addEventListener('submit', async event => {
    event.preventDefault();
    const button = event.target.querySelector('button');
    button.disabled = true;
    try {
        const created = await post('/sessions', { name: get('session-name').value });
        event.target.reset();
        await loadSessions(created.id);
        choosePoint(null);
        page = 0;
        notify('Session created.');
    } catch (error) {
        notify(error.message, true);
    } finally {
        button.disabled = false;
    }
});

window.addEventListener('hashchange', changeView);
changeView();
loadSessions().catch(error => notify(error.message, true));
poll();
