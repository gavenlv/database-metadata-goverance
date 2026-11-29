(() => {
    'use strict';

    const SVG_NS = 'http://www.w3.org/2000/svg';
    const PALETTE_DARK = ['#ffd84d', '#4cc9f0', '#9b8cff', '#ff7ab6', '#3ddc97', '#ffab4c'];
    const PALETTE_LIGHT = ['#b7791f', '#0b7285', '#6741d9', '#d6336c', '#2b8a3e', '#e8590c'];
    const TCP_COLORS = {dark: '#4cc9f0', light: '#0b7285'};
    const HTTP_COLORS = {dark: '#9b8cff', light: '#6741d9'};
    const ANOMALY_COLORS = {
        dark: {
            slow_sql: '#ffab4c',
            error_sql: '#ff6b7a',
            mutation: '#9b8cff',
            non_replicated_table: '#4cc9f0',
            final_sql: '#ffd84d',
            large_join: '#3ddc97'
        },
        light: {
            slow_sql: '#e8590c',
            error_sql: '#c92a2a',
            mutation: '#6741d9',
            non_replicated_table: '#0b7285',
            final_sql: '#b7791f',
            large_join: '#2b8a3e'
        }
    };

    const storage = {
        get(key) {
            try {
                return localStorage.getItem(key);
            } catch (error) {
                return null;
            }
        },
        set(key, value) {
            try {
                localStorage.setItem(key, value);
            } catch (error) {
                // Storage can be blocked (private mode, embedded frame); the UI keeps working.
            }
        }
    };

    const savedInterval = storage.get('ch.interval');
    const savedRange = storage.get('ch.range');
    const DEFAULT_INTERVAL = 60000;
    const ALLOWED_INTERVALS = [60000, 300000, 600000, 0];
    const storedInterval = savedInterval === null ? DEFAULT_INTERVAL : Number(savedInterval);

    const state = {
        theme: document.documentElement.dataset.theme === 'light' ? 'light' : 'dark',
        interval: ALLOWED_INTERVALS.includes(storedInterval) ? storedInterval : DEFAULT_INTERVAL,
        range: savedRange === null ? 15 : Number(savedRange),
        timer: null,
        snapshot: null,
        history: null,
        anomalySummary: null,
        anomalyOpenRule: null,
        anomalyDatabase: '',
        anomalyRequestId: 0,
        anomalyTimeseries: null,
        usersReport: null,
        databasesReport: null,
        lowPerfReport: null,
        userOpen: null,
        userRequestId: 0,
        workloadRequestId: 0,
        lastWorkloadAt: 0,
        lastLowPerfAt: 0,
        metadataOverview: null,
        metadataObjects: null,
        metadataOpen: null,
        metadataRequestId: 0,
        lastMetadataAt: 0,
        colors: new Map(),
        charts: [
            {id: 'chartThroughput', legend: 'legendThroughput'},
            {id: 'chartLatency', legend: 'legendLatency'},
            {id: 'chartMemory', legend: 'legendMemory'},
            {id: 'chartConnections', legend: 'legendConnections'}
        ]
    };

    const $ = (id) => document.getElementById(id);

    /* ------------------------------------------------------------ helpers */

    function esc(value) {
        return String(value == null ? '' : value).replace(/[&<>"']/g, (c) => ({
            '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
        }[c]));
    }

    function isNum(value) {
        return value !== null && value !== undefined && Number.isFinite(Number(value));
    }

    function fmtInt(value) {
        if (!isNum(value)) return '—';
        const n = Number(value);
        if (Math.abs(n) >= 1e9) return (n / 1e9).toFixed(2) + 'B';
        if (Math.abs(n) >= 1e6) return (n / 1e6).toFixed(2) + 'M';
        if (Math.abs(n) >= 1e4) return (n / 1e3).toFixed(1) + 'K';
        return n.toLocaleString('en-US');
    }

    function fmtRate(value) {
        if (!isNum(value)) return '—';
        const n = Number(value);
        if (n === 0) return '0';
        if (Math.abs(n) < 10) return n.toFixed(2);
        if (Math.abs(n) < 100) return n.toFixed(1);
        return n.toFixed(0);
    }

    function fmtNum(value, digits) {
        if (!isNum(value)) return '—';
        const n = Number(value);
        return n.toFixed(digits == null ? 1 : digits).replace(/\.0+$/, '');
    }

    function bytesParts(value) {
        if (!isNum(value)) return {value: '—', unit: ''};
        const units = ['B', 'KB', 'MB', 'GB', 'TB', 'PB'];
        let n = Math.abs(Number(value));
        let i = 0;
        while (n >= 1024 && i < units.length - 1) {
            n /= 1024;
            i++;
        }
        return {value: n.toFixed(i === 0 ? 0 : n < 10 ? 2 : 1), unit: units[i]};
    }

    function fmtBytes(value) {
        if (!isNum(value)) return '—';
        const parts = bytesParts(value);
        return parts.unit ? parts.value + ' ' + parts.unit : parts.value;
    }

    function fmtDuration(seconds) {
        if (!isNum(seconds)) return '—';
        const s = Math.max(0, Math.floor(Number(seconds)));
        const d = Math.floor(s / 86400);
        const h = Math.floor((s % 86400) / 3600);
        const m = Math.floor((s % 3600) / 60);
        if (d > 0) return d + 'd ' + h + 'h';
        if (h > 0) return h + 'h ' + m + 'm';
        return m + 'm ' + (s % 60) + 's';
    }

    function fmtElapsed(seconds) {
        if (!isNum(seconds)) return '—';
        const s = Number(seconds);
        if (s < 1) return (s * 1000).toFixed(0) + ' ms';
        if (s < 60) return s.toFixed(2) + ' s';
        return Math.floor(s / 60) + 'm ' + Math.floor(s % 60) + 's';
    }

    function fmtClock(ts) {
        if (!ts) return '—';
        return new Date(ts).toLocaleTimeString([], {hour12: false});
    }

    function fmtMillis(value) {
        if (!isNum(value)) return '—';
        const ms = Number(value);
        if (ms < 1000) return fmtNum(ms, ms < 10 ? 2 : 0) + ' ms';
        return fmtElapsed(ms / 1000);
    }

    function fmtRatio(value) {
        if (!isNum(value)) return '—';
        const percent = Number(value) * 100;
        if (percent === 0) return '0%';
        if (percent < 0.01) return '<0.01%';
        return (percent < 1 ? percent.toFixed(2) : percent.toFixed(1)) + '%';
    }

    function shortTime(value) {
        if (!value) return '—';
        const text = String(value);
        return text.length > 19 ? text.slice(0, 19) : text;
    }

    function formatInterval(ms) {
        if (!ms) return 'paused';
        const minutes = Math.round(ms / 60000);
        if (minutes >= 60 && minutes % 60 === 0) return (minutes / 60) + ' h';
        return minutes + ' min';
    }

    function isLight() {
        return state.theme === 'light';
    }

    function palette() {
        return isLight() ? PALETTE_LIGHT : PALETTE_DARK;
    }

    function tcpColor() {
        return isLight() ? TCP_COLORS.light : TCP_COLORS.dark;
    }

    function httpColor() {
        return isLight() ? HTTP_COLORS.light : HTTP_COLORS.dark;
    }

    function anomalyColor(ruleKey) {
        const colors = isLight() ? ANOMALY_COLORS.light : ANOMALY_COLORS.dark;
        return colors[ruleKey] || palette()[0];
    }

    function colorFor(node, index) {
        if (!state.colors.has(node)) {
            state.colors.set(node, palette()[index % palette().length]);
        }
        return state.colors.get(node);
    }

    async function getJSON(url) {
        const response = await fetch(url, {cache: 'no-store', headers: {'Accept': 'application/json'}});
        if (!response.ok) {
            throw new Error('Request failed: ' + response.status + ' ' + response.statusText);
        }
        return response.json();
    }

    /* ------------------------------------------------------------ charts */

    function svgEl(tag, attrs) {
        const el = document.createElementNS(SVG_NS, tag);
        if (attrs) {
            for (const [key, value] of Object.entries(attrs)) {
                el.setAttribute(key, value);
            }
        }
        return el;
    }

    function niceMax(value) {
        if (!Number.isFinite(value) || value <= 0) return 1;
        const exponent = Math.floor(Math.log10(value));
        const base = Math.pow(10, exponent);
        const n = value / base;
        const step = n <= 1 ? 1 : n <= 2 ? 2 : n <= 2.5 ? 2.5 : n <= 5 ? 5 : 10;
        return step * base;
    }

    function showChartEmpty(container, text) {
        container.querySelectorAll('svg').forEach((el) => el.remove());
        container.querySelectorAll('.chart-tooltip').forEach((el) => el.remove());
        let empty = container.querySelector('.chart-empty');
        if (!empty) {
            empty = document.createElement('div');
            empty.className = 'chart-empty';
            container.appendChild(empty);
        }
        empty.textContent = text;
    }

    function renderChart(container, cfg) {
        const labels = cfg.labels || [];
        const series = cfg.series || [];
        const hasValues = series.some((s) => (s.values || []).some(isNum));

        if (!labels.length || !hasValues) {
            showChartEmpty(container, labels.length ? 'No data in the selected range' : 'Waiting for samples…');
            return;
        }

        container.querySelectorAll('.chart-empty').forEach((el) => el.remove());
        container.querySelectorAll('svg').forEach((el) => el.remove());
        container.querySelectorAll('.chart-tooltip').forEach((el) => el.remove());

        const rect = container.getBoundingClientRect();
        const width = Math.max(rect.width - 12, 220);
        const height = Math.max(rect.height - 8, 150);
        const pad = {l: 54, r: 16, t: 14, b: 24};
        const plotW = width - pad.l - pad.r;
        const plotH = height - pad.t - pad.b;
        const count = labels.length;

        let peak = 0;
        series.forEach((s) => s.values.forEach((v) => {
            if (isNum(v)) peak = Math.max(peak, Number(v));
        }));
        const max = Math.max(niceMax(peak * 1.04), Math.pow(10, -6));

        const x = (index) => pad.l + (count === 1 ? plotW / 2 : (index / (count - 1)) * plotW);
        const y = (value) => pad.t + plotH - (Math.max(0, Number(value)) / max) * plotH;

        const svg = svgEl('svg', {viewBox: `0 0 ${width} ${height}`, role: 'img'});

        for (let i = 0; i <= 4; i++) {
            const value = (max / 4) * i;
            const ty = y(value);
            const grid = svgEl('line', {
                x1: pad.l, x2: width - pad.r, y1: ty, y2: ty,
                'stroke-width': 1, 'stroke-dasharray': i === 0 ? '0' : '3 5'
            });
            grid.style.stroke = 'var(--chart-grid)';
            svg.appendChild(grid);
            const text = svgEl('text', {
                x: pad.l - 9, y: ty + 3.2, 'text-anchor': 'end',
                'font-size': '9.5', 'font-family': 'inherit'
            });
            text.style.fill = 'var(--chart-text)';
            text.textContent = cfg.format(value);
            svg.appendChild(text);
        }

        const tickIndexes = count === 1 ? [0] : [0, Math.floor((count - 1) / 2), count - 1];
        tickIndexes.forEach((index, position) => {
            if (index == null || (position === 2 && index === tickIndexes[1])) return;
            const text = svgEl('text', {
                x: x(index), y: height - 6,
                'text-anchor': position === 0 ? 'start' : position === 2 ? 'end' : 'middle',
                'font-size': '9.5', 'font-family': 'inherit'
            });
            text.style.fill = 'var(--chart-text)';
            text.textContent = labels[index];
            svg.appendChild(text);
        });

        series.forEach((s, seriesIndex) => {
            let path = '';
            let started = false;
            s.values.forEach((value, index) => {
                if (!isNum(value)) {
                    started = false;
                    return;
                }
                const px = x(index);
                const py = y(value);
                path += (started ? ' L' : ' M') + px.toFixed(2) + ' ' + py.toFixed(2);
                started = true;
            });
            if (path) {
                const line = svgEl('path', {
                    d: path,
                    fill: 'none',
                    stroke: s.color || palette()[seriesIndex % palette().length],
                    'stroke-width': 1.9,
                    'stroke-linejoin': 'round',
                    'stroke-linecap': 'round',
                    'vector-effect': 'non-scaling-stroke'
                });
                svg.appendChild(line);
            }

            for (let index = s.values.length - 1; index >= 0; index--) {
                if (isNum(s.values[index])) {
                    svg.appendChild(svgEl('circle', {
                        cx: x(index), cy: y(s.values[index]), r: 2.8,
                        fill: s.color || palette()[seriesIndex % palette().length]
                    }));
                    break;
                }
            }
        });

        const crosshair = svgEl('line', {
            x1: 0, x2: 0, y1: pad.t, y2: pad.t + plotH,
            'stroke-width': 1, opacity: 0
        });
        crosshair.style.stroke = 'var(--chart-crosshair)';
        svg.appendChild(crosshair);

        const overlay = svgEl('rect', {
            x: pad.l, y: pad.t, width: plotW, height: plotH,
            fill: 'transparent', style: 'cursor:crosshair'
        });
        svg.appendChild(overlay);

        const tooltip = document.createElement('div');
        tooltip.className = 'chart-tooltip';

        const move = (event) => {
            const box = svg.getBoundingClientRect();
            const scale = width / box.width;
            const localX = (event.clientX - box.left) * scale;
            const ratio = count === 1 ? 0 : (localX - pad.l) / plotW;
            const index = Math.min(count - 1, Math.max(0, Math.round(ratio * (count - 1))));

            crosshair.setAttribute('x1', x(index));
            crosshair.setAttribute('x2', x(index));
            crosshair.setAttribute('opacity', 1);

            let html = '<div class="tt-time">' + esc(labels[index]) + '</div>';
            series.forEach((s) => {
                const value = s.values[index];
                html += '<div class="tt-row"><span class="tt-dot" style="background:' +
                    esc(s.color) + '"></span><span>' + esc(s.name) + '</span><b>' +
                    esc(cfg.format(value)) + '</b></div>';
            });
            tooltip.innerHTML = html;
            tooltip.style.opacity = '1';

            const px = 6 + x(index) * (box.width / width);
            const clamped = Math.min(Math.max(px, 72), box.width - 72);
            tooltip.style.left = clamped + 'px';
            tooltip.style.top = '4px';
        };

        const leave = () => {
            crosshair.setAttribute('opacity', 0);
            tooltip.style.opacity = '0';
        };

        overlay.addEventListener('mousemove', move);
        overlay.addEventListener('mouseleave', leave);

        container.appendChild(svg);
        container.appendChild(tooltip);
    }

    function renderLegend(el, series) {
        el.innerHTML = series.map((s) =>
            '<span class="legend-item"><span class="legend-dot" style="background:' +
            esc(s.color) + '"></span>' + esc(s.name) + '</span>'
        ).join('');
    }

    function renderCharts(history) {
        const labels = (history.timestamps || []).map(fmtClock);
        const nodes = history.nodes || [];

        nodes.forEach((node, index) => colorFor(node.name, index));

        const throughput = nodes.map((node, index) => ({
            name: node.name,
            color: colorFor(node.name, index),
            values: node.queryRate || []
        }));
        const latency = nodes.map((node, index) => ({
            name: node.name,
            color: colorFor(node.name, index),
            values: node.latencyMs || []
        }));
        const memory = nodes.map((node, index) => ({
            name: node.name,
            color: colorFor(node.name, index),
            values: node.memoryBytes || []
        }));
        const connections = [
            {name: 'TCP', color: tcpColor(), values: history.totalTcpConnections || []},
            {name: 'HTTP', color: httpColor(), values: history.totalHttpConnections || []}
        ];

        renderLegend($('legendThroughput'), throughput);
        renderLegend($('legendLatency'), latency);
        renderLegend($('legendMemory'), memory);
        renderLegend($('legendConnections'), connections);

        renderChart($('chartThroughput'), {labels, series: throughput, format: fmtRate});
        renderChart($('chartLatency'), {labels, series: latency, format: (v) => fmtNum(v, v < 10 ? 2 : 0)});
        renderChart($('chartMemory'), {labels, series: memory, format: fmtBytes});
        renderChart($('chartConnections'), {labels, series: connections, format: (v) => fmtInt(v)});
    }

    /* ------------------------------------------------------------ snapshot */

    function renderSnapshot(snapshot) {
        const nodes = snapshot.nodes || [];
        const totals = snapshot.totals || {};
        const online = nodes.filter((node) => node.online).length;
        const total = nodes.length;

        const pill = $('clusterPill');
        pill.classList.remove('pill--ok', 'pill--warn', 'pill--bad', 'pill--unknown');
        if (online === total && total > 0) {
            pill.classList.add('pill--ok');
        } else if (online > 0) {
            pill.classList.add('pill--warn');
        } else {
            pill.classList.add('pill--bad');
        }
        $('clusterText').textContent = online + '/' + total + ' nodes online';
        $('updatedAt').textContent = fmtClock(snapshot.timestamp);
        $('nodesBadge').textContent = online + '/' + total + ' online';

        $('kpiQps').textContent = fmtRate(totals.queryRate);
        $('kpiQpsSub').textContent = 'Failed ' + fmtRate(totals.failedQueryRate) +
            ' q/s · ' + fmtInt(totals.totalQueries) + ' total';

        $('kpiRunning').textContent = isNum(totals.runningQueries) ? fmtInt(totals.runningQueries) : '—';
        $('kpiRunningSub').textContent = online + ' of ' + total + ' nodes reporting';

        $('kpiLatency').textContent = isNum(totals.avgQueryLatencyMs)
            ? fmtNum(totals.avgQueryLatencyMs, totals.avgQueryLatencyMs < 10 ? 2 : 0)
            : '—';
        $('kpiLatencySub').textContent = 'weighted across online nodes';

        const memory = bytesParts(totals.memoryTrackingBytes);
        $('kpiMemory').textContent = memory.value;
        $('kpiMemoryUnit').textContent = memory.unit;
        $('kpiMemorySub').textContent = 'Resident ' + fmtBytes(totals.memoryResidentBytes);

        $('kpiConnections').textContent = isNum(totals.connections) ? fmtInt(totals.connections) : '—';
        $('kpiConnectionsSub').textContent = 'TCP ' + fmtInt(totals.tcpConnections) +
            ' · HTTP ' + fmtInt(totals.httpConnections);

        $('kpiDisk').textContent = isNum(totals.diskUsedPercent) ? fmtNum(totals.diskUsedPercent, 1) : '—';
        $('kpiDiskSub').textContent = fmtBytes(totals.diskUsedBytes) + ' of ' + fmtBytes(totals.diskTotalBytes);

        $('footerStatus').textContent = online === 0
            ? 'All nodes unreachable'
            : online + '/' + total + ' nodes healthy · ' +
              fmtInt(totals.totalQueries) + ' queries served';

        renderNodes(nodes);
        renderDiskList(nodes);
        renderQueries(snapshot.queries || [], nodes);
    }

    function renderNodes(nodes) {
        const body = $('nodesBody');
        if (!nodes.length) {
            body.innerHTML = '<tr><td colspan="10" class="empty">No nodes configured.</td></tr>';
            return;
        }

        body.innerHTML = nodes.map((node, index) => {
            const color = colorFor(node.name, index);
            const online = node.online;
            const percent = isNum(node.diskUsedPercent) ? Math.min(100, Math.max(0, node.diskUsedPercent)) : 0;
            const barClass = percent > 88 ? 'bar--crit' : percent > 72 ? 'bar--warn' : '';
            const status = online
                ? '<span class="status"><span class="dot"></span>Online</span>'
                : '<span class="status status--offline" title="' + esc(node.error) + '">' +
                  '<span class="dot"></span>Offline</span>';
            const failed = isNum(node.failedQueryRate) && node.failedQueryRate > 0;

            return '<tr>' +
                '<td><div class="node-name"><span class="legend-dot" style="display:inline-block;' +
                'margin-right:7px;background:' + esc(color) + '"></span>' + esc(node.name) + '</div>' +
                '<div class="node-host">' + esc(node.host || '—') + '</div></td>' +
                '<td>' + status + '</td>' +
                '<td class="mono">' + esc(node.version || '—') + '</td>' +
                '<td>' + fmtDuration(node.uptimeSeconds) + '</td>' +
                '<td class="num">' + fmtRate(node.queryRate) + '</td>' +
                '<td class="num">' + (isNum(node.runningQueries) ? fmtInt(node.runningQueries) : '—') + '</td>' +
                '<td class="num">' + fmtBytes(node.memoryTrackingBytes) + '</td>' +
                '<td class="num" title="TCP ' + fmtInt(node.tcpConnections) + ' · HTTP ' +
                fmtInt(node.httpConnections) + '">' + (isNum(node.connections) ? fmtInt(node.connections) : '—') +
                '</td>' +
                '<td><div class="disk-cell"><div class="bar ' + barClass + '"><span style="width:' +
                percent.toFixed(1) + '%"></span></div><span class="disk-pct">' +
                (isNum(node.diskUsedPercent) ? fmtNum(node.diskUsedPercent, 1) + '%' : '—') +
                '</span></div></td>' +
                '<td class="num' + (failed ? ' neg' : '') + '">' + fmtRate(node.failedQueryRate) + '</td>' +
                '</tr>';
        }).join('');
    }

    function renderDiskList(nodes) {
        const list = $('diskList');
        if (!nodes.length) {
            list.innerHTML = '<div class="empty">No nodes configured.</div>';
            return;
        }
        list.innerHTML = nodes.map((node) => {
            const percent = isNum(node.diskUsedPercent) ? Math.min(100, Math.max(0, node.diskUsedPercent)) : 0;
            const barClass = percent > 88 ? 'bar--crit' : percent > 72 ? 'bar--warn' : '';
            const free = isNum(node.diskFreeBytes) ? fmtBytes(node.diskFreeBytes) : '—';
            const total = isNum(node.diskTotalBytes) ? fmtBytes(node.diskTotalBytes) : '—';
            return '<div class="disk-item">' +
                '<div class="disk-item-head"><span class="name">' + esc(node.name) + '</span>' +
                '<span class="value">' + fmtBytes(node.diskUsedBytes) + ' / ' + total + '</span></div>' +
                '<div class="bar ' + barClass + '"><span style="width:' + percent.toFixed(1) + '%"></span></div>' +
                '<div class="disk-item-foot"><span>' +
                (isNum(node.diskUsedPercent) ? fmtNum(node.diskUsedPercent, 1) + '% used' : 'offline') +
                '</span><span>' + free + ' free</span></div>' +
                '</div>';
        }).join('');
    }

    function renderQueries(queries, nodes) {
        const body = $('queriesBody');
        $('queryCount').textContent = queries.length + (queries.length === 1 ? ' query' : ' queries');
        if (!queries.length) {
            body.innerHTML = '<tr><td colspan="6" class="empty">No active queries.</td></tr>';
            return;
        }
        const order = new Map((nodes || []).map((node) => [node.name, node]));
        body.innerHTML = queries.map((query) => {
            const node = order.get(query.node);
            const index = node ? (nodes || []).indexOf(node) : 0;
            const color = colorFor(query.node, index);
            return '<tr>' +
                '<td><span class="legend-dot" style="display:inline-block;margin-right:7px;background:' +
                esc(color) + '"></span>' + esc(query.node) + '</td>' +
                '<td>' + esc(query.user || '—') + '</td>' +
                '<td class="num">' + fmtElapsed(query.elapsedSeconds) + '</td>' +
                '<td class="num">' + fmtBytes(query.memoryBytes) + '</td>' +
                '<td class="num">' + fmtInt(query.readRows) + '</td>' +
                '<td><div class="query-text" title="' + esc(query.query) + '">' + esc(query.query) + '</div></td>' +
                '</tr>';
        }).join('');
    }

    function renderTables(tables) {
        const list = $('tablesList');
        if (!tables.length) {
            list.innerHTML = '<div class="empty">No user tables found.</div>';
            return;
        }
        const max = Math.max.apply(null, tables.map((table) => Number(table.bytes) || 0)) || 1;
        list.innerHTML = tables.map((table) => {
            const width = Math.max(2, (Number(table.bytes) / max) * 100);
            return '<div class="table-item">' +
                '<div class="table-item-top"><span class="table-name" title="' + esc(table.database) + '.' +
                esc(table.table) + '"><span class="db">' + esc(table.database) + '.</span>' +
                esc(table.table) + '</span><span class="table-size">' + fmtBytes(table.bytes) + '</span></div>' +
                '<div class="table-bar"><span style="width:' + width.toFixed(1) + '%"></span></div>' +
                '<div class="table-meta">' + fmtInt(table.rows) + ' rows · ' + fmtInt(table.parts) + ' parts</div>' +
                '</div>';
        }).join('');
    }

    /* ------------------------------------------------------------ anomalies */

    function ruleInfo(ruleKey) {
        return (state.anomalySummary && state.anomalySummary.rules || [])
            .find((rule) => rule.key === ruleKey);
    }

    async function loadAnomalies() {
        try {
            const summary = await getJSON('/api/anomalies');
            state.anomalySummary = summary;
            renderAnomalyCards(summary);
        } catch (error) {
            console.error(error);
            $('anomalyCards').innerHTML = '<div class="empty">Anomalies unavailable — check the API.</div>';
        }
    }

    function renderAnomalyCards(summary) {
        const rules = summary.rules || [];
        const container = $('anomalyCards');
        if (!rules.length) {
            container.innerHTML = '<div class="empty">No anomaly rules configured.</div>';
            return;
        }

        container.innerHTML = rules.map((rule) => {
            const stateClass = rule.error ? 'na' : rule.breached ? 'alert' : 'ok';
            const label = stateClass === 'alert' ? 'Alert' : stateClass === 'na' ? 'N/A' : 'OK';
            const value = rule.error && rule.count === 0 ? '—' : fmtInt(rule.count);
            const chips = (rule.byDatabase || []).slice(0, 3).map((entry) =>
                '<span class="db-chip" title="' + esc(entry.database) + '">' + esc(entry.database) +
                ' <b>' + fmtInt(entry.count) + '</b></span>'
            ).join('');

            return '<button type="button" class="anomaly-card anomaly-card--' + stateClass +
                '" data-rule="' + esc(rule.key) + '">' +
                '<div class="anomaly-head"><span class="anomaly-title">' + esc(rule.title) +
                '</span><span class="anomaly-state state--' + stateClass + '">' + label + '</span></div>' +
                '<div class="anomaly-value">' + value + '<span>' + esc(rule.unit) + '</span></div>' +
                '<div class="anomaly-desc">' + esc(rule.description) + '</div>' +
                '<div class="anomaly-dbs">' + (chips ||
                    '<span class="muted">' + (rule.error ? 'query log unavailable' : 'no hits') + '</span>') +
                '</div>' +
                '<span class="anomaly-link">View details →</span>' +
                '</button>';
        }).join('');
    }

    function openAnomaly(ruleKey) {
        const info = ruleInfo(ruleKey);
        if (!info) {
            return;
        }
        state.anomalyOpenRule = ruleKey;
        state.anomalyDatabase = '';
        state.anomalyTimeseries = null;
        $('anomalyModalTitle').textContent = info.title;
        $('anomalyModalSub').textContent = info.description;
        $('anomalyModal').hidden = false;
        document.body.classList.add('modal-open');

        const select = $('anomalyDbSelect');
        select.innerHTML = '<option value="">All databases</option>' +
            (info.byDatabase || []).map((entry) =>
                '<option value="' + esc(entry.database) + '">' + esc(entry.database) +
                ' (' + fmtInt(entry.count) + ')</option>'
            ).join('');
        select.value = '';

        loadAnomalyDetail();
    }

    function closeAnomaly() {
        state.anomalyOpenRule = null;
        state.anomalyDatabase = '';
        state.anomalyTimeseries = null;
        state.anomalyRequestId += 1;
        $('anomalyModal').hidden = true;
        document.body.classList.remove('modal-open');
    }

    async function loadAnomalyDetail() {
        const ruleKey = state.anomalyOpenRule;
        const info = ruleInfo(ruleKey);
        if (!ruleKey || !info) {
            return;
        }
        const requestId = ++state.anomalyRequestId;
        const detailParams = new URLSearchParams({hours: '24', limit: '200'});
        const seriesParams = new URLSearchParams({hours: '24', bucketMinutes: '60'});
        if (state.anomalyDatabase) {
            detailParams.set('database', state.anomalyDatabase);
            seriesParams.set('database', state.anomalyDatabase);
        }

        $('anomalyModalCount').textContent = '…';
        $('anomalyTable').innerHTML = '<div class="empty">Loading…</div>';
        $('anomalyChart').innerHTML = '';

        try {
            const [detail, timeseries] = await Promise.all([
                getJSON('/api/anomalies/' + encodeURIComponent(ruleKey) + '?' + detailParams),
                getJSON('/api/anomalies/timeseries?' + seriesParams)
            ]);
            if (requestId !== state.anomalyRequestId) {
                return;
            }
            state.anomalyDetail = detail;
            state.anomalyTimeseries = timeseries;
            $('anomalyModalSub').textContent = info.description +
                (detail.database ? ' · ' + detail.database : '');
            $('anomalyModalCount').textContent = detail.error
                ? 'Unavailable'
                : fmtInt(detail.total) + ' ' + (info.unit || 'items');
            renderAnomalyChart(timeseries, ruleKey, info.title);
            renderAnomalyTable(detail);
        } catch (error) {
            if (requestId !== state.anomalyRequestId) {
                return;
            }
            console.error(error);
            $('anomalyModalCount').textContent = 'Error';
            $('anomalyTable').innerHTML = '<div class="empty">Failed to load anomaly details.</div>';
        }
    }

    function renderAnomalyChart(timeseries, ruleKey, title) {
        const container = $('anomalyChart');
        container.innerHTML = '';
        if (timeseries.error) {
            container.innerHTML = '<div class="empty">Time series unavailable — query_log is not enabled.</div>';
            return;
        }
        const series = (timeseries.series || []).find((entry) => entry.rule === ruleKey);
        if (!series) {
            container.innerHTML = '<div class="empty">No history available for this rule.</div>';
            return;
        }
        const labels = (timeseries.buckets || []).map(fmtClock);
        const values = (series.counts || []).map(Number);
        renderChart(container, {
            labels,
            series: [{
                name: title,
                color: anomalyColor(ruleKey),
                values
            }],
            format: (value) => fmtInt(value)
        });
    }

    function renderAnomalyTable(detail) {
        const box = $('anomalyTable');
        const items = detail.items || [];
        if (detail.error) {
            box.innerHTML = '<div class="empty">' + esc(detail.error) + '</div>';
            return;
        }
        if (!items.length) {
            box.innerHTML = '<div class="empty">No matching items in this window.</div>';
            return;
        }

        const queryCell = (query) => '<td><div class="query-text" title="' + esc(query) + '">' +
            esc(query) + '</div></td>';
        let head;
        let row;

        if (detail.rule === 'non_replicated_table') {
            head = ['Node', 'Database', 'Table', 'Engine', 'Rows', 'Size'];
            row = (item) => '<tr><td>' + esc(item.node) + '</td><td>' + esc(item.database) +
                '</td><td class="mono">' + esc(item.table) + '</td><td>' + esc(item.engine) +
                '</td><td class="num">' + fmtInt(item.tableRows) + '</td><td class="num">' +
                fmtBytes(item.tableBytes) + '</td></tr>';
        } else if (detail.rule === 'large_join') {
            head = ['Time', 'Node', 'Database', 'User', 'Duration', 'Read rows', 'Joined tables', 'Query'];
            row = (item) => '<tr><td>' + esc(item.eventTime) + '</td><td>' + esc(item.node) +
                '</td><td>' + esc(item.database) + '</td><td>' + esc(item.user || '—') +
                '</td><td class="num">' + fmtElapsed(item.durationSeconds) + '</td><td class="num">' +
                fmtInt(item.readRows) + '</td><td class="mono">' + esc(item.table || '—') +
                (item.factJoin ? ' <span class="meta-tag meta-tag--warn">fact × fact</span>' : '') +
                '</td>' + queryCell(item.query) + '</tr>';
        } else if (detail.rule === 'error_sql') {
            head = ['Time', 'Node', 'Database', 'User', 'Exception', 'Query'];
            row = (item) => '<tr><td>' + esc(item.eventTime) + '</td><td>' + esc(item.node) +
                '</td><td>' + esc(item.database) + '</td><td>' + esc(item.user || '—') +
                '</td><td><div class="query-text" title="' + esc(item.exception) + '">' +
                esc(item.exception) + '</div></td>' + queryCell(item.query) + '</tr>';
        } else if (detail.rule === 'mutation') {
            head = ['Time', 'Node', 'Database', 'User', 'Duration', 'Query'];
            row = (item) => '<tr><td>' + esc(item.eventTime) + '</td><td>' + esc(item.node) +
                '</td><td>' + esc(item.database) + '</td><td>' + esc(item.user || '—') +
                '</td><td class="num">' + fmtElapsed(item.durationSeconds) + '</td>' +
                queryCell(item.query) + '</tr>';
        } else {
            head = ['Time', 'Node', 'Database', 'User', 'Duration', 'Memory', 'Query'];
            row = (item) => '<tr><td>' + esc(item.eventTime) + '</td><td>' + esc(item.node) +
                '</td><td>' + esc(item.database) + '</td><td>' + esc(item.user || '—') +
                '</td><td class="num">' + fmtElapsed(item.durationSeconds) + '</td><td class="num">' +
                fmtBytes(item.memoryBytes) + '</td>' + queryCell(item.query) + '</tr>';
        }

        box.innerHTML = '<table><thead><tr>' +
            head.map((column) => '<th>' + column + '</th>').join('') +
            '</tr></thead><tbody>' + items.map(row).join('') + '</tbody></table>';
    }

    /* ------------------------------------------------------------ theme */

    function applyTheme(theme) {
        state.theme = theme === 'light' ? 'light' : 'dark';
        document.documentElement.dataset.theme = state.theme;
        storage.set('ch.theme', state.theme);
        state.colors.clear();
        if (state.history) {
            renderCharts(state.history);
        }
        if (state.anomalyOpenRule && state.anomalyTimeseries) {
            const info = ruleInfo(state.anomalyOpenRule);
            renderAnomalyChart(state.anomalyTimeseries, state.anomalyOpenRule,
                info ? info.title : state.anomalyOpenRule);
        }
    }

    function toggleTheme() {
        applyTheme(isLight() ? 'dark' : 'light');
    }

    /* ------------------------------------------------------------ workload */

    function renderUsers(report) {
        const body = $('usersBody');
        const rows = report.users || [];
        const available = report.historyAvailable;
        $('usersBadge').textContent = available
            ? rows.length + (rows.length === 1 ? ' user' : ' users')
            : rows.length + ' users · query_log n/a';

        renderUserBreakdown(report);

        if (!rows.length) {
            body.innerHTML = '<tr><td colspan="10" class="empty">' +
                esc(report.error || 'No user activity in this window.') + '</td></tr>';
            return;
        }

        body.innerHTML = rows.map((user) => {
            const failed = available && user.failedQueries > 0;
            return '<tr class="row-click" data-user="' + esc(user.user) + '" title="View drilldown">' +
                '<td class="mono">' + esc(user.user) + '</td>' +
                '<td class="num">' + fmtInt(user.activeQueries) + '</td>' +
                '<td class="num">' + fmtInt(user.activeConnections) + '</td>' +
                '<td class="num">' + (available ? fmtInt(user.totalQueries) : '—') + '</td>' +
                '<td class="num' + (failed ? ' neg' : '') + '">' +
                (available ? fmtInt(user.failedQueries) : '—') + '</td>' +
                '<td class="num">' + (available ? fmtMillis(user.avgDurationMs) : '—') + '</td>' +
                '<td class="num">' + (available ? fmtMillis(user.totalTimeMs) : '—') + '</td>' +
                '<td class="num">' + (available ? fmtInt(user.readRows) : '—') + '</td>' +
                '<td class="num">' + (available ? fmtBytes(user.peakMemoryBytes) : '—') + '</td>' +
                '<td class="mono">' + (available ? esc(shortTime(user.lastSeen)) : '—') + '</td>' +
                '</tr>';
        }).join('');
    }

    function renderUserBreakdown(report) {
        const users = report.users || [];
        const live = users.filter((user) =>
            (Number(user.activeQueries) || 0) + (Number(user.activeConnections) || 0) +
            (Number(user.activeMemoryBytes) || 0) > 0
        );
        $('userBreakdownBadge').textContent =
            live.length + (live.length === 1 ? ' user live' : ' users live');

        renderBarList($('breakdownConnections'),
            users.map((user) => ({label: user.user, value: user.activeConnections})),
            fmtInt, 'No active connections.');
        renderBarList($('breakdownRunning'),
            users.map((user) => ({label: user.user, value: user.activeQueries})),
            fmtInt, 'No running queries.');
        renderBarList($('breakdownMemory'),
            users.map((user) => ({label: user.user, value: user.activeMemoryBytes})),
            fmtBytes, 'No active memory.');
    }

    function renderBarList(container, items, format, emptyText) {
        const rows = items
            .filter((item) => isNum(item.value) && Number(item.value) > 0)
            .sort((a, b) => Number(b.value) - Number(a.value))
            .slice(0, 6);
        if (!rows.length) {
            container.innerHTML = '<div class="empty">' + esc(emptyText) + '</div>';
            return;
        }
        const max = Math.max.apply(null, rows.map((item) => Number(item.value))) || 1;
        container.innerHTML = rows.map((item) => {
            const width = Math.max(2, (Number(item.value) / max) * 100);
            return '<div class="bar-row">' +
                '<span class="bar-label" title="' + esc(item.label) + '">' + esc(item.label) + '</span>' +
                '<div class="bar-track"><span style="width:' + width.toFixed(1) + '%"></span></div>' +
                '<b>' + esc(format(item.value)) + '</b>' +
                '</div>';
        }).join('');
    }

    function openUser(user) {
        state.userOpen = user;
        state.userRequestId += 1;
        $('userModalTitle').textContent = user;
        $('userModalSub').textContent = 'Live counters and query-log drilldown';
        $('userModal').hidden = false;
        document.body.classList.add('modal-open');
        loadUserDrilldown();
    }

    function closeUser() {
        state.userOpen = null;
        state.userRequestId += 1;
        $('userModal').hidden = true;
        if (!state.anomalyOpenRule) {
            document.body.classList.remove('modal-open');
        }
    }

    async function loadUserDrilldown() {
        const user = state.userOpen;
        if (!user) {
            return;
        }
        const requestId = ++state.userRequestId;
        $('userModalCount').textContent = '…';
        $('userSummary').innerHTML = '';
        $('userDatabases').innerHTML = '<div class="empty">Loading…</div>';
        $('userQueries').innerHTML = '<div class="empty">Loading…</div>';

        try {
            const detail = await getJSON('/api/workload/users/' + encodeURIComponent(user) +
                '?hours=24&limit=10');
            if (requestId !== state.userRequestId) {
                return;
            }
            renderUserDrilldown(detail);
        } catch (error) {
            if (requestId !== state.userRequestId) {
                return;
            }
            console.error(error);
            $('userModalCount').textContent = 'Error';
            $('userDatabases').innerHTML =
                '<div class="empty">Failed to load user drilldown.</div>';
            $('userQueries').innerHTML = '';
        }
    }

    function renderUserDrilldown(detail) {
        const summary = detail.summary;
        const available = detail.historyAvailable;
        $('userModalWindow').textContent = 'past ' + detail.windowHours + ' h';
        $('userModalCount').textContent = available
            ? (detail.slowQueries || []).length + ' slow queries'
            : 'query_log unavailable';

        $('userSummary').innerHTML = summary ? [
            summaryCard('Running', fmtInt(summary.activeQueries)),
            summaryCard('Connections', fmtInt(summary.activeConnections)),
            summaryCard('Active memory', fmtBytes(summary.activeMemoryBytes)),
            summaryCard('Queries', available ? fmtInt(summary.totalQueries) : '—'),
            summaryCard('Failed', available ? fmtInt(summary.failedQueries) : '—'),
            summaryCard('Avg duration', available ? fmtMillis(summary.avgDurationMs) : '—')
        ].join('') : '<div class="empty">No live data for this user.</div>';

        if (detail.error) {
            $('userDatabases').innerHTML = '<div class="empty">' + esc(detail.error) + '</div>';
            $('userQueries').innerHTML = '';
            return;
        }

        const databases = detail.databases || [];
        $('userDatabases').innerHTML = databases.length
            ? '<table><thead><tr><th>Database</th><th class="num">Queries</th>' +
              '<th class="num">Failed</th><th class="num">Time sum</th>' +
              '<th class="num">Read rows</th><th>Last seen</th></tr></thead><tbody>' +
              databases.map((row) => '<tr>' +
                  '<td class="mono">' + esc(row.database) + '</td>' +
                  '<td class="num">' + fmtInt(row.totalQueries) + '</td>' +
                  '<td class="num' + (row.failedQueries > 0 ? ' neg' : '') + '">' +
                  fmtInt(row.failedQueries) + '</td>' +
                  '<td class="num">' + fmtMillis(row.totalTimeMs) + '</td>' +
                  '<td class="num">' + fmtInt(row.readRows) + '</td>' +
                  '<td class="mono">' + esc(shortTime(row.lastSeen)) + '</td>' +
                  '</tr>').join('') +
              '</tbody></table>'
            : '<div class="empty">No query-log activity for this user.</div>';

        const queries = detail.slowQueries || [];
        $('userQueries').innerHTML = queries.length
            ? '<table><thead><tr><th>Time</th><th>Database</th><th class="num">Duration</th>' +
              '<th class="num">Memory</th><th class="num">Rows read</th><th>Query</th>' +
              '</tr></thead><tbody>' +
              queries.map((query) => '<tr>' +
                  '<td class="mono">' + esc(shortTime(query.eventTime)) + '</td>' +
                  '<td class="mono">' + esc(query.database) + '</td>' +
                  '<td class="num">' + fmtElapsed(query.durationSeconds) + '</td>' +
                  '<td class="num">' + fmtBytes(query.memoryBytes) + '</td>' +
                  '<td class="num">' + fmtInt(query.readRows) + '</td>' +
                  '<td><div class="query-text" title="' + esc(query.query) + '">' +
                  esc(query.query) + '</div></td>' +
                  '</tr>').join('') +
              '</tbody></table>'
            : '<div class="empty">No completed queries for this user.</div>';
    }

    function summaryCard(label, value) {
        return '<div class="summary-card"><span>' + esc(label) + '</span><b>' +
            esc(value) + '</b></div>';
    }

    function renderDatabases(report) {
        const body = $('databasesBody');
        const rows = report.databases || [];
        const available = report.historyAvailable;
        $('databasesBadge').textContent = rows.length +
            (rows.length === 1 ? ' database' : ' databases') + (available ? '' : ' · query_log n/a');

        if (!rows.length) {
            body.innerHTML = '<tr><td colspan="9" class="empty">' +
                esc(report.error || 'No databases found.') + '</td></tr>';
            return;
        }

        body.innerHTML = rows.map((database) => {
            const failed = available && database.failedQueries > 0;
            return '<tr>' +
                '<td class="mono">' + esc(database.database) + '</td>' +
                '<td class="num">' + fmtInt(database.tables) + '</td>' +
                '<td class="num">' + fmtBytes(database.storageBytes) + '</td>' +
                '<td class="num">' + fmtInt(database.activeQueries) + '</td>' +
                '<td class="num">' + (available ? fmtInt(database.totalQueries) : '—') + '</td>' +
                '<td class="num' + (failed ? ' neg' : '') + '">' +
                (available ? fmtInt(database.failedQueries) : '—') + '</td>' +
                '<td class="num">' + (available ? fmtMillis(database.totalTimeMs) : '—') + '</td>' +
                '<td class="num">' + (available ? fmtInt(database.readRows) : '—') + '</td>' +
                '<td class="num">' + (available ? fmtInt(database.users) : '—') + '</td>' +
                '</tr>';
        }).join('');
    }

    function renderLowPerf(report) {
        const body = $('lowPerfBody');
        const items = report.items || [];

        if (report.error) {
            $('lowPerfBadge').textContent = 'query_log unavailable';
            body.innerHTML = '<tr><td colspan="8" class="empty">' + esc(report.error) + '</td></tr>';
            return;
        }

        $('lowPerfBadge').textContent = items.length + (items.length === 1 ? ' query' : ' queries');
        if (!items.length) {
            body.innerHTML = '<tr><td colspan="8" class="empty">' +
                'No low performance queries in this window.</td></tr>';
            return;
        }

        body.innerHTML = items.map((item) => '<tr>' +
            '<td class="mono">' + esc(shortTime(item.eventTime)) + '</td>' +
            '<td class="mono">' + esc(item.database) + '</td>' +
            '<td>' + esc(item.user) + '</td>' +
            '<td class="num">' + fmtInt(item.readRows) + '</td>' +
            '<td class="num">' + fmtInt(item.resultRows) + '</td>' +
            '<td class="num">' + fmtRatio(item.resultRatio) + '</td>' +
            '<td class="num">' + fmtElapsed(item.durationSeconds) + '</td>' +
            '<td><div class="query-text" title="' + esc(item.query) + '">' +
            esc(item.query) + '</div></td>' +
            '</tr>').join('');
    }

    async function loadWorkload() {
        const requestId = ++state.workloadRequestId;
        try {
            const [users, databases] = await Promise.all([
                getJSON('/api/workload/users'),
                getJSON('/api/workload/databases')
            ]);
            if (requestId !== state.workloadRequestId) {
                return;
            }
            state.usersReport = users;
            state.databasesReport = databases;
            renderUsers(users);
            renderDatabases(databases);
            if (state.userOpen) {
                loadUserDrilldown();
            }
        } catch (error) {
            console.error(error);
            $('usersBadge').textContent = 'error';
            $('databasesBadge').textContent = 'error';
            $('usersBody').innerHTML =
                '<tr><td colspan="10" class="empty">Workload API unavailable.</td></tr>';
            $('databasesBody').innerHTML =
                '<tr><td colspan="9" class="empty">Workload API unavailable.</td></tr>';
        }
    }

    async function loadLowPerf() {
        try {
            const report = await getJSON('/api/workload/low-performance?hours=24&limit=20');
            state.lowPerfReport = report;
            renderLowPerf(report);
        } catch (error) {
            console.error(error);
            $('lowPerfBadge').textContent = 'error';
            $('lowPerfBody').innerHTML =
                '<tr><td colspan="8" class="empty">Low performance scan unavailable.</td></tr>';
        }
    }

    /* ------------------------------------------------------------ metadata */

    function metadataObjectsUrl() {
        const params = new URLSearchParams({limit: '100'});
        const database = $('metadataDbFilter') ? $('metadataDbFilter').value : '';
        const type = $('metadataType') ? $('metadataType').value : 'all';
        const search = $('metadataSearch') ? $('metadataSearch').value.trim() : '';
        if (database) {
            params.set('database', database);
        }
        if (type && type !== 'all') {
            params.set('type', type);
        }
        if (search) {
            params.set('search', search);
        }
        return '/api/metadata/objects?' + params.toString();
    }

    function metadataAlertsUrl() {
        const params = new URLSearchParams({limit: '200'});
        const database = $('metadataAlertDbFilter') ? $('metadataAlertDbFilter').value : '';
        const type = $('metadataAlertTypeFilter') ? $('metadataAlertTypeFilter').value : 'all';
        if (database) {
            params.set('database', database);
        }
        if (type && type !== 'all') {
            params.set('type', type);
        }
        return '/api/metadata/alerts?' + params.toString();
    }

    async function loadMetadata(force) {
        const now = Date.now();
        if (!force && now - state.lastMetadataAt < 60000) {
            return;
        }
        state.lastMetadataAt = now;
        try {
            const [overview, objects, alerts] = await Promise.all([
                getJSON('/api/metadata/overview?hours=24'),
                getJSON(metadataObjectsUrl()),
                getJSON(metadataAlertsUrl())
            ]);
            state.metadataOverview = overview;
            state.metadataObjects = objects;
            renderMetadataOverview(overview);
            renderMetadataObjects(objects);
            renderMetadataAlerts(alerts);
            if (state.metadataOpen) {
                loadMetadataObject(state.metadataOpen.database, state.metadataOpen.name);
            }
        } catch (error) {
            console.error(error);
            $('metadataCards').innerHTML =
                '<div class="empty">Metadata unavailable — check the API.</div>';
            $('metadataObjectsBody').innerHTML =
                '<tr><td colspan="8" class="empty">Metadata API unavailable.</td></tr>';
            $('metadataAlertBody').innerHTML =
                '<tr><td colspan="4" class="empty">Metadata alerts unavailable.</td></tr>';
        }
    }

    async function loadMetadataObjects() {
        try {
            const report = await getJSON(metadataObjectsUrl());
            state.metadataObjects = report;
            renderMetadataObjects(report);
        } catch (error) {
            console.error(error);
            $('metadataObjectsBody').innerHTML =
                '<tr><td colspan="8" class="empty">Metadata API unavailable.</td></tr>';
        }
    }

    async function loadMetadataAlerts() {
        try {
            const report = await getJSON(metadataAlertsUrl());
            renderMetadataAlerts(report);
        } catch (error) {
            console.error(error);
            $('metadataAlertBody').innerHTML =
                '<tr><td colspan="4" class="empty">Metadata alerts unavailable.</td></tr>';
        }
    }

    function metadataKpi(label, value, sub) {
        return '<article class="kpi">' +
            '<div class="kpi-head"><span class="kpi-label">' + esc(label) + '</span></div>' +
            '<div class="kpi-value">' + value + '</div>' +
            '<div class="kpi-sub">' + esc(sub) + '</div>' +
            '</article>';
    }

    function fillDatabaseSelect(select, databases) {
        if (!select) {
            return;
        }
        const current = select.value;
        select.innerHTML = '<option value="">All databases</option>' +
            databases.map((database) =>
                '<option value="' + esc(database.database) + '">' + esc(database.database) +
                ' (' + fmtInt(database.tables + database.views + database.dictionaries) + ')</option>'
            ).join('');
        if (current && databases.some((database) => database.database === current)) {
            select.value = current;
        }
    }

    function renderMetadataOverview(overview) {
        const objects = (overview.tableCount || 0) + (overview.viewCount || 0) +
            (overview.dictionaryCount || 0);
        const missingDescriptions = (overview.missingTableComments || 0) +
            (overview.missingColumnComments || 0);
        $('metadataCards').innerHTML = [
            metadataKpi('Objects', fmtInt(objects),
                fmtInt(overview.tableCount) + ' tables · ' + fmtInt(overview.viewCount) + ' views'),
            metadataKpi('Columns', fmtInt(overview.columnCount),
                fmtInt(overview.databaseCount) + ' databases'),
            metadataKpi('Naming violations', fmtInt(overview.namingViolations),
                fmtInt(overview.namingPrefixViolations) + ' prefix · ' +
                fmtInt(overview.namingSuffixViolations) + ' suffix'),
            metadataKpi('Missing descriptions', fmtInt(missingDescriptions),
                fmtInt(overview.missingTableComments) + ' objects · ' +
                fmtInt(overview.missingColumnComments) + ' columns'),
            metadataKpi('Governance alerts', fmtInt(overview.alertCount),
                'naming and description findings')
        ].join('');

        $('metadataNaming').textContent = overview.namingRule || overview.namingPattern || '—';
        $('metadataNaming').title = overview.namingRule || overview.namingPattern || '';
        $('metadataDbBadge').textContent = fmtInt(overview.databaseCount) + ' databases';
        renderMetadataDatabases(overview.databases || []);
        renderMetadataUsers(overview);

        fillDatabaseSelect($('metadataDbFilter'), overview.databases || []);
        fillDatabaseSelect($('metadataAlertDbFilter'), overview.databases || []);

        if (overview.error) {
            $('metadataObjectsBadge').textContent = 'partial';
        }
    }

    function renderMetadataDatabases(databases) {
        const body = $('metadataDatabasesBody');
        if (!databases.length) {
            body.innerHTML = '<tr><td colspan="8" class="empty">No user databases found.</td></tr>';
            return;
        }
        body.innerHTML = databases.map((database) => {
            const noDesc = (database.missingTableComments || 0) + (database.missingColumnComments || 0);
            return '<tr>' +
                '<td class="mono">' + esc(database.database) + '</td>' +
                '<td class="num">' + fmtInt(database.tables) + '</td>' +
                '<td class="num">' + fmtInt(database.views) + '</td>' +
                '<td class="num">' + fmtInt(database.columns) + '</td>' +
                '<td class="num">' + fmtInt(database.rows) + '</td>' +
                '<td class="num">' + fmtBytes(database.bytes) + '</td>' +
                '<td class="num' + (database.namingViolations > 0 ? ' neg' : '') + '">' +
                fmtInt(database.namingViolations) + '</td>' +
                '<td class="num' + (noDesc > 0 ? ' neg' : '') + '">' + fmtInt(noDesc) + '</td>' +
                '</tr>';
        }).join('');
    }

    function renderMetadataUsers(overview) {
        const body = $('metadataUsersBody');
        const users = overview.users || [];
        if (!overview.usageAvailable) {
            $('metadataUsersBadge').textContent = 'query_log n/a';
            body.innerHTML = '<tr><td colspan="5" class="empty">' +
                esc(overview.usageError || 'system.query_log is not enabled.') + '</td></tr>';
            return;
        }
        $('metadataUsersBadge').textContent = users.length + (users.length === 1 ? ' user' : ' users');
        if (!users.length) {
            body.innerHTML = '<tr><td colspan="5" class="empty">' +
                'No object access logged in this window.</td></tr>';
            return;
        }
        body.innerHTML = users.map((user) => '<tr>' +
            '<td class="mono">' + esc(user.user) + '</td>' +
            '<td class="num">' + fmtInt(user.objects) + '</td>' +
            '<td class="num">' + fmtInt(user.databases) + '</td>' +
            '<td class="num">' + fmtInt(user.queries) + '</td>' +
            '<td class="mono">' + esc(shortTime(user.lastSeen)) + '</td>' +
            '</tr>').join('');
    }

    function metadataAlertChips(object) {
        const chips = [];
        const prefix = object.namingPrefixViolations || 0;
        const suffix = object.namingSuffixViolations || 0;
        const columnNaming = Math.max(0, (object.namingViolations || 0) - prefix - suffix);
        if (prefix > 0) {
            chips.push('<span class="meta-tag meta-tag--warn">prefix</span>');
        }
        if (suffix > 0) {
            chips.push('<span class="meta-tag meta-tag--warn">suffix</span>');
        }
        if (columnNaming > 0) {
            chips.push('<span class="meta-tag meta-tag--warn">column naming ' +
                fmtInt(columnNaming) + '</span>');
        }
        if (object.missingTableComment) {
            chips.push('<span class="meta-tag meta-tag--warn">no table desc</span>');
        }
        if (object.missingColumnComments > 0) {
            chips.push('<span class="meta-tag meta-tag--warn">column desc ' +
                fmtInt(object.missingColumnComments) + '</span>');
        }
        return chips.length ? chips.join(' ') : '<span class="meta-tag meta-tag--ok">OK</span>';
    }

    function renderMetadataObjects(report) {
        const body = $('metadataObjectsBody');
        const objects = report.objects || [];
        $('metadataObjectsBadge').textContent = report.error
            ? 'unavailable'
            : fmtInt(report.total) + (report.total === 1 ? ' object' : ' objects') +
              ' · ' + fmtInt(report.alertCount) + ' alerts';

        if (report.error) {
            body.innerHTML = '<tr><td colspan="8" class="empty">' + esc(report.error) + '</td></tr>';
            return;
        }
        if (!objects.length) {
            body.innerHTML = '<tr><td colspan="8" class="empty">No matching objects.</td></tr>';
            return;
        }

        body.innerHTML = objects.map((object) => '<tr class="row-click" data-db="' +
            esc(object.database) + '" data-table="' + esc(object.name) + '" title="View definition">' +
            '<td class="mono"><span class="db">' + esc(object.database) + '.</span>' +
            esc(object.name) + '</td>' +
            '<td>' + esc(object.type) + '</td>' +
            '<td class="mono">' + esc(object.engine || '—') + '</td>' +
            '<td class="num">' + fmtInt(object.columnCount) + '</td>' +
            '<td class="num">' + fmtInt(object.rows) + '</td>' +
            '<td class="num">' + fmtBytes(object.bytes) + '</td>' +
            '<td>' + metadataAlertChips(object) + '</td>' +
            '<td>' + (object.comment ? esc(object.comment) : '<span class="muted">—</span>') + '</td>' +
            '</tr>').join('');
    }

    function renderMetadataAlerts(report) {
        const body = $('metadataAlertBody');
        const alerts = report.alerts || [];
        $('metadataAlertBadge').textContent = report.error
            ? 'unavailable'
            : fmtInt(report.total) + (report.total === 1 ? ' alert' : ' alerts');

        if (report.error) {
            body.innerHTML = '<tr><td colspan="4" class="empty">' + esc(report.error) + '</td></tr>';
            return;
        }
        if (!alerts.length) {
            body.innerHTML = '<tr><td colspan="4" class="empty">' +
                'No governance alerts for this selection.</td></tr>';
            return;
        }

        body.innerHTML = alerts.map((alert) => '<tr>' +
            '<td class="mono"><span class="db">' + esc(alert.database) + '.</span>' +
            esc(alert.object) + '</td>' +
            '<td class="mono">' + (alert.column ? esc(alert.column)
                : '<span class="muted">—</span>') + '</td>' +
            '<td><span class="meta-tag meta-tag--warn">' + esc(alert.type) + '</span></td>' +
            '<td class="metadata-alert-text">' + esc(alert.message) + '</td>' +
            '</tr>').join('');
    }

    function openMetadataObject(database, table) {
        state.metadataOpen = {database: database, name: table};
        state.metadataRequestId += 1;
        $('metadataModalTitle').textContent = database + '.' + table;
        $('metadataModalSub').textContent = 'Object definition and governance findings';
        $('metadataModalNode').textContent = 'Loading…';
        $('metadataModalBadge').textContent = '…';
        $('metadataSummary').innerHTML = '';
        $('metadataAlerts').innerHTML = '<div class="empty">Loading…</div>';
        $('metadataColumns').innerHTML = '<div class="empty">Loading…</div>';
        $('metadataDdl').textContent = '—';
        $('metadataModal').hidden = false;
        document.body.classList.add('modal-open');
        loadMetadataObject(database, table);
    }

    function closeMetadata() {
        state.metadataOpen = null;
        state.metadataRequestId += 1;
        $('metadataModal').hidden = true;
        if (!state.anomalyOpenRule && !state.userOpen) {
            document.body.classList.remove('modal-open');
        }
    }

    async function loadMetadataObject(database, table) {
        const requestId = ++state.metadataRequestId;
        try {
            const detail = await getJSON('/api/metadata/objects/' + encodeURIComponent(database) +
                '/' + encodeURIComponent(table));
            if (requestId !== state.metadataRequestId) {
                return;
            }
            renderMetadataObject(detail);
        } catch (error) {
            if (requestId !== state.metadataRequestId) {
                return;
            }
            console.error(error);
            $('metadataModalBadge').textContent = 'Error';
            $('metadataAlerts').innerHTML =
                '<div class="empty">Failed to load the object definition.</div>';
            $('metadataColumns').innerHTML = '';
        }
    }

    function renderMetadataObject(detail) {
        $('metadataModalSub').textContent = (detail.type || 'object') + ' · ' + (detail.engine || '—');
        $('metadataModalNode').textContent = 'Node ' + (detail.node || '—') +
            (detail.metadataModifiedAt ? ' · modified ' + shortTime(detail.metadataModifiedAt) : '');
        $('metadataModalBadge').textContent = fmtInt((detail.alerts || []).length) + ' alerts';

        $('metadataSummary').innerHTML = [
            summaryCard('Rows', fmtInt(detail.rows)),
            summaryCard('Size', fmtBytes(detail.bytes)),
            summaryCard('Columns', fmtInt((detail.columns || []).length)),
            summaryCard('Naming', detail.namingOk ? 'OK' : 'Violations'),
            summaryCard('Description', detail.comment ? 'Present' : 'Missing')
        ].join('');

        const alerts = detail.alerts || [];
        $('metadataAlerts').innerHTML = alerts.length
            ? alerts.map((alert) => '<div class="metadata-alert">' +
                '<span class="meta-tag meta-tag--warn">' + esc(alert.type) + '</span>' +
                '<span class="metadata-alert-text">' + esc(alert.message) + '</span>' +
                (alert.column ? '<span class="muted mono">' + esc(alert.column) + '</span>' : '') +
                '</div>').join('')
            : '<div class="empty">No governance findings for this object.</div>';

        const columns = detail.columns || [];
        $('metadataColumns').innerHTML = columns.length
            ? '<table><thead><tr><th>Column</th><th>Type</th><th>Default</th>' +
              '<th>Description</th><th>Naming</th></tr></thead><tbody>' +
              columns.map((column) => '<tr>' +
                  '<td class="mono">' + esc(column.name) + '</td>' +
                  '<td class="mono">' + esc(column.type) + '</td>' +
                  '<td class="mono">' + esc(column.defaultExpression || column.defaultKind || '—') +
                  '</td>' +
                  '<td>' + (column.comment ? esc(column.comment) : '<span class="muted">—</span>') +
                  '</td>' +
                  '<td>' + (column.namingOk ? '<span class="meta-tag meta-tag--ok">OK</span>'
                      : '<span class="meta-tag meta-tag--warn">naming</span>') + '</td>' +
                  '</tr>').join('') +
              '</tbody></table>'
            : '<div class="empty">No columns reported.</div>';

        $('metadataDdl').textContent = detail.createTableQuery || '—';
        if (detail.error) {
            $('metadataModalBadge').textContent = 'partial';
        }
    }

    /* ------------------------------------------------------------ polling */

    function showError(error) {
        const banner = $('errorBanner');
        banner.hidden = false;
        banner.textContent = 'Cannot reach the metrics API (' + (error && error.message ? error.message : 'unknown error') +
            '). Retrying automatically…';
        $('clusterText').textContent = 'API unreachable';
        const pill = $('clusterPill');
        pill.classList.remove('pill--ok', 'pill--warn', 'pill--unknown');
        pill.classList.add('pill--bad');
        $('footerStatus').textContent = 'Disconnected from metrics API';
    }

    function hideError() {
        $('errorBanner').hidden = true;
    }

    async function refreshAll(force) {
        try {
            const [snapshot, history] = await Promise.all([
                getJSON('/api/snapshot'),
                getJSON('/api/history?minutes=' + state.range + '&maxPoints=180')
            ]);
            state.snapshot = snapshot;
            state.history = history;
            hideError();
            renderSnapshot(snapshot);
            renderCharts(history);
            loadTables();
            loadAnomalies();
            loadMetadata(force);

            const now = Date.now();
            if (force || now - state.lastWorkloadAt >= 30000) {
                state.lastWorkloadAt = now;
                loadWorkload();
            }
            // The low-performance scan touches 24 h of query_log, so keep it at a slower cadence.
            if (force || now - state.lastLowPerfAt >= 300000) {
                state.lastLowPerfAt = now;
                loadLowPerf();
            }
        } catch (error) {
            console.error(error);
            showError(error);
        }
    }

    async function loadTables() {
        try {
            renderTables(await getJSON('/api/tables?limit=8'));
        } catch (error) {
            console.error(error);
        }
    }

    function schedule() {
        if (state.timer) {
            clearInterval(state.timer);
            state.timer = null;
        }
        if (state.interval > 0) {
            state.timer = setInterval(() => {
                if (!document.hidden) {
                    refreshAll();
                }
            }, state.interval);
        }
    }

    function applyInterval() {
        $('intervalSelect').value = String(state.interval);
        storage.set('ch.interval', String(state.interval));
        $('sampleInfo').textContent = formatInterval(state.interval);
        schedule();
    }

    function bindControls() {
        $('intervalSelect').addEventListener('change', (event) => {
            state.interval = Number(event.target.value) || 0;
            applyInterval();
            refreshAll(true);
        });

        $('rangeSelect').addEventListener('change', (event) => {
            state.range = Number(event.target.value) || 15;
            storage.set('ch.range', String(state.range));
            refreshAll(true);
        });

        $('themeBtn').addEventListener('click', toggleTheme);

        $('refreshBtn').addEventListener('click', () => {
            const button = $('refreshBtn');
            button.classList.add('spinning');
            setTimeout(() => button.classList.remove('spinning'), 400);
            refreshAll(true);
        });

        $('anomalyCards').addEventListener('click', (event) => {
            const card = event.target.closest('[data-rule]');
            if (card) {
                openAnomaly(card.dataset.rule);
            }
        });

        $('anomalyClose').addEventListener('click', closeAnomaly);
        document.querySelector('[data-anomaly-close]').addEventListener('click', closeAnomaly);
        document.addEventListener('keydown', (event) => {
            if (event.key === 'Escape') {
                if (state.anomalyOpenRule) {
                    closeAnomaly();
                }
                if (state.userOpen) {
                    closeUser();
                }
                if (state.metadataOpen) {
                    closeMetadata();
                }
            }
        });
        $('anomalyDbSelect').addEventListener('change', (event) => {
            state.anomalyDatabase = event.target.value;
            loadAnomalyDetail();
        });

        $('usersBody').addEventListener('click', (event) => {
            const row = event.target.closest('[data-user]');
            if (row) {
                openUser(row.dataset.user);
            }
        });
        $('userClose').addEventListener('click', closeUser);
        document.querySelector('[data-user-close]').addEventListener('click', closeUser);

        $('metadataObjectsBody').addEventListener('click', (event) => {
            const row = event.target.closest('[data-db]');
            if (row) {
                openMetadataObject(row.dataset.db, row.dataset.table);
            }
        });
        $('metadataClose').addEventListener('click', closeMetadata);
        document.querySelector('[data-metadata-close]').addEventListener('click', closeMetadata);
        $('metadataDbFilter').addEventListener('change', loadMetadataObjects);
        $('metadataType').addEventListener('change', loadMetadataObjects);
        $('metadataAlertDbFilter').addEventListener('change', loadMetadataAlerts);
        $('metadataAlertTypeFilter').addEventListener('change', loadMetadataAlerts);
        let metadataSearchTimer = null;
        $('metadataSearch').addEventListener('input', () => {
            clearTimeout(metadataSearchTimer);
            metadataSearchTimer = setTimeout(loadMetadataObjects, 300);
        });

        let resizeTimer = null;
        window.addEventListener('resize', () => {
            clearTimeout(resizeTimer);
            resizeTimer = setTimeout(() => {
                if (state.history) {
                    renderCharts(state.history);
                }
            }, 150);
        });
    }

    function init() {
        $('rangeSelect').value = String(state.range);
        applyInterval();
        bindControls();
        refreshAll(true);
    }

    init();
})();
