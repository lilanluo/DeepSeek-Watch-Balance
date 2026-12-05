(function () {
    if (window.__dsw) return;
    window.__dsw = 1;

    var sent = false;
    try {
        var info = 'inject: ' + location.href.slice(0, 70);
        // 从微信跳回来的回调页，把 localStorage 的键名打出来，方便判断登录数据存哪了
        if (location.href.indexOf('code=') > 0) {
            var ks = [];
            try {
                for (var ki = 0; ki < window.localStorage.length && ki < 12; ki++) {
                    ks.push(window.localStorage.key(ki));
                }
            } catch (e) {}
            info += ' keys=' + ks.join(',');
        }
        DSBridge.log(info);
    } catch (e) {}

    // 手表屏 372 物理像素 / density 2 = 186 CSS 像素宽。
    // 登录页要桌面布局才会出二维码，所以按 1024css 宽排版，再整体缩小。
    function fixViewport() {
        try {
            var head = document.head || document.documentElement;
            if (!head) return;
            var metas = document.querySelectorAll('meta[name="viewport"]');
            for (var i = 0; i < metas.length; i++) {
                if (metas[i].parentNode) metas[i].parentNode.removeChild(metas[i]);
            }
            var m = document.createElement('meta');
            m.name = 'viewport';
            m.content = 'width=1024, minimum-scale=0.1, maximum-scale=3, user-scalable=yes';
            head.insertBefore(m, head.firstChild);
        } catch (e) {}
    }

    fixViewport();
    setTimeout(fixViewport, 400);
    setTimeout(fixViewport, 1500);

    // ---------------------------------------------------------------- token
    function post(t) {
        if (!t || sent) return;
        t = String(t).trim();
        // 平台 token 不一定是 JWT，别只认 eyJ 开头
        if (!/^[A-Za-z0-9_\-\.=+\/:]{20,4000}$/.test(t)) return;
        sent = true;
        try { DSBridge.log('token post len=' + t.length); } catch (e) {}
        try { DSBridge.token(t); } catch (e) { sent = false; }
    }

    function pickAuth(h) {
        if (!h) return null;
        try {
            if (h.get) return h.get('authorization') || h.get('Authorization');
            for (var k in h) {
                if (String(k).toLowerCase() === 'authorization') return h[k];
            }
        } catch (e) {}
        return null;
    }

    function grab(v) {
        if (!v) return;
        var m = /Bearer\s+(\S+)/i.exec(v);
        if (m) post(m[1]);
    }

    if (window.fetch) {
        var of = window.fetch;
        window.fetch = function (a, b) {
            try {
                grab(pickAuth(b && b.headers));
                grab(pickAuth(a && a.headers));
            } catch (e) {}
            return of.apply(this, arguments);
        };
    }

    try {
        var sx = XMLHttpRequest.prototype.setRequestHeader;
        XMLHttpRequest.prototype.setRequestHeader = function (k, v) {
            try {
                if (String(k).toLowerCase() === 'authorization') grab(v);
            } catch (e) {}
            return sx.apply(this, arguments);
        };
    } catch (e) {}

    var JWT = /eyJ[A-Za-z0-9_\-]+\.[A-Za-z0-9_\-]+\.[A-Za-z0-9_\-]+/;

    function deep(o, d) {
        if (!o || d > 4) return null;
        if (typeof o === 'string') {
            var m = JWT.exec(o);
            return m ? m[0] : null;
        }
        if (typeof o !== 'object') return null;
        for (var k in o) {
            try {
                if ((k === 'token' || k === 'access_token' || k === 'accessToken') &&
                    typeof o[k] === 'string' &&
                    /^[A-Za-z0-9_\-\.=+\/:]{20,4000}$/.test(o[k])) return o[k];
                var r = deep(o[k], d + 1);
                if (r) return r;
            } catch (e) {}
        }
        return null;
    }

    function scan() {
        var stores = [];
        try { stores.push(window.localStorage); } catch (e) {}
        try { stores.push(window.sessionStorage); } catch (e) {}
        for (var s = 0; s < stores.length; s++) {
            var st = stores[s];
            if (!st) continue;
            try {
                for (var i = 0; i < st.length; i++) {
                    var kn = st.key(i);
                    var v = st.getItem(kn);
                    if (!v || v.length > 6000) continue;
                    // 真正兜底的路径：键名像 token 就直接收，格式由原生侧再校验
                    if (/token|auth|credential/i.test(kn) &&
                        /^[A-Za-z0-9_\-\.=+\/:]{20,4000}$/.test(v)) {
                        try { DSBridge.log('token from key=' + kn + ' len=' + v.length); } catch (e) {}
                        return v;
                    }
                    if (v.indexOf('eyJ') >= 0) {
                        var m = JWT.exec(v);
                        if (m) return m[0];
                    }
                    if (v.charAt(0) === '{') {
                        try {
                            var r = deep(JSON.parse(v), 0);
                            if (r) return r;
                        } catch (e) {}
                    }
                }
            } catch (e) {}
        }
        return null;
    }

    // ------------------------------------------------------------------ QR
    function isSquare(w, h) {
        return w >= 90 && h >= 90 && Math.abs(w - h) <= Math.max(8, w * 0.12);
    }

    function collect(doc, out) {
        if (!doc) return;
        var i, el;

        var cs = doc.getElementsByTagName('canvas');
        for (i = 0; i < cs.length; i++) {
            el = cs[i];
            if (!isSquare(el.width, el.height)) continue;
            var d = '';
            try { d = el.toDataURL('image/png'); } catch (e) {}
            if (d && d.length > 800) out.push({ size: el.width, src: d });
        }

        var imgs = doc.getElementsByTagName('img');
        for (i = 0; i < imgs.length; i++) {
            el = imgs[i];
            var w = el.naturalWidth || el.width;
            var h = el.naturalHeight || el.height;
            if (!isSquare(w, h)) continue;
            var s = el.currentSrc || el.src || '';
            if (!s) continue;
            // 失效后会换成 qrcode_expired.jpg，那不是能扫的码
            if (s.indexOf('expired') >= 0) continue;
            // 只认内联图或看着像二维码的地址，别把头像、logo 抓出来
            if (s.indexOf('data:image') !== 0 && !/qr|code|scan/i.test(s)) continue;
            out.push({ size: w, src: s });
        }

        var svgs = doc.getElementsByTagName('svg');
        for (i = 0; i < svgs.length; i++) {
            el = svgs[i];
            var sw = 0, sh = 0;
            try {
                var r = el.getBoundingClientRect();
                sw = r.width;
                sh = r.height;
            } catch (e) {}
            if (!sw || !sh) {
                try {
                    sw = el.width.baseVal.value;
                    sh = el.height.baseVal.value;
                } catch (e) {}
            }
            if (!isSquare(sw, sh)) continue;
            try {
                var xml = new XMLSerializer().serializeToString(el);
                var b64 = btoa(unescape(encodeURIComponent(xml)));
                out.push({ size: sw, src: 'data:image/svg+xml;base64,' + b64 });
            } catch (e) {}
        }

        // 少数实现把二维码当 CSS 背景图，只查名字像二维码的节点，避免全量遍历
        try {
            var named = doc.querySelectorAll('[class*="qr"],[id*="qr"],[class*="code"],[id*="code"],[class*="scan"],[id*="scan"]');
            for (i = 0; i < named.length; i++) {
                el = named[i];
                var rr = el.getBoundingClientRect();
                if (!isSquare(rr.width, rr.height)) continue;
                var bi = '';
                try { bi = window.getComputedStyle(el).backgroundImage || ''; } catch (e) {}
                var mm = /url\(["']?(.*?)["']?\)/.exec(bi);
                if (mm && mm[1]) {
                    out.push({ size: rr.width, src: mm[1] });
                }
            }
        } catch (e) {}

        // 二维码有时放在同源 iframe 里
        try {
            var fs = doc.getElementsByTagName('iframe');
            for (i = 0; i < fs.length; i++) {
                var cd = null;
                try { cd = fs[i].contentDocument; } catch (e) {}
                if (cd) collect(cd, out);
            }
        } catch (e) {}
    }

    function expiredQr() {
        var imgs = document.getElementsByTagName('img');
        for (var i = 0; i < imgs.length; i++) {
            var s = imgs[i].currentSrc || imgs[i].src || '';
            if (s.indexOf('expired') >= 0) return true;
        }
        return false;
    }

    function clickRefreshQr() {
        var els = document.querySelectorAll('.js_refresh_qrcode,.js_refresh_qrcode_mask');
        for (var i = 0; i < els.length; i++) {
            try { els[i].click(); return true; } catch (e) {}
        }
        return false;
    }

    function findQr() {
        var out = [];
        try { collect(document, out); } catch (e) {}
        var best = null;
        for (var i = 0; i < out.length; i++) {
            if (!best || out[i].size > best.size) best = out[i];
        }
        return best ? best.src : '';
    }

    // 电脑版默认可能是密码登录，切到扫码页签
    function clickScanTab() {
        var tags = document.querySelectorAll('div,span,a,button,li,p');
        for (var i = 0; i < tags.length; i++) {
            var t = (tags[i].textContent || '').replace(/\s+/g, '');
            if (t === '微信扫码登录' || t === '扫码登录' || t === '微信登录' || t === '扫码') {
                try { tags[i].click(); return true; } catch (e) {}
            }
        }
        return false;
    }

    // 排查用：把页面里可能承载二维码的节点情况打到 logcat（dswatch:V）
    function dumpDom() {
        var lines = [];
        try { lines.push('url=' + location.href.slice(0, 80)); } catch (e) {}
        var i, el;
        var cs = document.getElementsByTagName('canvas');
        lines.push('canvas=' + cs.length);
        for (i = 0; i < cs.length && i < 4; i++) {
            lines.push('  c' + i + ' ' + cs[i].width + 'x' + cs[i].height);
        }
        var imgs = document.getElementsByTagName('img');
        lines.push('img=' + imgs.length);
        for (i = 0; i < imgs.length && i < 8; i++) {
            var s = imgs[i].currentSrc || imgs[i].src || '';
            lines.push('  i' + i + ' ' + (imgs[i].naturalWidth || 0) + 'x' + (imgs[i].naturalHeight || 0)
                + ' ' + s.slice(0, 70));
        }
        var svgs = document.getElementsByTagName('svg');
        lines.push('svg=' + svgs.length);
        for (i = 0; i < svgs.length && i < 4; i++) {
            var r = svgs[i].getBoundingClientRect();
            lines.push('  s' + i + ' ' + Math.round(r.width) + 'x' + Math.round(r.height));
        }
        var fs = document.getElementsByTagName('iframe');
        lines.push('iframe=' + fs.length);
        for (i = 0; i < fs.length && i < 3; i++) {
            lines.push('  f' + i + ' ' + (fs[i].src || '').slice(0, 60));
        }
        try { DSBridge.log(lines.join(' | ')); } catch (e) {}
    }

    // 平台的二维码是嵌在 open.weixin.qq.com 的跨域 iframe 里的，DOM 读不到。
    // 直接把当前 WebView 导航到那个 iframe 地址，二维码就变成同源页面，
    // 扫完微信会按 redirect_uri 跳回平台，登录流程照常走。
    function weixinFrame() {
        var fs = document.getElementsByTagName('iframe');
        for (var i = 0; i < fs.length; i++) {
            var s = fs[i].src || '';
            if (s.indexOf('open.weixin.qq.com/connect/qrconnect') >= 0) return s;
        }
        return '';
    }

    var lastQr = '';
    var qrTries = 0;
    var navigated = false;
    var startedAt = Date.now();

    function goWeixin() {
        if (navigated) return false;
        // 给平台页 300ms 收尾（落 cookie、写 state），别刚 onPageFinished 就跳走
        if (Date.now() - startedAt < 300) return false;
        var u = weixinFrame();
        if (!u) return false;
        navigated = true;
        try { DSBridge.log('goto weixin: ' + u.slice(0, 70)); } catch (e) {}
        try { location.href = u; } catch (e) { navigated = false; return false; }
        return true;
    }

    // iframe 一出现就跳，别干等下一个轮询
    setTimeout(function () { if (!lastQr) goWeixin(); }, 300);

    // 平台页是 React 渲染的，iframe 什么时候插进来不确定，盯着 DOM 变更第一时间跳
    try {
        if (window.MutationObserver) {
            var mo = new MutationObserver(function () {
                if (!lastQr) goWeixin();
            });
            mo.observe(document.documentElement, { childList: true, subtree: true });
            setTimeout(function () { try { mo.disconnect(); } catch (e) {} }, 15000);
        }
    } catch (e) {}

    function pushQr() {
        var q = findQr();
        if (q && q !== lastQr) {
            lastQr = q;
            try { DSBridge.log('qr ok len=' + q.length); } catch (e) {}
            try { DSBridge.qr(q); } catch (e) {}
            return true;
        }
        return false;
    }

    // 页面加载完先立刻看一眼，别等第一个轮询间隔
    pushQr();

    // 二维码会过期并自动刷新，这里每 1.5 秒比对一次，变了就重新推给原生
    var qrTimer = setInterval(function () {
        qrTries++;
        if (qrTries === 4 && !lastQr) dumpDom();
        if (qrTries <= 6 && qrTries % 2 === 0) clickScanTab();

        if (pushQr()) return;
        // 二维码过期了页面会显示 expired 占位图，点它自己的刷新按钮换一张
        if (expiredQr() && qrTries % 4 === 0) clickRefreshQr();
        if (goWeixin()) return;
        // 16 秒还没抓到就提示超时
        if (qrTries === 11 && !lastQr) {
            try { DSBridge.fallback(); } catch (e) {}
        }
        if (qrTries > 400) clearInterval(qrTimer);
    }, 1500);

    // 扫码可能很慢，轮询给到 2 分钟；全量扫 localStorage 比较费，
    // 前 10 秒每秒扫，之后每 3 秒扫一次
    var tries = 0;
    var timer = setInterval(function () {
        tries++;
        if (tries <= 10 || tries % 3 === 0) {
            var t = scan();
            if (t) { post(t); clearInterval(timer); return; }
        }
        if (tries > 120) clearInterval(timer);
    }, 1000);
})();
