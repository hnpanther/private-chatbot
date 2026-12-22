// Exercise the self-contained sandbox viewport with synthetic pointer events and no browser dependencies.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');

const script = fs.readFileSync(require.resolve('../../main/resources/static/js/diagram-frame.js'), 'utf8');
const start = script.indexOf('function diagramViewport(');
const end = script.indexOf('async function diagramPng(', start);

function viewport() {
    const root = {style:{}};
    const handlers = {};
    const listen = (name, fn) => { handlers[name] = fn; };
    const area = {style:{}, addEventListener:listen, setPointerCapture(id) { this.captured = id; }};
    const context = {
        window:{addEventListener:listen}, document:{documentElement:area},
        innerWidth:816, innerHeight:416, parent:{postMessage() {}}
    };
    const viewer = vm.runInNewContext(script.slice(start, end) + '\ndiagramViewport', context)(root);
    viewer.mount({style:{}, viewBox:{baseVal:{width:1600, height:800}}});
    const position = () => root.style.transform.match(/-?[\d.]+/g).map(Number);
    return {viewer, handlers, area, position, context};
}

test('zoom keeps the cursor over the same point and fit restores the entire drawing', () => {
    const {viewer, handlers, position, context} = viewport();
    assert.deepEqual(position(), [8, 8, 0.5]);
    handlers.wheel({deltaY:-1, clientX:208, clientY:108, preventDefault() {}});
    const [x, y, zoom] = position();
    assert.ok(zoom > 0.5);
    assert.equal((208 - x) / zoom, 400);
    assert.equal((108 - y) / zoom, 200);
    viewer.command('reset');
    assert.deepEqual(position(), [-392, -192, 1]);
    viewer.command('fit');
    assert.deepEqual(position(), [8, 8, 0.5]);
    context.innerWidth = 416;
    handlers.resize();
    assert.deepEqual(position(), [8, 108, 0.25]);
});

test('drag follows only the captured pointer and stops on release', () => {
    const {handlers, area, position, viewer} = viewport();
    viewer.command('reset');
    handlers.pointerdown({button:0, isPrimary:true, pointerId:3, clientX:100, clientY:100});
    assert.equal(area.captured, 3);
    handlers.pointermove({pointerId:4, clientX:50, clientY:25});
    assert.deepEqual(position(), [-392, -192, 1]);
    handlers.pointermove({pointerId:3, clientX:50, clientY:25});
    assert.deepEqual(position(), [-442, -267, 1]);
    handlers.lostpointercapture();
    handlers.pointermove({pointerId:3, clientX:300, clientY:300});
    assert.deepEqual(position(), [-442, -267, 1]);
    handlers.dblclick();
    assert.deepEqual(position(), [8, 8, 0.5]);
});
