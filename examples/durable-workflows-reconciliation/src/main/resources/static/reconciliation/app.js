// Refreshes the imports table every few seconds, so a status change (a completed import, one waiting for approval)
// shows without reloading the page. The server renders the table; this only swaps it in.
(function () {
    const REFRESH_MILLIS = 3000;

    async function refreshImports() {
        const table = document.getElementById('imports');
        // Do not replace the table while someone is typing into one of its forms
        if (!table || document.hidden || table.contains(document.activeElement)) return;
        try {
            const response = await fetch('/reconciliation/imports', {headers: {'Accept': 'text/html'}});
            if (response.ok) table.outerHTML = await response.text();
        } catch (e) {
            // The application may be restarting; try again on the next tick
        }
    }

    setInterval(refreshImports, REFRESH_MILLIS);
})();
