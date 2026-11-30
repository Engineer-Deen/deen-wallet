/*
 * "Verify you are human" (Cloudflare Turnstile) for the sign-up and recovery forms.
 *
 * Put <div id="some-id" data-human-check></div> where the box should appear, then call
 * DWHuman.token('some-id') when the form is sent and add the result to the request as "turnstileToken".
 * When Turnstile is switched off on the server nothing is shown and token() returns an empty text.
 * The box is only created when it first becomes visible, because Cloudflare cannot size a hidden box.
 */
(function () {
  var cfg = null;          // answer of /api/auth/turnstile once it has arrived
  var widgets = {};        // element id -> Turnstile widget id

  function apiBase() {
    if (window.DEENWALLET_API_BASE_URL) return window.DEENWALLET_API_BASE_URL;
    try { if (typeof API_BASE_URL !== 'undefined') return API_BASE_URL; } catch (e) { }
    return '';
  }

  function loadConfig(done) {
    if (cfg) return done(cfg);
    fetch(apiBase() + '/api/auth/turnstile')
      .then(function (r) { return r.json(); })
      .then(function (c) { cfg = c || {}; done(cfg); })
      .catch(function () { cfg = {}; done(cfg); });
  }

  // Loads Cloudflare's script once (the login page may already have added it).
  function whenScriptReady(done) {
    if (window.turnstile) return done();
    if (!document.querySelector('script[src*="challenges.cloudflare.com/turnstile"]')) {
      var s = document.createElement('script');
      s.src = 'https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit';
      s.async = true;
      document.head.appendChild(s);
    }
    var tries = 0;
    var timer = setInterval(function () {
      if (window.turnstile) { clearInterval(timer); done(); }
      else if (++tries > 100) { clearInterval(timer); }
    }, 100);
  }

  function mount(box) {
    loadConfig(function (c) {
      if (!c.enabled || !c.siteKey || widgets[box.id] !== undefined) return;
      widgets[box.id] = null;
      box.style.display = 'flex';
      box.style.justifyContent = 'center';
      box.style.margin = '12px 0';
      whenScriptReady(function () {
        try { widgets[box.id] = window.turnstile.render(box, { sitekey: c.siteKey, theme: 'auto' }); } catch (e) { }
      });
    });
  }

  // Returns the token for one box and starts a fresh check (a token works only once).
  // Throws when the box has not been ticked, so the form shows the message like any other error.
  function token(id) {
    if (!cfg || !cfg.enabled) return '';
    var t = '';
    try { t = window.turnstile.getResponse(widgets[id]) || ''; } catch (e) { }
    if (!t) throw new Error('Please tick the "Verify you are human" box first.');
    setTimeout(function () { try { window.turnstile.reset(widgets[id]); } catch (e) { } }, 0);
    return t;
  }

  function watch() {
    var boxes = document.querySelectorAll('[data-human-check]');
    if (!('IntersectionObserver' in window)) { boxes.forEach(mount); return; }
    var io = new IntersectionObserver(function (entries) {
      entries.forEach(function (en) {
        if (en.isIntersecting) { io.unobserve(en.target); mount(en.target); }
      });
    });
    boxes.forEach(function (b) { io.observe(b); });
  }

  window.DWHuman = { token: token };
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', watch);
  else watch();
})();
