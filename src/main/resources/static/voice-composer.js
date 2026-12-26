/* DeenWallet Transfer - WhatsApp-style message box and voice notes (used by the customer app and the admin app for support tickets). */
(function () {
    'use strict';
    var MAX_MS = 180000;           // a voice note can be 3 minutes at most
    var MAX_PHOTOS = 3;
    var EMO = [
        ['Smileys', '😀 😃 😄 😁 😆 😅 😂 🤣 😊 😇 🙂 🙃 😉 😌 😍 🥰 😘 😗 😙 😚 😋 😛 😜 🤪 😝 🤑 🤗 🤭 🤫 🤔 🤐 😐 😑 😶 😏 😒 🙄 😬 😮‍💨 🤥 😔 😪 🤤 😴 😷 🤒 🤕 🤢 🤮 🥵 🥶 😵 🤯 🤠 🥳 😎 🤓 🧐 😕 😟 🙁 😮 😯 😲 😳 🥺 😦 😧 😨 😰 😥 😢 😭 😱 😖 😣 😞 😓 😩 😫 🥱 😤 😡 😠 🤬 😈 👿 💀 💩 🤡 👻 👽 🤖'.split(' ')],
        ['People', '👋 🤚 🖐️ ✋ 🖖 👌 🤌 🤏 ✌️ 🤞 🤟 🤘 🤙 👈 👉 👆 👇 ☝️ 👍 👎 ✊ 👊 🤛 🤜 👏 🙌 👐 🤲 🤝 🙏 ✍️ 💅 💪 🦾 👀 👁️ 👅 👄 🧠 👶 🧒 👦 👧 🧑 👨 👩 🧔 👴 👵 🙍 🙎 🙅 🙆 💁 🙋 🙇 🤦 🤷 👮 💂 👷 🤴 👸 🤵 👰 🤰 🤱 🎅 🤶 🏃 🚶 💃 🕺'.split(' ')],
        ['Animals', '🐶 🐱 🐭 🐹 🐰 🦊 🐻 🐼 🐨 🐯 🦁 🐮 🐷 🐸 🐵 🙈 🙉 🙊 🐔 🐧 🐦 🐤 🦆 🦅 🦉 🦇 🐺 🐗 🐴 🦄 🐝 🐛 🦋 🐌 🐞 🐜 🐢 🐍 🦎 🐙 🦑 🦀 🐠 🐟 🐬 🐳 🐋 🦈 🐊 🐅 🐆 🦓 🐘 🦏 🐪 🐫 🦒 🐃 🐂 🐄 🐎 🐖 🐏 🐑 🐐 🌵 🎄 🌲 🌳 🌴 🌱 🌿 ☘️ 🍀 🍁 🍂 🍃 🌹 🌺 🌸 🌼 🌻 🌞 🌙 ⭐ 🌟 ⛅ 🌈 ☔ ❄️'.split(' ')],
        ['Food', '🍏 🍎 🍐 🍊 🍋 🍌 🍉 🍇 🍓 🍈 🍒 🍑 🥭 🍍 🥥 🥝 🍅 🥑 🍆 🥔 🥕 🌽 🌶️ 🥒 🥬 🧄 🧅 🍄 🥜 🍞 🥐 🥖 🧀 🥚 🍳 🥞 🥓 🍗 🍖 🌭 🍔 🍟 🍕 🥪 🌮 🌯 🥗 🍝 🍜 🍲 🍛 🍣 🍱 🥟 🍤 🍙 🍚 🍘 🍥 🍦 🍧 🍨 🍩 🍪 🎂 🍰 🧁 🍫 🍬 🍭 ☕ 🍵 🥤 🍺 🍷 🥂 🍾 🥛 💧'.split(' ')],
        ['Activities', '⚽ 🏀 🏈 ⚾ 🥎 🎾 🏐 🏉 🎱 🏓 🏸 🥅 🏒 🏏 ⛳ 🏹 🎣 🥊 🥋 ⛸️ 🎿 🏂 🏋️ 🤸 🏆 🥇 🥈 🥉 🏅 🎖️ 🎫 🎭 🎨 🎬 🎤 🎧 🎼 🎹 🥁 🎷 🎺 🎸 🎻 🎲 🎯 🎳 🎮 🎰 🧩 🎉 🎊 🎈 🎁 🎀'.split(' ')],
        ['Travel', '🚗 🚕 🚙 🚌 🚎 🏎️ 🚓 🚑 🚒 🚚 🚜 🏍️ 🛵 🚲 🛴 🚂 🚆 🚇 🚊 ✈️ 🛫 🛬 🚀 🛸 🚁 ⛵ 🚤 🛳️ ⚓ 🚧 ⛽ 🚦 🗺️ 🗽 🗼 🏰 🏯 🏟️ 🎡 🎢 ⛲ ⛺ 🏠 🏡 🏢 🏥 🏦 🏨 🏪 🏫 🏭 ⛪ 🕌 🕋 ⛩️ 🌍 🌎 🌏 🌋 🏔️ 🏖️ 🏝️ 🌅 🌄 🌃 🌆'.split(' ')],
        ['Objects', '⌚ 📱 💻 ⌨️ 🖥️ 🖨️ 🖱️ 💽 💾 📷 📸 📹 🎥 📞 ☎️ 📺 📻 🎙️ ⏰ ⏳ 🔋 🔌 💡 🔦 💰 💴 💵 💶 💷 💳 🧾 💎 ⚖️ 🔧 🔨 ⚙️ 🔒 🔓 🔑 🗝️ 🛡️ 📦 📫 📬 ✉️ 📧 📝 📁 📂 📅 📆 📈 📉 📊 📋 📌 📍 📎 ✂️ 📖 📚 🔍 🔎 🕯️ 🧹 🧺 🛒 🚪 🛏️ 🧴 💊 💉'.split(' ')],
        ['Symbols', '❤️ 🧡 💛 💚 💙 💜 🖤 🤍 🤎 💔 ❣️ 💕 💞 💓 💗 💖 💘 💝 ☮️ ✝️ ☪️ 🕉️ ☸️ ✡️ 🔯 ♈ ✅ ☑️ ✔️ ❌ ❎ ➕ ➖ ➗ ✖️ ♾️ ‼️ ⁉️ ❓ ❔ ❕ ❗ 〰️ ⚠️ 🚫 ⛔ 📵 🔞 ♻️ 🔰 ⭕ 💯 🔥 ✨ 💫 💥 💢 💦 💤 🆗 🆕 🆓 🆙 🔝 🔜 🔙 ▶️ ⏸️ ⏹️ ⏺️ ⏩ ⏪ 🔔 🔕 🏁 🚩'.split(' ')]
    ];
    var EMO_TABS = '😀 👍 🐶 🍔 ⚽ 🚗 💡 ❤️'.split(' ');
    var lastKb = 0, maxInner = window.innerHeight || 0;
    window.addEventListener('resize', function () {
        var h = window.innerHeight || 0; if (h > maxInner) maxInner = h;
        if (maxInner - h > 150) lastKb = maxInner - h;
    });
    var emoComposers = [];

    var ICON = {
        smile: '<svg viewBox="0 0 24 24"><circle cx="12" cy="12" r="9.2" fill="none" stroke="currentColor" stroke-width="1.9"/><circle cx="9" cy="10" r="1.2" fill="currentColor"/><circle cx="15" cy="10" r="1.2" fill="currentColor"/><path d="M7.8 14c1 1.8 2.5 2.7 4.2 2.7s3.2-.9 4.2-2.7" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round"/></svg>',
        kbd: '<svg viewBox="0 0 24 24"><rect x="2.5" y="6" width="19" height="12" rx="2.2" fill="none" stroke="currentColor" stroke-width="1.7"/><path d="M6 10h.01M9.5 10h.01M13 10h.01M16.5 10h.01M6 13.5h.01M18 13.5h.01M9 14.5h6" stroke="currentColor" stroke-width="1.9" stroke-linecap="round"/></svg>',
        clip: '<svg viewBox="0 0 24 24"><path d="M16.5 6.5v9a4.5 4.5 0 0 1-9 0V6a3 3 0 0 1 6 0v9a1.5 1.5 0 0 1-3 0V7.5" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"/></svg>',
        cam: '<svg viewBox="0 0 24 24"><path d="M4 8h3l1.5-2h7L17 8h3v11H4z" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linejoin="round"/><circle cx="12" cy="13.5" r="3.4" fill="none" stroke="currentColor" stroke-width="1.9"/></svg>',
        mic: '<svg viewBox="0 0 24 24"><rect x="9" y="3" width="6" height="11" rx="3" fill="currentColor"/><path d="M5.5 11.5a6.5 6.5 0 0 0 13 0M12 18v3" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"/></svg>',
        send: '<svg viewBox="0 0 24 24"><path d="M3.5 20.5 21 12 3.5 3.5l.1 6.6L14 12l-10.4 1.9z" fill="currentColor"/></svg>',
        trash: '<svg viewBox="0 0 24 24"><path d="M5 7h14M10 7V4.5h4V7M7 7l.8 12.5h8.4L17 7M10.2 10.5v6M13.8 10.5v6" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"/></svg>',
        play: '<svg viewBox="0 0 24 24"><path d="M8 5.2v13.6L19 12z" fill="currentColor"/></svg>',
        pause: '<svg viewBox="0 0 24 24"><path d="M7 5h3.6v14H7zM13.4 5H17v14h-3.6z" fill="currentColor"/></svg>'
    };
    var css = [
        '.dwc,.dwc-row,.dwc-pill,.dwc-pics{flex-shrink:0;}',
        '.dwc{position:relative;margin-top:12px;font-family:inherit;--dwc-pill:#202c33;--dwc-text:#e9edef;--dwc-hint:#8696a0;--dwc-fab:#1fa855;--dwc-pop:#233138;}',
        '.dwc.dwc-light{--dwc-pill:#eef2f4;--dwc-text:#12242b;--dwc-hint:#667781;--dwc-pop:#fff;}',
        '.dwc-pics{display:flex;flex-wrap:wrap;gap:8px;margin:0 0 8px;}',
        '.dwc-pics:empty{display:none;}',
        '.dwc-thumb{position:relative;width:56px;height:56px;border-radius:10px;overflow:hidden;border:1px solid rgba(127,127,127,.35);}',
        '.dwc-thumb img{width:100%;height:100%;object-fit:cover;display:block;}',
        '.dwc-thumb button{position:absolute;top:2px;right:2px;width:18px;height:18px;padding:0;border:0;border-radius:50%;background:rgba(0,0,0,.65);color:#fff;font-size:11px;line-height:18px;cursor:pointer;}',
        '.dwc-row{display:flex;align-items:flex-end;gap:8px;}',
        '.dwc-pill{flex:1;min-width:0;display:flex;align-items:flex-end;background:var(--dwc-pill);border-radius:26px;padding:4px 6px;min-height:46px;box-sizing:border-box;}',
        '.dwc-ic{flex:0 0 auto;width:38px;height:38px;margin:0;padding:0;border:0;border-radius:50%;background:transparent;color:var(--dwc-hint);display:flex;align-items:center;justify-content:center;cursor:pointer;}',
        '.dwc-ic svg{width:25px;height:25px;display:block;}',
        '.dwc-ic:disabled{opacity:.45;}',
        '.dwc .dwc-text{flex:1;min-width:0;display:block;width:auto;border:0 !important;outline:0;box-shadow:none !important;resize:none;background:transparent !important;color:var(--dwc-text);font:inherit;font-size:16px;line-height:22px;height:38px;min-height:38px !important;max-height:110px;padding:8px 4px !important;margin:0;box-sizing:border-box;overflow-y:auto;}',
        '.dwc-text::placeholder{color:var(--dwc-hint);}',
        '.dwc-fab{flex:0 0 auto;width:48px;height:48px;margin:0;padding:0;border:0;border-radius:50%;background:var(--dwc-fab);color:#0b1d14;display:flex;align-items:center;justify-content:center;cursor:pointer;box-shadow:0 2px 6px rgba(0,0,0,.25);}',
        '.dwc-fab svg{width:25px;height:25px;display:block;}',
        '.dwc-fab:disabled{opacity:.55;}',
        '.dwc-ep{display:none;margin-top:8px;background:var(--dwc-pill);border-radius:18px;overflow:hidden;flex-direction:column;}',
        '.dwc.emo .dwc-ep{display:flex;}',
        '.dwc-eg{position:relative;flex:1;min-height:0;overflow-y:auto;-webkit-overflow-scrolling:touch;display:grid;grid-template-columns:repeat(8,1fr);gap:2px;padding:6px;align-content:start;}',
        '.dwc-eg button{border:0;background:transparent;font-size:26px;line-height:1;padding:7px 0;border-radius:10px;cursor:pointer;}',
        '.dwc-eg button:active{background:rgba(127,127,127,.25);}',
        '.dwc-eh{grid-column:1/-1;font-size:12.5px;font-weight:700;color:var(--dwc-hint);padding:8px 4px 2px;}',
        '.dwc-et{flex:0 0 auto;display:flex;align-items:center;gap:2px;padding:4px 6px;border-top:1px solid rgba(127,127,127,.25);}',
        '.dwc-et button{flex:1;border:0;background:transparent;font-size:19px;line-height:1;padding:7px 0;border-radius:10px;opacity:.55;cursor:pointer;}',
        '.dwc-et button.on{opacity:1;background:rgba(127,127,127,.22);}',
        '.dwc-et .dwc-bs{flex:0 0 auto;width:46px;color:var(--dwc-text);opacity:.85;font-size:20px;}',
        '.dwc-rec{flex:1;min-width:0;display:none;align-items:center;gap:8px;padding:0 6px;color:var(--dwc-text);}',
        '.dwc.rec .dwc-rec{display:flex;}',
        '.dwc.rec .dwc-edit{display:none;}',
        '.dwc-dot{width:11px;height:11px;border-radius:50%;background:#ef4444;animation:dwcblink 1s infinite;flex:0 0 auto;}',
        '@keyframes dwcblink{50%{opacity:.25}}',
        '.dwc-time{font-variant-numeric:tabular-nums;font-size:16px;min-width:42px;}',
        '.dwc-hintrec{flex:1;min-width:0;color:var(--dwc-hint);font-size:13.5px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;}',




        '.dwv{display:flex;align-items:center;gap:10px;margin-top:8px;min-width:210px;max-width:100%;}',
        '.dwv-btn{flex:0 0 auto;width:38px;height:38px;border:0;border-radius:50%;padding:0;background:#1fa855;color:#fff;display:flex;align-items:center;justify-content:center;cursor:pointer;}',
        '.dwv-btn svg{width:22px;height:22px;display:block;}',
        '.dwv-mid{flex:1;min-width:0;}',
        '.dwv-track{position:relative;height:5px;border-radius:3px;background:rgba(127,127,127,.38);}',
        '.dwv-bar{position:absolute;left:0;top:0;bottom:0;width:0;border-radius:3px;background:#1fa855;}',
        '.dwv-knob{position:absolute;top:50%;width:13px;height:13px;margin:-6.5px 0 0 -6.5px;border-radius:50%;background:#1fa855;left:0;}',
        '.dwv-time{display:block;margin-top:6px;font-size:11.5px;opacity:.75;font-variant-numeric:tabular-nums;}',
        '.dwv-speed{flex:0 0 auto;min-width:38px;height:26px;border:0;border-radius:13px;background:rgba(127,127,127,.28);color:inherit;font:inherit;font-size:12px;font-weight:800;cursor:pointer;display:none;}',
        '.dwv.playing .dwv-speed{display:block;}'
    ].join('\n');
    if (!document.getElementById('dwc-css')) {
        var st = document.createElement('style'); st.id = 'dwc-css'; st.textContent = css; document.head.appendChild(st);
    }

    function mk(tag, cls, html) { var e = document.createElement(tag); if (cls) e.className = cls; if (html) e.innerHTML = html; return e; }
    function mmss(ms) { var s = Math.max(0, Math.round(ms / 1000)); return Math.floor(s / 60) + ':' + ('0' + (s % 60)).slice(-2); }
    function toDataUrl(blob) {
        return new Promise(function (resolve, reject) {
            var r = new FileReader(); r.onload = function () { resolve(String(r.result)); }; r.onerror = function () { reject(new Error('Could not read the recording.')); }; r.readAsDataURL(blob);
        });
    }
    // A recording comes from the server as a base64 text link. Playing a multi-hundred-kilobyte text link directly is unreliable on some phones,
    // so it is turned into a real audio file in memory first.
    function dwBlobUrl(url) {
        try {
            var m = /^data:([^;,]+)[^,]*;base64,(.*)$/.exec(url);
            if (!m) return url;
            var bin = atob(m[2]), n = bin.length, bytes = new Uint8Array(n);
            for (var i = 0; i < n; i++) bytes[i] = bin.charCodeAt(i);
            return URL.createObjectURL(new Blob([bytes], { type: m[1] }));
        } catch (e) { return url; }
    }
    function pickType() {
        if (!window.MediaRecorder || !MediaRecorder.isTypeSupported) return '';
        var list = ['audio/webm;codecs=opus', 'audio/ogg;codecs=opus', 'audio/webm', 'audio/mp4'];
        for (var i = 0; i < list.length; i++) if (MediaRecorder.isTypeSupported(list[i])) return list[i];
        return '';
    }

    /* ---------------------------------------------------------------- the box */
    function composer(host, opts) {
        opts = opts || {};
        var shrink = opts.shrink, pics = [], busy = false, rec = null, tick = null, emoOpen = false, egBuilt = false;
        var root = mk('div', 'dwc ' + (opts.theme === 'light' ? 'dwc-light' : 'dwc-dark'));
        var picsBox = mk('div', 'dwc-pics');
        var row = mk('div', 'dwc-row');
        var pill = mk('div', 'dwc-pill');
        var emojiBtn = mk('button', 'dwc-ic dwc-edit', ICON.smile); emojiBtn.type = 'button'; emojiBtn.setAttribute('aria-label', 'Emoji');
        var ta = mk('textarea', 'dwc-text dwc-edit'); ta.rows = 1; ta.maxLength = 2000; ta.placeholder = opts.placeholder || 'Message';
        var clipBtn = mk('button', 'dwc-ic dwc-edit', ICON.clip); clipBtn.type = 'button'; clipBtn.setAttribute('aria-label', 'Attach a photo');
        var camBtn = mk('button', 'dwc-ic dwc-edit', ICON.cam); camBtn.type = 'button'; camBtn.setAttribute('aria-label', 'Take a photo');
        var recBox = mk('div', 'dwc-rec');
        var trash = mk('button', 'dwc-ic', ICON.trash); trash.type = 'button'; trash.setAttribute('aria-label', 'Discard the recording');
        recBox.appendChild(trash); recBox.appendChild(mk('span', 'dwc-dot'));
        var timeEl = mk('span', 'dwc-time', '0:00'); recBox.appendChild(timeEl);
        recBox.appendChild(mk('span', 'dwc-hintrec', 'Recording'));
        var fab = mk('button', 'dwc-fab', ICON.mic); fab.type = 'button'; fab.setAttribute('aria-label', 'Record a voice note');

        var ep = mk('div', 'dwc-ep'), eg = mk('div', 'dwc-eg'), et = mk('div', 'dwc-et'), heads = [];
        ep.appendChild(eg); ep.appendChild(et);

        pill.appendChild(emojiBtn); pill.appendChild(ta); pill.appendChild(clipBtn); pill.appendChild(camBtn); pill.appendChild(recBox);
        row.appendChild(pill); row.appendChild(fab);
        root.appendChild(picsBox); root.appendChild(row); root.appendChild(ep); host.appendChild(root);

        function err(m) { if (opts.onError) opts.onError(m || ''); }
        function grow() { ta.style.height = '38px'; ta.style.height = Math.min(110, Math.max(38, ta.scrollHeight)) + 'px'; }
        function hasContent() { return !!ta.value.trim() || pics.length > 0; }
        function refresh() {
            var send = rec ? true : hasContent();
            fab.innerHTML = send ? ICON.send : ICON.mic;
            fab.setAttribute('aria-label', send ? 'Send' : 'Record a voice note');
            fab.disabled = busy; clipBtn.disabled = busy || pics.length >= MAX_PHOTOS; camBtn.disabled = busy || pics.length >= MAX_PHOTOS; ta.disabled = busy;
            picsBox.textContent = '';
            pics.forEach(function (p, i) {
                var t = mk('div', 'dwc-thumb'); var im = mk('img'); im.src = p.data; im.alt = '';
                var x = mk('button'); x.type = 'button'; x.setAttribute('aria-label', 'Remove photo'); x.textContent = '\u00D7';
                x.addEventListener('click', function () { pics.splice(i, 1); refresh(); });
                t.appendChild(im); t.appendChild(x); picsBox.appendChild(t);
            });
        }

        function pickPhoto(capture) {
            if (busy || pics.length >= MAX_PHOTOS) return;
            var input = document.createElement('input'); input.type = 'file'; input.accept = 'image/*'; if (capture) input.setAttribute('capture', 'environment'); input.style.display = 'none';
            input.addEventListener('change', function () {
                var f = input.files && input.files[0]; input.remove(); if (!f) return;
                Promise.resolve(shrink ? shrink(f) : toDataUrl(f)).then(function (data) {
                    pics.push({ name: (f.name || 'photo').replace(/\.[^.]*$/, '') + '.jpg', data: data }); err(''); refresh();
                }).catch(function (e) { err((e && e.message) || 'Could not add that photo.'); });
            });
            document.body.appendChild(input); input.click();
        }
        function send(payload) {
            busy = true; refresh(); err('');
            return Promise.resolve(opts.onSend(payload)).then(function () { return true; }, function (e) { err((e && e.message) || 'Could not send. Please try again.'); return false; })
                .then(function (ok) { busy = false; refresh(); return ok; });
        }
        function sendTyped() {
            var text = ta.value.trim();
            if (!text && !pics.length) return;
            send({ message: text, files: pics.map(function (p) { return { name: p.name, data: p.data }; }) }).then(function (ok) {
                if (ok) { ta.value = ''; pics = []; grow(); refresh(); }
            });
        }
        function stopTimer() { if (tick) { clearInterval(tick); tick = null; } }
        function endRecording(keep) {
            var r = rec; if (!r) return Promise.resolve(null);
            rec = null; stopTimer(); root.classList.remove('rec'); refresh();
            return new Promise(function (resolve) {
                r.mr.onstop = function () {
                    r.stream.getTracks().forEach(function (t) { t.stop(); });
                    if (!keep) { resolve(null); return; }
                    var blob = new Blob(r.chunks, { type: r.mr.mimeType || r.type || 'audio/webm' });
                    resolve({ blob: blob, ms: Math.min(MAX_MS, Date.now() - r.t0) });
                };
                try { if (r.mr.state !== 'inactive') r.mr.stop(); else r.mr.onstop(); } catch (e) { r.mr.onstop(); }
            });
        }
        function startRecording() {
            if (busy || rec) return;
            if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia || !window.MediaRecorder) { err('Voice notes are not available on this phone.'); return; }
            err('');
            navigator.mediaDevices.getUserMedia({ audio: { channelCount: 1, sampleRate: { ideal: 48000 }, echoCancellation: true, noiseSuppression: true, autoGainControl: true } }).catch(function () {
                return navigator.mediaDevices.getUserMedia({ audio: true });
            }).then(function (stream) {
                var type = pickType(), mr;
                try { mr = type ? new MediaRecorder(stream, { mimeType: type, audioBitsPerSecond: 32000 }) : new MediaRecorder(stream); }
                catch (e) { stream.getTracks().forEach(function (t) { t.stop(); }); err('Voice notes are not available on this phone.'); return; }
                var r = { mr: mr, stream: stream, chunks: [], type: type, t0: Date.now() };
                mr.ondataavailable = function (e) { if (e.data && e.data.size) r.chunks.push(e.data); };
                mr.start(1000);
                rec = r; closeEmoji(false); root.classList.add('rec'); timeEl.textContent = '0:00'; refresh();
                tick = setInterval(function () {
                    var ms = Date.now() - r.t0; timeEl.textContent = mmss(ms);
                    if (ms >= MAX_MS) finishRecording();
                }, 250);
            }).catch(function (e) {
                err(e && (e.name === 'NotAllowedError' || e.name === 'SecurityError') ? 'Please allow the microphone for DeenWallet Transfer in your phone settings, then try again.' : 'Could not start the microphone.');
            });
        }
        function finishRecording() {
            endRecording(true).then(function (res) {
                if (!res) return;
                if (res.ms < 700 || res.blob.size < 400) { err('That recording was too short.'); return; }
                return toDataUrl(res.blob).then(function (data) {
                    var ext = /ogg/.test(res.blob.type) ? '.ogg' : /mp4|aac/.test(res.blob.type) ? '.m4a' : '.webm';
                    return send({ message: '', files: [{ name: 'voice-note' + ext, data: data, durationMs: res.ms }] });
                });
            }).catch(function (e) { err((e && e.message) || 'Could not send the voice note.'); });
        }

        // The emoji button opens the phone keyboard; the emojis come from the phone's own emoji section.
        // WhatsApp-style emoji panel: it takes the place of the phone keyboard; the button then turns into a keyboard.
        function setCaret(p) { try { ta.selectionStart = ta.selectionEnd = p; } catch (e) { /* ignore */ } }
        function putEmoji(e) {
            var s = ta.selectionStart == null ? ta.value.length : ta.selectionStart, t = ta.selectionEnd == null ? s : ta.selectionEnd;
            if (ta.value.length - (t - s) + e.length > 2000) return;
            ta.value = ta.value.slice(0, s) + e + ta.value.slice(t); setCaret(s + e.length); grow(); refresh();
        }
        function backspace() {
            var s = ta.selectionStart == null ? ta.value.length : ta.selectionStart, e = ta.selectionEnd == null ? s : ta.selectionEnd, n = s;
            if (s !== e) ta.value = ta.value.slice(0, s) + ta.value.slice(e);
            else if (s > 0) {
                var before = ta.value.slice(0, s);
                var segs = window.Intl && Intl.Segmenter ? Array.from(new Intl.Segmenter(undefined, { granularity: 'grapheme' }).segment(before)).map(function (x) { return x.segment; }) : Array.from(before);
                n = s - (segs.pop() || '').length; ta.value = ta.value.slice(0, n) + ta.value.slice(s);
            }
            setCaret(n); grow(); refresh();
        }
        function buildEmoji() {
            if (egBuilt) return; egBuilt = true;
            EMO.forEach(function (c, i) {
                var h = mk('div', 'dwc-eh'); h.textContent = c[0]; eg.appendChild(h); heads.push(h);
                c[1].forEach(function (e) {
                    var b = mk('button'); b.type = 'button'; b.textContent = e;
                    b.addEventListener('click', function () { putEmoji(e); });
                    eg.appendChild(b);
                });
                var tb = mk('button'); tb.type = 'button'; tb.textContent = EMO_TABS[i]; tb.setAttribute('aria-label', c[0]);
                tb.addEventListener('click', function () { eg.scrollTop = heads[i].offsetTop - 4; });
                et.appendChild(tb);
            });
            var bs = mk('button', 'dwc-bs'); bs.type = 'button'; bs.textContent = '\u232B'; bs.setAttribute('aria-label', 'Delete');
            bs.addEventListener('click', backspace); et.appendChild(bs);
            eg.addEventListener('scroll', function () {
                var k = 0; for (var i = 0; i < heads.length; i++) if (heads[i].offsetTop - 8 <= eg.scrollTop) k = i;
                var tbs = et.querySelectorAll('button:not(.dwc-bs)'); for (var j = 0; j < tbs.length; j++) tbs[j].classList.toggle('on', j === k);
            });
            var first = et.querySelector('button'); if (first) first.classList.add('on');
        }
        function openEmoji() {
            if (emoOpen || busy) return;
            buildEmoji();
            var h = Math.max(230, Math.min(lastKb || 300, Math.round((window.innerHeight || 700) * 0.5)));
            ep.style.height = h + 'px';
            emoOpen = true; root.classList.add('emo');
            emojiBtn.innerHTML = ICON.kbd; emojiBtn.setAttribute('aria-label', 'Keyboard');
            ta.blur(); ta.setAttribute('inputmode', 'none'); ta.focus();      // caret stays, phone keyboard stays hidden
        }
        function closeEmoji(showKeyboard) {
            if (!emoOpen) return false;
            emoOpen = false; root.classList.remove('emo');
            emojiBtn.innerHTML = ICON.smile; emojiBtn.setAttribute('aria-label', 'Emoji');
            ta.blur(); ta.removeAttribute('inputmode');
            if (showKeyboard) ta.focus();
            return true;
        }
        emoComposers.push(closeEmoji);
        emojiBtn.addEventListener('click', function () { if (emoOpen) closeEmoji(true); else openEmoji(); });
        ta.addEventListener('click', function () { if (emoOpen) closeEmoji(true); });
        clipBtn.addEventListener('click', function () { closeEmoji(false); pickPhoto(false); });
        camBtn.addEventListener('click', function () { closeEmoji(false); pickPhoto(true); });
        ta.addEventListener('input', function () { grow(); refresh(); });

        trash.addEventListener('click', function () { endRecording(false); });
        fab.addEventListener('click', function () {
            if (rec) { finishRecording(); return; }
            if (hasContent()) { sendTyped(); return; }
            startRecording();
        });
        refresh();
        return {
            clear: function () { endRecording(false); ta.value = ''; pics = []; grow(); closeEmoji(false); refresh(); err(''); },
            cancel: function () { endRecording(false); closeEmoji(false); },
            recording: function () { return !!rec; },
            setBusy: function (b) { busy = !!b; refresh(); }
        };
    }

    /* ------------------------------------------------------------ the player */
    var current = null;
    function player(file, load) {
        var total = Math.max(1000, Number(file.durationMs) || 0);
        var wrap = mk('div', 'dwv');
        var btn = mk('button', 'dwv-btn', ICON.play); btn.type = 'button'; btn.setAttribute('aria-label', 'Play voice note');
        var mid = mk('div', 'dwv-mid'), track = mk('div', 'dwv-track'), bar = mk('div', 'dwv-bar'), knob = mk('div', 'dwv-knob');
        var time = mk('span', 'dwv-time', mmss(total));
        track.appendChild(bar); track.appendChild(knob); mid.appendChild(track); mid.appendChild(time);
        var speed = mk('button', 'dwv-speed', '1x'); speed.type = 'button';
        wrap.appendChild(btn); wrap.appendChild(mid); wrap.appendChild(speed);
        var audio = null, rate = 1, loading = false;
        function paint(ms) {
            var p = Math.max(0, Math.min(1, ms / total));
            bar.style.width = (p * 100) + '%'; knob.style.left = (p * 100) + '%';
            time.textContent = mmss(ms > 0 ? ms : total);
        }
        function state(playing) {
            wrap.classList.toggle('playing', playing); btn.innerHTML = playing ? ICON.pause : ICON.play;
            btn.setAttribute('aria-label', playing ? 'Pause voice note' : 'Play voice note');
        }
        function toggle() {
            if (loading) return;
            if (audio && !audio.paused) { audio.pause(); return; }
            if (current && current !== wrap._stop) current();
            if (audio) { audio.playbackRate = rate; audio.play(); return; }
            loading = true; btn.disabled = true;
            Promise.resolve(load(file.id)).then(function (url) {
                audio = new Audio(dwBlobUrl(url)); audio.preload = 'auto'; audio.playbackRate = rate;
                try { audio.preservesPitch = true; audio.webkitPreservesPitch = true; } catch (e) { /* older phones keep the default */ }
                audio.addEventListener('play', function () { state(true); current = wrap._stop; });
                audio.addEventListener('pause', function () { state(false); if (current === wrap._stop) current = null; });
                audio.addEventListener('timeupdate', function () { paint(Math.min(total, audio.currentTime * 1000)); });
                audio.addEventListener('ended', function () { state(false); paint(0); audio.currentTime = 0; });
                audio.addEventListener('error', function () { state(false); time.textContent = 'Could not play'; audio = null; });
                return audio.play();
            }).catch(function () { time.textContent = 'Could not play'; audio = null; }).then(function () { loading = false; btn.disabled = false; });
        }
        wrap._stop = function () { if (audio && !audio.paused) audio.pause(); };
        btn.addEventListener('click', toggle);
        speed.addEventListener('click', function () { rate = rate === 1 ? 1.5 : rate === 1.5 ? 2 : 1; speed.textContent = (rate === 1.5 ? '1.5' : rate) + 'x'; if (audio) audio.playbackRate = rate; });
        paint(0);
        return wrap;
    }

    window.DWVoice = { composer: composer, player: player, closeEmoji: function () { var any = false; emoComposers.forEach(function (c) { if (c(false)) any = true; }); return any; }, isVoice: function (f) { return !!f && /^audio\//.test(f.type || f.contentType || ''); } };
})();
