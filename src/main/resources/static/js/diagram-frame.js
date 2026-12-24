/**
 * Code of diagram-frame.html, the sandboxed Mermaid frame opened by rich-reply.js.
 * It is a separate file because the content security policy blocks inline code.
 */
(function () {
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
    async function diagramPng(view, font, backgroundOverride) {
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
        ctx.fillStyle = backgroundOverride || document.body.style.backgroundColor || '#ffffff';
        ctx.fillRect(0, 0, canvas.width, canvas.height);
        ctx.drawImage(image, 0, 0, canvas.width, canvas.height);
        return new Promise((resolve, reject) => canvas.toBlob(blob => blob ? resolve(blob) : reject(), 'image/png'));
    }

    /** Runs only inside the opaque-origin diagram frame. Model text arrives as data. */
    function frameMain(createViewport, exportPng) {
        const root = document.getElementById('root');
        const viewport = createViewport(root);
        let fontBytes;
        let lastSource;
        let isNight = false;
        window.addEventListener('message', async event => {
            if (event.source !== parent || !event.data) return;
            const {command, captureId} = event.data;
            if (command === 'png') {
                try {
                    const png = await exportPng(root.querySelector('svg'), fontBytes);
                    parent.postMessage({png}, '*');
                } catch {
                    parent.postMessage({exportError:true}, '*');
                }
                return;
            }
            if (command === 'png-light') {
                try {
                    let targetSvg = root.querySelector('svg');
                    let tempHolder = null;
                    if (isNight && lastSource) {
                        mermaid.initialize({startOnLoad:false, securityLevel:'strict', maxEdges:120,
                            maxTextSize:8000, suppressErrorRendering:true, htmlLabels:false,
                            theme:'default', fontFamily:'Vazirmatn, Tahoma',
                            flowchart:{htmlLabels:false}, themeVariables:{fontFamily:'Vazirmatn'}});
                        const {svg} = await mermaid.render('diagram-pdf-light', lastSource);
                        tempHolder = document.createElement('div');
                        tempHolder.style.position = 'fixed';
                        tempHolder.style.left = '-99999px';
                        tempHolder.innerHTML = svg;
                        document.body.append(tempHolder);
                        targetSvg = tempHolder.querySelector('svg');
                    }
                    const png = await exportPng(targetSvg, fontBytes, '#ffffff');
                    if (tempHolder) tempHolder.remove();
                    parent.postMessage({pngLight: png, captureId}, '*');
                } catch {
                    parent.postMessage({exportLightError: true, captureId}, '*');
                }
                return;
            }
            if (command) return viewport.command(command);
            try {
                const {source, night, font} = event.data;
                lastSource = source;
                isNight = Boolean(night);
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

    frameMain(diagramViewport, diagramPng);
})();
