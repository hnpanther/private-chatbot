/** Applies the saved theme before the first paint. Loaded synchronously in the page head. */
(function () {
    try {
        var saved = localStorage.getItem('pcb-theme');
        var dark = saved ? saved === 'dark'
            : (window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches);
        var mode = dark ? 'dark' : 'light';
        document.documentElement.setAttribute('data-theme', mode);
        document.documentElement.setAttribute('data-bs-theme', mode);
    } catch (e) {}
})();
