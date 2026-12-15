/* Тумблер сезонных тем в «Внешнем виде».
 *
 * Украшения (паук, снег, шапка, сани) и сезонные ряды включает index.html:
 * window.SEASONS / isSeasonActive и класс season-* на <html>. Ряды главной и
 * каталога рисуются, только если isSeasonActive вернул true (home.js, catalog.js).
 * Скрипт ставится до скриптов страницы. По умолчанию темы включены — как у автора.
 * «0» в localStorage torrstreamSeasonalThemes гасит их до следующего включения.
 */
(function () {
    if (window.__torrstreamSeasonGate) return;
    window.__torrstreamSeasonGate = true;

    var KEY = 'torrstreamSeasonalThemes';
    var real = (typeof window.isSeasonActive === 'function') ? window.isSeasonActive : null;

    function enabled() {
        try { return localStorage.getItem(KEY) !== '0'; } catch (e) { return true; }
    }

    function calendar(name) {
        var seasons = window.SEASONS || {
            halloween: { from: [10, 24], to: [11, 1] },
            winter: { from: [12, 1], to: [1, 31] },
            newyear: { from: [12, 11], to: [1, 17] }
        };
        var s = seasons[name];
        if (!s || !s.from || !s.to) return false;
        var d = new Date();
        var md = (d.getMonth() + 1) * 100 + d.getDate();
        var from = s.from[0] * 100 + s.from[1];
        var to = s.to[0] * 100 + s.to[1];
        return from <= to ? (md >= from && md <= to) : (md >= from || md <= to);
    }

    function gate(name) {
        if (!enabled()) return false;
        try { return real ? !!real(name) : calendar(name); }
        catch (e) { return calendar(name); }
    }

    try {
        Object.defineProperty(window, 'isSeasonActive', {
            configurable: true,
            enumerable: true,
            get: function () { return gate; },
            set: function (fn) {
                if (typeof fn === 'function' && fn !== gate) real = fn;
            }
        });
    } catch (e) {
        window.isSeasonActive = gate;
    }

    function ensureStyle() {
        if (document.getElementById('torrstream-season-style')) return;
        var style = document.createElement('style');
        style.id = 'torrstream-season-style';
        style.textContent =
            'html.torrstream-season-off [data-home-key="halloween"],' +
            'html.torrstream-season-off [data-home-key="newyear"],' +
            'html.torrstream-season-off [data-home-key="christmas"],' +
            'html.torrstream-season-off [data-home-key="holiday_classics"],' +
            'html.torrstream-season-off [data-catalog-key="halloween"],' +
            'html.torrstream-season-off [data-catalog-key="newyear"],' +
            'html.torrstream-season-off [data-catalog-key="christmas"],' +
            'html.torrstream-season-off [data-catalog-key="holiday_classics"]{display:none!important;}';
        (document.head || document.documentElement).appendChild(style);
    }

    function stripClasses() {
        var html = document.documentElement;
        if (!html) return;
        var cls = html.className || '';
        cls = cls.replace(/(?:^|\s)torrstream-season-off(?=\s|$)/g, ' ');
        if (!enabled()) {
            cls = cls.replace(/(?:^|\s)season-(?:halloween|winter|newyear)(?=\s|$)/g, ' ');
            cls = cls.replace(/\s+/g, ' ').replace(/^\s|\s$/g, '');
            if (cls) cls += ' ';
            cls += 'torrstream-season-off';
        } else {
            cls = cls.replace(/\s+/g, ' ').replace(/^\s|\s$/g, '');
        }
        if (html.className !== cls) html.className = cls;
    }

    function armClassObserver() {
        var html = document.documentElement;
        if (!html || html.getAttribute('data-torrstream-season') === '1') return;
        html.setAttribute('data-torrstream-season', '1');
        ensureStyle();
        stripClasses();
        try {
            new MutationObserver(function () {
                if (!enabled()) stripClasses();
            }).observe(html, { attributes: true, attributeFilter: ['class'] });
        } catch (e) { }
    }

    if (document.documentElement) armClassObserver();
    else document.addEventListener('DOMContentLoaded', armClassObserver);

    function setEnabled(on, reload) {
        var was = enabled();
        try { localStorage.setItem(KEY, on ? '1' : '0'); } catch (e) { }
        var input = document.getElementById('ui-seasonal-themes');
        if (input) input.checked = !!on;
        stripClasses();
        if (reload && was !== !!on) {
            setTimeout(function () { location.reload(); }, 80);
        }
    }

    function ensureToggle() {
        if (document.getElementById('ui-seasonal-themes-group')) return;
        var content = document.querySelector('#ui-customizer-panel .ui-customizer-content');
        if (!content) return;

        var labels = window.__torrstreamSeasonalThemeStrings || {};
        var group = document.createElement('div');
        group.className = 'ui-customizer-group';
        group.id = 'ui-seasonal-themes-group';

        var heading = document.createElement('h3');
        heading.textContent = labels.title || 'Seasonal themes';

        var hint = document.createElement('div');
        hint.className = 'ui-customizer-hint';
        hint.textContent = labels.description ||
            'Seasonal decorations and collections for Halloween, winter and New Year turn on automatically on their dates.';

        var label = document.createElement('label');
        label.className = 'ui-checkbox';

        var input = document.createElement('input');
        input.type = 'checkbox';
        input.id = 'ui-seasonal-themes';
        input.checked = enabled();

        var caption = document.createElement('span');
        caption.textContent = labels.enable || 'Enable seasonal themes';

        label.appendChild(input);
        label.appendChild(caption);
        group.appendChild(heading);
        group.appendChild(hint);
        group.appendChild(label);
        content.appendChild(group);

        input.addEventListener('change', function () { setEnabled(this.checked, true); });
        var reset = document.getElementById('ui-reset-defaults');
        if (reset && reset.getAttribute('data-torrstream-season') !== '1') {
            reset.setAttribute('data-torrstream-season', '1');
            reset.addEventListener('click', function () { setEnabled(true, true); });
        }
    }

    function watchPanel() {
        ensureToggle();
        if (!document.documentElement || document.documentElement.getAttribute('data-torrstream-season-ui') === '1') return;
        document.documentElement.setAttribute('data-torrstream-season-ui', '1');
        try {
            new MutationObserver(function (records) {
                for (var i = 0; i < records.length; i++) {
                    var nodes = records[i].addedNodes;
                    for (var j = 0; j < nodes.length; j++) {
                        var n = nodes[j];
                        if (!n || n.nodeType !== 1) continue;
                        if (n.id === 'ui-customizer-overlay' || n.id === 'ui-customizer-panel' ||
                            (n.querySelector && n.querySelector('#ui-customizer-panel'))) {
                            ensureToggle();
                            return;
                        }
                    }
                }
            }).observe(document.documentElement, { childList: true, subtree: true });
        } catch (e) { }
    }

    if (document.body) watchPanel();
    else document.addEventListener('DOMContentLoaded', watchPanel);
})();
