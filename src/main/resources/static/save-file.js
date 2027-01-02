/*
 * Save a picture or document to the phone, and say so.
 *   DWSave.save(name, contentType, data)   data = base64 or a data: address. Resolves true when saved.
 * In the Android app a picture goes to the phone's gallery and another file (PDF and so on) to Documents; this needs the Filesystem and Media
 * plugins in the app. In a normal browser it is an ordinary download. A "Saved" message shows only when the file really was saved.
 */
(function () {
    'use strict';

    function toast(msg, bad) {
        try {
            var old = document.getElementById('dw-save-toast');
            if (old) old.remove();
            var t = document.createElement('div');
            t.id = 'dw-save-toast';
            t.setAttribute('role', 'status');
            t.textContent = msg;
            t.style.cssText = 'position:fixed;left:50%;bottom:calc(28px + env(safe-area-inset-bottom,0px));transform:translateX(-50%);max-width:88vw;z-index:2147483000;'
                + 'padding:12px 20px;border-radius:999px;font:700 14px/1.3 system-ui,-apple-system,Segoe UI,Roboto,sans-serif;color:#fff;text-align:center;'
                + 'background:' + (bad ? '#B3261E' : '#1F7A4D') + ';box-shadow:0 8px 24px rgba(0,0,0,.28);';
            document.body.appendChild(t);
            setTimeout(function () { if (t.parentNode) t.remove(); }, bad ? 6000 : 2400);
        } catch (_) { /* nothing to show */ }
    }

    function native() {
        return !!(window.Capacitor && typeof window.Capacitor.isNativePlatform === 'function' && window.Capacitor.isNativePlatform());
    }

    function plain(data) {
        var s = String(data || '');
        var i = s.indexOf(',');
        return s.indexOf('data:') === 0 && i > 0 ? s.slice(i + 1) : s;
    }

    function safeName(name, type) {
        var n = String(name || 'file').replace(/[^\w.\- ]+/g, '_').replace(/\s+/g, '_').slice(-80) || 'file';
        if (!/\.[A-Za-z0-9]{2,5}$/.test(n)) n += /pdf/.test(type) ? '.pdf' : /png/.test(type) ? '.png' : /webp/.test(type) ? '.webp' : /^image\//.test(type) ? '.jpg' : '';
        return n;
    }

    function browserSave(name, type, b64) {
        var bin = atob(b64), u = new Uint8Array(bin.length);
        for (var i = 0; i < bin.length; i++) u[i] = bin.charCodeAt(i);
        var url = URL.createObjectURL(new Blob([u], { type: type }));
        var a = document.createElement('a');
        a.href = url; a.download = name;
        document.body.appendChild(a); a.click(); a.remove();
        setTimeout(function () { URL.revokeObjectURL(url); }, 4000);
    }

    // On Android the gallery plugin saves into a named album: find ours, or make it.
    async function galleryAlbum(Media) {
        try {
            if (!Media.getAlbums) return null;
            var find = async function () {
                var r = await Media.getAlbums();
                var list = (r && r.albums) || [];
                for (var i = 0; i < list.length; i++) if (list[i].name === 'DeenWallet') return list[i].identifier || null;
                return null;
            };
            var id = await find();
            if (id) return id;
            if (Media.createAlbum) { try { await Media.createAlbum({ name: 'DeenWallet' }); } catch (_) { /* may already exist */ } }
            return await find();
        } catch (_) { return null; }
    }

    function why(e) {
        var m = String((e && (e.message || e.errorMessage)) || e || '').replace(/\s+/g, ' ').trim();
        return m ? m.slice(0, 90) : '';
    }

    async function save(name, type, data) {
        type = type || 'application/octet-stream';
        var b64 = plain(data), file = safeName(name, type);
        if (!b64) { toast('Nothing to save.', true); return false; }
        if (!native()) {
            try { browserSave(file, type, b64); toast('Saved'); return true; }
            catch (_) { toast('Could not save the file.', true); return false; }
        }
        var P = window.Capacitor.Plugins || {}, FS = P.Filesystem, Media = P.Media, Share = P.Share;
        if (!FS) { toast('Saving needs the latest app update.', true); return false; }
        try {
            try { if (FS.requestPermissions) await FS.requestPermissions(); } catch (_) { /* newer Android versions need none */ }
            if (/^image\//.test(type)) {
                if (!Media || !Media.savePhoto) { toast('Saving to the gallery needs the latest app update.', true); return false; }
                var w = await FS.writeFile({ path: 'dw-' + Date.now() + '-' + file, data: b64, directory: 'CACHE' });
                var album = await galleryAlbum(Media);
                try {
                    await Media.savePhoto(album ? { path: w.uri, albumIdentifier: album } : { path: w.uri });
                } catch (e1) {
                    if (!album) throw e1;
                    await Media.savePhoto({ path: w.uri });
                }
                try { await FS.deleteFile({ path: w.uri }); } catch (_) { /* the cache is cleaned by Android anyway */ }
                toast('Saved to your gallery');
                return true;
            }
            try {
                await FS.writeFile({ path: 'DeenWallet/' + file, data: b64, directory: 'DOCUMENTS', recursive: true });
                toast('Saved to Documents');
                return true;
            } catch (e) {
                if (!Share || !Share.share) throw e;
                // Some phones do not let an app write into Documents: hand the file to the share sheet, where "Save to Files" or Drive is one tap.
                var c = await FS.writeFile({ path: file, data: b64, directory: 'CACHE' });
                await Share.share({ title: file, url: c.uri });
                return true;
            }
        } catch (e) {
            if (e && /cancel|dismiss/i.test(String(e.message || e))) return false;
            toast('Could not save' + (why(e) ? ': ' + why(e) : '.'), true);
            return false;
        }
    }

    window.DWSave = { save: save, toast: toast };
})();
