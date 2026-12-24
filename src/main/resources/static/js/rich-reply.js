/* Offline renderers. Only the server can designate a range as rich content. */
(() => {
    'use strict';
    const ui = window.PcbUI;
    const caps = () => window.PcbChatCaps || {};
    const libraries = new Map();
    const cleanups = new Map();
    const capturers = new WeakMap();
    const number = new Intl.NumberFormat('fa-IR', {maximumFractionDigits: 6});
    const dark = () => document.documentElement.dataset.theme === 'dark';

    /** Lazy loading keeps ordinary conversations free of visualization bundles. */
    function load(name) {
        if (!libraries.has(name)) libraries.set(name, new Promise((resolve, reject) => {
            const script = document.createElement('script');
            script.src = '/js/vendor/' + name;
            script.onload = resolve;
            script.onerror = reject;
            document.head.append(script);
        }));
        return libraries.get(name);
    }

    /** Use text nodes for every untrusted label. */
    function element(tag, cls, text) {
        const node = document.createElement(tag);
        if (cls) node.className = cls;
        if (text != null) node.textContent = text;
        return node;
    }

    function action(bar, icon, label, handler) {
        const button = element('button', 'rich-action');
        button.type = 'button';
        button.title = label;
        button.setAttribute('aria-label', label);
        button.append(element('i', 'bi bi-' + icon));
        button.addEventListener('click', handler);
        bar.append(button);
        return button;
    }

    function download(href, filename) {
        const a = element('a');
        a.href = href;
        a.download = filename;
        a.click();
    }

    /** Chart options are constructed here, never supplied by a model. */
    function chartOptions(data, kind, forceLight) {
        const isDark = !forceLight && dark();
        const ink = isDark ? '#dcebe8' : '#314644';
        const gridColor = isDark ? '#334945' : '#e5eceb';
        const options = {
            animation: false,
            backgroundColor: isDark ? '#162321' : '#ffffff',
            color: ['#14a88a','#528bea','#e79b37','#a281dc','#e76970','#35a6c2','#c477ab','#8baf43'],
            textStyle: {fontFamily: 'Vazirmatn, Tahoma', color: ink},
            tooltip: {trigger: 'item', renderMode: 'richText', confine: true,
                valueFormatter: v => number.format(v)},
            legend: {type: 'scroll', bottom: 0, textStyle: {color: ink}},
            aria: {enabled: false}
        };
        const items = data.series;
        if (kind === 'pie') {
            options.series = [{type: 'pie', radius: ['32%', '62%'], center: ['50%', '45%'],
                label: {color: ink, formatter: '{d}%'}, data: data.categories.map((name, i) =>
                    ({name, value: items[0].data[i]}))}];
        } else if (kind === 'radar') {
            options.radar = {indicator: data.categories.map(name => ({name})), radius: '60%',
                axisName: {color: ink}, splitArea: {show: false}};
            options.series = [{type: 'radar', data: items.map(s => ({name: s.name, value: s.data}))}];
        } else {
            options.grid = {left: 12, right: 12, top: 24, bottom: 50, containLabel: true};
            options.xAxis = {type: 'category', data: data.categories, inverse: true,
                axisLabel: {color: ink, hideOverlap: true, width: 110, overflow: 'truncate'}};
            options.yAxis = {type: 'value', position: 'right', axisLabel: {color: ink, formatter: v => number.format(v)},
                splitLine: {lineStyle: {color: gridColor}}};
            options.series = items.map(s => ({name: s.name, data: s.data,
                type: kind === 'mixed' ? s.type : kind, barMaxWidth: 48, symbolSize: 8}));
        }
        return options;
    }

    /** Resize with the chat pane, including drawer and fullscreen transitions. */
    async function chart(host, bar, data) {
        await load('echarts/echarts.min.js');
        await document.fonts.ready;
        if (!host.isConnected) return;
        const select = element('select', 'rich-select');
        select.setAttribute('aria-label', 'نوع نمودار');
        const types = {bar:'ستونی', line:'خطی', pie:'دایره‌ای', radar:'راداری', mixed:'ترکیبی'};
        if (data.series.length !== 1 || data.series[0].data.some(n => n < 0)) delete types.pie;
        if (data.categories.length < 3 || data.categories.length > 24) delete types.radar;
        if (data.chartType !== 'mixed') delete types.mixed;
        for (const [value, text] of Object.entries(types)) select.add(new Option(text, value));
        select.value = data.chartType;
        bar.prepend(select);
        const instance = window.echarts.init(host);
        const draw = () => instance.setOption(chartOptions(data, select.value, false), true);
        select.onchange = draw;
        const observer = new ResizeObserver(() => instance.resize());
        observer.observe(host);
        const theme = new MutationObserver(draw);
        theme.observe(document.documentElement, {attributes:true, attributeFilter:['data-theme']});
        const card = host.closest('.rich-card');
        if (card) {
            capturers.set(card, async () => {
                // Capture on a crisp white background for printable PDF output, even in dark mode.
                const wasDark = dark();
                if (wasDark) instance.setOption(chartOptions(data, select.value, true), true);
                const dataUrl = instance.getDataURL({type: 'png', pixelRatio: 2, backgroundColor: '#ffffff'});
                if (wasDark) draw();
                return dataUrl;
            });
        }
        if (caps().downloadVisual) {
            action(bar, 'download', 'ذخیره تصویر نمودار', () =>
                download(instance.getDataURL({type:'png', pixelRatio:2}), 'chart.png'));
        }
        cleanups.set(host, () => { observer.disconnect(); theme.disconnect(); instance.dispose(); });
        draw();
    }

    /** Prevent exported model text from becoming spreadsheet formulas. */
    function exportCell(value) {
        const raw = String(value ?? '');
        return typeof value === 'string' && /^[\s\uFEFF]*[=+\-@＝＋－＠]/u.test(raw) ? "'" + raw : raw;
    }

    /** Sort and filter actual scalar values. Generated field names avoid object path injection. */
    async function table(host, bar, data) {
        await load('tabulator-tables/tabulator.min.js');
        if (!host.isConnected) return;
        const search = element('input', 'rich-search');
        search.type = 'search';
        search.placeholder = 'جستجو در جدول…';
        search.setAttribute('aria-label', 'جستجو در جدول');
        const column = element('select', 'rich-select');
        column.setAttribute('aria-label', 'ستون جستجو');
        column.add(new Option('همه ستون‌ها', ''));
        data.columns.forEach((name, i) => column.add(new Option(name, 'c' + i)));
        const filters = element('div', 'rich-filters');
        filters.append(search, column);
        const grid = element('div');
        host.append(filters, grid);
        const rows = data.rows.map(row => Object.fromEntries(row.map((v, i) => ['c' + i, v])));
        const instance = new window.Tabulator(grid, {
            data:rows, textDirection:'rtl', layout:'fitColumns', pagination:data.rows.length > 10,
            paginationSize:10, paginationButtonCount:3, locale:'fa',
            langs:{fa:{pagination:{first:'اول', last:'آخر', prev:'قبلی', next:'بعدی',
                first_title:'اولین صفحه', last_title:'آخرین صفحه', prev_title:'صفحه قبل', next_title:'صفحه بعد'}}},
            placeholder:'موردی پیدا نشد',
            columns:data.columns.map((name,i) => ({
                field:'c'+i, title:ui.escapeHtml(name), minWidth:115, headerHozAlign:'right', hozAlign:'right',
                titleFormatter:() => element('span', '', name),
                sorter: rows.every(row => typeof row['c'+i] === 'number') ? 'number' : 'string',
                formatter:cell => {
                    const value = cell.getValue();
                    const text = typeof value === 'number' ? number.format(value) : String(value ?? '');
                    const span = element('bdi', '', text);
                    span.dir = ui.textDirection(text);
                    return span;
                }
            }))
        });
        cleanups.set(host, () => instance.destroy());
        const normalize = s => String(s ?? '').toLowerCase()
            .replace(/[۰-۹]/g, digit => digit.charCodeAt(0) - 1776).replace(/ي/g,'ی').replace(/ك/g,'ک');
        search.oninput = column.onchange = () => {
            const pattern = normalize(search.value.trim());
            instance.setFilter(row => (column.value ? [row[column.value]] : Object.values(row))
                .some(v => normalize(v).includes(pattern)));
        };
        const active = () => [data.columns, ...instance.getData('active').map(row =>
            data.columns.map((_,i) => row['c'+i]))];
        if (caps().copyCode) {
            action(bar, 'clipboard', 'کپی جدول', async () => {
                const text = active().map(row => row.map(v => exportCell(v).replace(/[\t\r\n]/g,' ')).join('\t')).join('\n');
                try { await ui.copyToClipboard(text); ui.toast('جدول کپی شد', 'success'); }
                catch { ui.toast('کپی جدول انجام نشد', 'error'); }
            });
        }
        if (caps().downloadVisual) {
            action(bar, 'download', 'دریافت فایل CSV', () => {
                const csv = active().map(row => row.map(v => '"' + exportCell(v).replace(/"/g,'""') + '"').join(',')).join('\r\n');
                const url = URL.createObjectURL(new Blob(['\uFEFF', csv], {type:'text/csv;charset=utf-8'}));
                download(url, 'table.csv');
                setTimeout(() => URL.revokeObjectURL(url), 1000);
            });
        }
    }

    let fontBytes;
    /** No same-origin access, network fetch, navigation hooks or remote assets in the frame. */
    async function diagram(host, tools, source, failure) {
        fontBytes ??= fetch('/fonts/vazirmatn/Vazirmatn-Variable.woff2').then(r => r.arrayBuffer());
        const font = await fontBytes;
        if (!host.isConnected) return;
        const frame = element('iframe', 'rich-frame');
        frame.title = 'دیاگرام؛ برای زوم از چرخ موس و برای جابه‌جایی از کشیدن استفاده کنید';
        frame.setAttribute('sandbox','allow-scripts');
        frame.src = '/js/diagram-frame.html';
        const controls = element('div', 'diagram-controls');
        controls.dir = 'ltr';
        tools.prepend(controls);
        const command = name => frame.contentWindow.postMessage({command:name}, '*');
        action(controls, 'dash-lg', 'کوچک‌نمایی', () => command('out'));
        const percent = action(controls, 'zoom-in', 'اندازهٔ واقعی', () => command('reset'));
        percent.classList.add('diagram-scale');
        percent.textContent = '…';
        action(controls, 'plus-lg', 'بزرگ‌نمایی', () => command('in'));
        action(controls, 'aspect-ratio', 'نمایش کل نمودار', () => command('fit'));
        if (caps().copyCode) {
            const copy = action(tools, 'clipboard', 'کپی کد Mermaid', async () => {
                try {
                    if (!await ui.copyToClipboard(source)) throw new Error('Clipboard unavailable');
                    ui.toast('کد Mermaid کپی شد', 'success');
                } catch {
                    ui.toast('کپی کد ممکن نشد', 'error');
                }
            });
            copy.append(element('span', '', 'کپی کد'));
        }
        let exportTimer;
        let save = null;
        const exportFailed = () => {
            clearTimeout(exportTimer);
            exportTimer = null;
            if (save) save.disabled = false;
            ui.toast('ذخیرهٔ تصویر نمودار ممکن نشد', 'error');
        };
        if (caps().downloadVisual) {
            save = action(tools, 'download', 'دانلود کل نمودار به‌صورت PNG', () => {
                save.disabled = true;
                exportTimer = setTimeout(exportFailed, 20000);
                command('png');
            });
            save.append(element('span', '', 'PNG'));
        }
        const setReady = ready => {
            for (const button of controls.children) button.disabled = !ready;
            if (save) save.disabled = !ready;
        };
        setReady(false);

        let timeout;
        const send = () => {
            clearTimeout(timeout);
            clearTimeout(exportTimer);
            exportTimer = null;
            setReady(false);
            timeout = setTimeout(failure, 18000);
            frame.contentWindow.postMessage({source, font, night:dark()}, '*');
        };
        frame.onload = send;
        const pendingLightCaptures = new Map();
        const card = host.closest('.rich-card');
        if (card) {
            capturers.set(card, () => new Promise(resolve => {
                const captureId = 'pdf-' + Math.random().toString(36).slice(2);
                const timer = setTimeout(() => {
                    pendingLightCaptures.delete(captureId);
                    resolve(null);
                }, 12000);
                pendingLightCaptures.set(captureId, blob => {
                    clearTimeout(timer);
                    pendingLightCaptures.delete(captureId);
                    if (!(blob instanceof Blob) || blob.type !== 'image/png') return resolve(null);
                    const reader = new FileReader();
                    reader.onload = () => resolve(typeof reader.result === 'string' ? reader.result : null);
                    reader.onerror = () => resolve(null);
                    reader.readAsDataURL(blob);
                });
                frame.contentWindow?.postMessage({command: 'png-light', captureId}, '*');
            }));
        }
        const receive = event => {
            if (event.source !== frame.contentWindow || !event.data) return;
            const {height, failed, zoom, png, exportError, pngLight, exportLightError, captureId} = event.data;
            if (captureId && pendingLightCaptures.has(captureId)) {
                pendingLightCaptures.get(captureId)(exportLightError ? null : pngLight);
                return;
            }
            if (failed || Number.isFinite(height)) {
                clearTimeout(timeout);
                if (failed) return failure();
                frame.style.height = Math.min(620, Math.max(150, height + 24)) + 'px';
                setReady(true);
            }
            if (Number.isFinite(zoom)) percent.textContent = number.format(Math.round(zoom * 100)) + '٪';
            // Accept an image only for an outstanding user-initiated download.
            if (exportTimer && (png || exportError)) {
                if (!(png instanceof Blob) || png.type !== 'image/png') return exportFailed();
                clearTimeout(exportTimer);
                exportTimer = null;
                if (save) save.disabled = false;
                const url = URL.createObjectURL(png);
                download(url, 'diagram.png');
                setTimeout(() => URL.revokeObjectURL(url), 30000);
            }
        };
        window.addEventListener('message', receive);
        const theme = new MutationObserver(send);
        theme.observe(document.documentElement, {attributes:true, attributeFilter:['data-theme']});
        cleanups.set(host, () => {
            clearTimeout(timeout);
            clearTimeout(exportTimer);
            theme.disconnect();
            window.removeEventListener('message', receive);
        });
        host.append(frame);
    }

    /** Mount once. A slow model must never reset a table filter or recreate a chart per token. */
    function widget(bubble, block, blockIndex, raw) {
        const labels = {chart:['bar-chart','نمودار'], table:['table','جدول'], mermaid:['diagram-3','دیاگرام']};
        const [icon, label] = labels[block.type];
        const card = element('section','rich-card');
        card.dir = 'rtl';
        card.dataset.blockIndex = String(blockIndex);
        card.dataset.blockType = block.type;
        const bar = element('div','rich-bar');
        const title = element('strong','rich-title', block.data.title || label);
        if (block.data.unit) title.append(element('small','', ' (' + block.data.unit + ')'));
        const tools = element('div','rich-tools');
        bar.append(element('i','bi bi-' + icon), title, tools);
        const host = element('div','rich-' + block.type);
        card.append(bar, host);
        bubble.append(card);
        if (card.requestFullscreen) action(tools,'arrows-fullscreen','نمایش تمام‌صفحه', async () => {
            try {
                if (document.fullscreenElement) await document.exitFullscreen();
                else await card.requestFullscreen();
            } catch { ui.toast('مرورگر اجازهٔ نمایش تمام‌صفحه را نداد', 'error'); }
        });
        const failure = () => {
            card.innerHTML = ui.renderMarkdown(raw, false);
            card.prepend(element('small','rich-error','نمایش تعاملی ممکن نشد. متن اصلی در دسترس است.'));
        };
        const observer = new IntersectionObserver(entries => {
            if (!entries.some(entry => entry.isIntersecting)) return;
            observer.disconnect();
            const render = block.type === 'chart' ? chart(host, tools, block.data)
                : block.type === 'table' ? table(host, tools, block.data) : diagram(host, tools, block.data, failure);
            render.catch(failure);
        }, {rootMargin:'500px'});
        cleanups.set(host, () => observer.disconnect());
        observer.observe(card);
    }

    /** Clean up observers and canvas resources on regeneration or removal. */
    new MutationObserver(() => {
        for (const [host, release] of cleanups) {
            if (!host.isConnected) {
                cleanups.delete(host);
                release();
            }
        }
    }).observe(document.body, {subtree:true, childList:true});

    const states = new WeakMap();
    /** Preserve disclosures the reader toggled before the next streamed token arrived. */
    function renderProse(container, markdown, live) {
        const expanded = Array.from(container.querySelectorAll('details.ai-details'), item => item.open);
        container.innerHTML = ui.renderMarkdown(markdown, live);
        container.querySelectorAll('details.ai-details').forEach((item, index) => {
            if (index < expanded.length) item.open = expanded[index];
        });
    }

    /** Offsets partition Markdown and widgets. Only the unfinished tail is re-rendered. */
    function render(bubble, text, blocks, live) {
        const raw = text.replace(/\r/g,'');
        let state = states.get(bubble);
        if (!state) {
            state = {offset:0, tail:element('div')};
            states.set(bubble,state);
            bubble.replaceChildren(state.tail);
        }
        blocks.forEach((block, blockIndex) => {
            if (!['chart','table','mermaid'].includes(block.type) || block.start < state.offset ||
                    block.end > raw.length || block.end <= block.start || !block.data) return;
            renderProse(state.tail, raw.slice(state.offset, block.start), false);
            widget(bubble, block, blockIndex, raw.slice(block.start, block.end));
            state.offset = block.end;
            state.tail = element('div');
            bubble.append(state.tail);
        });
        let tail = raw.slice(state.offset);
        // Keep unfinished payloads out of the visible text until validation succeeds.
        if (live) tail = hideOpenVisual(tail);
        renderProse(state.tail, tail, live);
    }

    /** Hide a fence or a still-open chart:/table: object without swallowing the prose after a finished one. */
    function hideOpenVisual(tail) {
        let next = tail.replace(/^\s*```(?:chart|table|mermaid)[ \t]*\n(?:(?!```)[\s\S])*$/im, 'در حال آماده‌سازی نمایش…');
        next = next.replace(/^\s*```[ \t]*[a-z0-9_+#.-]{0,32}[ \t]*\n\s*(?:flowchart|graph)[ \t]+(?:TD|TB|BT|LR|RL)\b(?:(?!```)[\s\S])*$/im, 'در حال آماده‌سازی نمایش…');
        const labeled = next.match(/(^|\n)([ \t]*(?:chart|table)[ \t]*:[ \t]*)(\{[\s\S]*)$/i);
        if (labeled && unclosedObject(labeled[3])) {
            return next.slice(0, labeled.index) + labeled[1] + 'در حال آماده‌سازی نمایش…';
        }
        next = next.replace(/(^|\n)[ \t]*mermaid[ \t]*(?:\n+[ \t]*[کك]پی(?:[ \t]+کد)?[ \t]*)?\n+[ \t]*pie\b[\s\S]*$/i,
            '$1در حال آماده‌سازی نمایش…');
        return next.replace(/(^|\n)[ \t]*(?:chart|table)[ \t]*:[ \t]*$/i, '$1در حال آماده‌سازی نمایش…');
    }

    function unclosedObject(json) {
        let depth = 0;
        let quote = false;
        let escaped = false;
        for (const ch of json) {
            if (quote) {
                if (escaped) escaped = false;
                else if (ch === '\\') escaped = true;
                else if (ch === '"') quote = false;
                continue;
            }
            if (ch === '"') quote = true;
            else if (ch === '{') depth++;
            else if (ch === '}') depth--;
        }
        return depth > 0 || quote;
    }

    /** Captures white-background PNG data URLs for mounted chart and diagram cards in a reply bubble. */
    async function captureVisuals(bubble) {
        const images = {};
        if (!bubble || !caps().downloadVisual) return images;
        const cards = bubble.querySelectorAll('.rich-card[data-block-index]');
        for (const card of cards) {
            const type = card.dataset.blockType;
            if (type !== 'chart' && type !== 'mermaid') continue;
            const capture = capturers.get(card);
            if (!capture) continue;
            try {
                const dataUrl = await capture();
                if (typeof dataUrl === 'string' && dataUrl.startsWith('data:image/png;base64,')) {
                    images[card.dataset.blockIndex] = dataUrl;
                }
            } catch {
                // Skip failed capture; server falls back to data table or note.
            }
        }
        return images;
    }

    /** Older messages and malformed metadata always retain their text representation. */
    function restore(bubble) {
        let blocks = [];
        try { blocks = JSON.parse(bubble.dataset.blocks || '[]'); } catch { /* Markdown fallback */ }
        render(bubble, bubble.textContent || '', Array.isArray(blocks) ? blocks : [], false);
    }
    window.RichReply = {render, restore, captureVisuals};
})();

