// Run with node --test src/test/js/disclosure.test.cjs. No browser or npm dependencies.
const test = require('node:test');
const assert = require('node:assert/strict');

// Stub only theme initialization. The Markdown renderer itself is a pure function.
global.window = {};
global.document = {
    documentElement: {setAttribute() {}},
    addEventListener() {},
    querySelectorAll() { return []; }
};
require('../../main/resources/static/js/app.js');
const render = window.PcbUI.renderMarkdown;

test('Persian disclosure labels and Markdown body survive escaped delimiters', () => {
    const raw = '<details>\n\n<summary>اطلاعات بیشتر درباره داده‌ها</summary>\n\n**جمعیت جهانی**\n\n</details>';
    for (const source of [raw, raw.replaceAll('<', '\\<')]) {
        const html = render(source, false);
        assert.match(html, /<summary dir="rtl">اطلاعات بیشتر درباره داده‌ها<\/summary>/);
        assert.match(html, /<strong>جمعیت جهانی<\/strong>/);
        assert.doesNotMatch(html, /&lt;/);
    }
});

test('partial streamed tags are hidden and the disclosure is balanced at each boundary', () => {
    const text = '<details><summary>More</summary>Some text</details>';
    for (let i = 1; i <= text.length; i++) {
        const html = render(text.slice(0, i), true);
        assert.doesNotMatch(html, /&lt;/);
        assert.equal(html.split('<details').length, html.split('</details>').length);
    }
});

test('literal examples stay code and user HTML is never executable', () => {
    const raw = '<details open><summary><img src=x onerror=alert(1)></summary><script>alert(1)</script></details>';
    assert.doesNotMatch(render(raw, false), /<img|<script/);
    assert.doesNotMatch(render('<details ontoggle="alert(1)">x</details>', false), /<details/);
    assert.doesNotMatch(render('```html\n' + raw + '\n```', false), /<details/);
    assert.match(render('`<details>`', false), /<code class="inline-code">&lt;details&gt;<\/code>/);
});
