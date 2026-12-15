/* Offline renderers. Only the server can designate a range as rich content. */
(() => {
    'use strict';
    const ui = window.PcbUI;
    const caps = () => window.PcbChatCaps || {};
    const libraries = new Map();
    const cleanups = new Map();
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
    function chartOptions(data, kind) {
        const ink = dark() ? '#dcebe8' : '#314644';
        const gridColor = dark() ? '#334945' : '#e5eceb';
        const options = {
            animation: false,
            backgroundColor: dark() ? '#162321' : '#fff',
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
        const draw = () => instance.setOption(chartOptions(data, select.value), true);
        select.onchange = draw;
        const observer = new ResizeObserver(() => instance.resize());
        observer.observe(host);
        const theme = new MutationObserver(draw);
        theme.observe(document.documentElement, {attributes:true, attributeFilter:['data-theme']});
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

    /** Runs in the sandbox. Coordinates are CSS pixels relative to the frame, independent of RTL. */
    function diagramViewport(root) {
        let width, height, zoom = 1, x = 0, y = 0, fitted = true, drag;
        const clamp = (v, min, max) => Math.min(max, Math.max(min, v));
        const fitScale = () => Math.min(1, (innerWidth - 16) / width, (innerHeight - 16) / height);

        // Leave part of the drawing reachable even when dragged past an edge.
        function paint() {
            const margin = Math.min(40, width * zoom / 2, height * zoom / 2);
            x = clamp(x, margin - width * zoom, innerWidth - margin);
            y = clamp(y, margin - height * zoom, innerHeight - margin);
            root.style.transform = 'translate(' + x + 'px,' + y + 'px) scale(' + zoom + ')';
        }

        function center(fit) {
            fitted = fit;
            zoom = fit ? fitScale() : 1;
            x = (innerWidth - width * zoom) / 2;
            y = (innerHeight - height * zoom) / 2;
            paint();
            parent.postMessage({zoom}, '*');
        }

        // Keep the point under the cursor fixed as the drawing grows or shrinks.
        function magnify(factor, cx = innerWidth / 2, cy = innerHeight / 2) {
            fitted = false;
            const next = clamp(zoom * factor, Math.min(0.1, fitScale()), 6);
            x = cx - (cx - x) * next / zoom;
            y = cy - (cy - y) * next / zoom;
            zoom = next;
            paint();
            parent.postMessage({zoom}, '*');
        }

        window.addEventListener('wheel', event => {
            if (!width || !event.deltaY) return;
            event.preventDefault();
            magnify(event.deltaY < 0 ? 1.15 : 1 / 1.15, event.clientX, event.clientY);
        }, {passive:false});
        const area = document.documentElement;
        area.addEventListener('pointerdown', event => {
            if (!width || event.button !== 0 || !event.isPrimary) return;
            area.setPointerCapture(event.pointerId);
            drag = {id:event.pointerId, dx:event.clientX - x, dy:event.clientY - y};
            area.style.cursor = 'grabbing';
        });
        area.addEventListener('pointermove', event => {
            if (drag?.id !== event.pointerId) return;
            fitted = false;
            x = event.clientX - drag.dx;
            y = event.clientY - drag.dy;
            paint();
        });
        area.addEventListener('lostpointercapture', () => {
            drag = null;
            area.style.cursor = 'grab';
        });
        window.addEventListener('dblclick', () => { if (width) center(true); });
        window.addEventListener('resize', () => {
            if (width) fitted ? center(true) : paint();
        });
        return {
            mount(view) {
                width = view.viewBox.baseVal.width;
                height = view.viewBox.baseVal.height;
                if (!(width > 0 && height > 0)) throw new Error('Empty diagram');
                view.style.width = width + 'px';
                view.style.height = height + 'px';
                parent.postMessage({height}, '*');
                center(true);
            },
            command(name) {
                if (!width) return;
                if (name === 'fit' || name === 'reset') center(name === 'fit');
                if (name === 'in' || name === 'out') magnify(name === 'in' ? 1.25 : 0.8);
            }
        };
    }

    /** Rasterize the untransformed SVG inside the sandbox. Only a PNG leaves the frame. */
    async function diagramPng(view, font) {
        const {width, height} = view.viewBox.baseVal;
        // Bound both the longest side and total memory for very tall diagrams.
        const scale = Math.min(2, 8192 / Math.max(width, height), Math.sqrt(16000000 / (width * height)));
        const canvas = document.createElement('canvas');
        canvas.width = Math.ceil(width * scale);
        canvas.height = Math.ceil(height * scale);
        const copy = view.cloneNode(true);
        copy.style.width = canvas.width + 'px';
        copy.style.height = canvas.height + 'px';
        copy.setAttribute('width', canvas.width);
        copy.setAttribute('height', canvas.height);

        // An SVG loaded as an image cannot inherit the frame's installed font.
        const fontUrl = await new Promise((resolve, reject) => {
            const reader = new FileReader();
            reader.onload = () => resolve(reader.result);
            reader.onerror = reject;
            reader.readAsDataURL(new Blob([font], {type:'font/woff2'}));
        });
        const style = document.createElementNS('http://www.w3.org/2000/svg', 'style');
        style.textContent = '@font-face{font-family:Vazirmatn;src:url(' + fontUrl +
            ') format("woff2");font-weight:100 900}text,tspan{font-family:Vazirmatn!important}';
        copy.append(style);
        const image = new Image();
        image.src = 'data:image/svg+xml;charset=utf-8,' + encodeURIComponent(new XMLSerializer().serializeToString(copy));
        await image.decode();
        const ctx = canvas.getContext('2d');
        ctx.fillStyle = document.body.style.backgroundColor;
        ctx.fillRect(0, 0, canvas.width, canvas.height);
        ctx.drawImage(image, 0, 0, canvas.width, canvas.height);
        return new Promise((resolve, reject) => canvas.toBlob(blob => blob ? resolve(blob) : reject(), 'image/png'));
    }

    /** Runs only inside the opaque-origin diagram frame. Model text arrives as data. */
    function frameMain(createViewport, exportPng) {
        const root = document.getElementById('root');
        const viewport = createViewport(root);
        let fontBytes;
        window.addEventListener('message', async event => {
            if (event.source !== parent || !event.data) return;
            const {command} = event.data;
            if (command === 'png') {
                try {
                    const png = await exportPng(root.querySelector('svg'), fontBytes);
                    parent.postMessage({png}, '*');
                } catch {
                    parent.postMessage({exportError:true}, '*');
                }
                return;
            }
            if (command) return viewport.command(command);
            try {
                const {source, night, font} = event.data;
                document.body.style.backgroundColor = night ? '#162321' : '#ffffff';
                document.documentElement.style.colorScheme = night ? 'dark' : 'light';
                const face = new FontFace('Vazirmatn', font);
                document.fonts.add(await face.load());
                mermaid.initialize({startOnLoad:false, securityLevel:'strict', maxEdges:120,
                    maxTextSize:8000, suppressErrorRendering:true, htmlLabels:false,
                    theme:night ? 'dark' : 'default', fontFamily:'Vazirmatn, Tahoma',
                    flowchart:{htmlLabels:false}, themeVariables:{fontFamily:'Vazirmatn'}});
                const {svg} = await mermaid.render('diagram', source);
                fontBytes = font;
                root.innerHTML = svg;
                const view = root.querySelector('svg');
                view.style.maxWidth = 'none';
                // Custom node fills can be lighter than the dark theme's default text.
                // Pick the higher-contrast foreground from the actual SVG background.
                root.querySelectorAll('g.node').forEach(node => {
                    const shape = node.querySelector('rect,polygon,circle,ellipse,path');
                    if (!shape) return;
                    const rgb = getComputedStyle(shape).fill.match(/^rgb\((\d+),\s*(\d+),\s*(\d+)\)$/);
                    if (!rgb) return;
                    const [r, g, b] = rgb.slice(1).map(channel => {
                        const c = Number(channel) / 255;
                        return c <= .04045 ? c / 12.92 : ((c + .055) / 1.055) ** 2.4;
                    });
                    const ink = .2126 * r + .7152 * g + .0722 * b > .179 ? '#000' : '#fff';
                    node.querySelectorAll('text,tspan').forEach(t => t.style.setProperty('fill', ink, 'important'));
                });
                root.querySelectorAll('text,tspan').forEach(t => {
                    if (/[\u0600-\u06ff]/.test(t.textContent)) {
                        t.style.direction = 'rtl';
                        t.style.unicodeBidi = 'isolate';
                    }
                });
                viewport.mount(view);
            } catch {
                parent.postMessage({failed:true}, '*');
            }
        });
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
        const nonce = Array.from(crypto.getRandomValues(new Uint32Array(4))).join('');
        // Same-origin static file only. The frame CSP also forbids connect, workers and remote images.
        const url = location.origin + '/js/vendor/mermaid/mermaid.min.js';
        frame.srcdoc = '<!doctype html><html lang="fa"><meta charset="utf-8">' +
            '<meta http-equiv="Content-Security-Policy" content="default-src \'none\'; script-src \'nonce-' +
            nonce + '\'; style-src \'unsafe-inline\'; img-src data:; font-src data:; connect-src \'none\'; ' +
            'worker-src \'none\'; object-src \'none\'; base-uri \'none\'; form-action \'none\'">' +
            '<style>html,body{height:100%;margin:0;overflow:hidden}html{touch-action:none;cursor:grab;user-select:none}' +
            '#root{width:max-content;transform-origin:0 0;pointer-events:none}svg{display:block}text,tspan{font-family:Vazirmatn!important}</style>' +
            '<div id="root"></div><script nonce="' + nonce + '" src="' + url + '"></script>' +
            '<script nonce="' + nonce + '">(' + frameMain.toString() + ')(' +
            diagramViewport.toString() + ',' + diagramPng.toString() + ')</script></html>';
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
        const receive = event => {
            if (event.source !== frame.contentWindow || !event.data) return;
            const {height, failed, zoom, png, exportError} = event.data;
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
    function widget(bubble, block, raw) {
        const labels = {chart:['bar-chart','نمودار'], table:['table','جدول'], mermaid:['diagram-3','دیاگرام']};
        const [icon, label] = labels[block.type];
        const card = element('section','rich-card');
        card.dir = 'rtl';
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
        for (const block of blocks) {
            if (!['chart','table','mermaid'].includes(block.type) || block.start < state.offset ||
                    block.end > raw.length || block.end <= block.start || !block.data) continue;
            renderProse(state.tail, raw.slice(state.offset, block.start), false);
            widget(bubble, block, raw.slice(block.start, block.end));
            state.offset = block.end;
            state.tail = element('div');
            bubble.append(state.tail);
        }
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

    /** Older messages and malformed metadata always retain their text representation. */
    function restore(bubble) {
        let blocks = [];
        try { blocks = JSON.parse(bubble.dataset.blocks || '[]'); } catch { /* Markdown fallback */ }
        render(bubble, bubble.textContent || '', Array.isArray(blocks) ? blocks : [], false);
    }
    window.RichReply = {render, restore};
})();

