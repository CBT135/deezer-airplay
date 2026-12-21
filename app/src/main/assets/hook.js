// Injected into deezer.com: routes every <audio>/<video> element through Web Audio
// and hands the decoded PCM (16-bit stereo) to the app, which streams it over AirPlay.
// Capture runs in an AudioWorklet (audio thread); ScriptProcessor is only a fallback.
(function () {
  // Look like a Windows desktop browser: Deezer sends tablets to its offers page.
  try {
    var real = navigator.userAgentData;
    var brands = real ? real.brands : [];
    var fake = {
      brands: brands,
      mobile: false,
      platform: 'Windows',
      getHighEntropyValues: function (hints) {
        var base = real && real.getHighEntropyValues ? real.getHighEntropyValues(hints) : Promise.resolve({});
        return base.then(function (v) {
          v = Object.assign({}, v, { brands: brands, mobile: false, platform: 'Windows',
            platformVersion: '15.0.0', architecture: 'x86', bitness: '64', model: '', wow64: false });
          return v;
        });
      },
      toJSON: function () { return { brands: brands, mobile: false, platform: 'Windows' }; }
    };
    var P = Navigator.prototype;
    Object.defineProperty(P, 'userAgentData', { get: function () { return fake; }, configurable: true });
    Object.defineProperty(P, 'platform', { get: function () { return 'Win32'; }, configurable: true });
    Object.defineProperty(P, 'maxTouchPoints', { get: function () { return 0; }, configurable: true });
  } catch (e) {}

  // Deezer's service worker fetches pages with the tablet's real identity (Android, mobile),
  // which sends the next app start to the offers page: forbid it and remove any installed one.
  try {
    if (window.top === window && 'serviceWorker' in navigator) {
      var SWC = ServiceWorkerContainer.prototype;
      SWC.register = function () { return Promise.reject(new Error('service worker disabled by app')); };
      navigator.serviceWorker.getRegistrations().then(function (regs) {
        if (!regs.length) return;
        Promise.all(regs.map(function (r) { return r.unregister(); })).then(function () {
          try { DzAirPlay.log('service worker removed: ' + regs.length); } catch (e) {}
          // this page was served by the worker: load it again from the network, once
          if (navigator.serviceWorker.controller && !sessionStorage.getItem('dzapSwReload')) {
            sessionStorage.setItem('dzapSwReload', '1');
            location.reload();
          }
        });
      });
    }
  } catch (e) {}

  if (window.__dzap) return;
  window.__dzap = true;
  if (typeof DzAirPlay === 'undefined') return;

  var WORKLET_URL = location.origin + '/__dzap/capture-worklet.js';
  var ctx = null, bus = null, monitor = null;
  var hooked = (typeof WeakSet !== 'undefined') ? new WeakSet() : null;
  var elements = [];   // hooked media elements, to know when something is playing

  function isActive() {
    var active = false;
    try { active = DzAirPlay.active(); } catch (e) {}
    monitor.gain.value = active ? 0 : 1;   // tablet speaker only when not streaming
    return active;
  }

  function send(bytes) {
    var bin = '';
    for (var j = 0; j < bytes.length; j += 0x8000) {
      bin += String.fromCharCode.apply(null, bytes.subarray(j, j + 0x8000));
    }
    DzAirPlay.pcm(btoa(bin), ctx.sampleRate);
  }

  function silentSink() {
    var g = ctx.createGain();
    g.gain.value = 0;
    g.connect(ctx.destination);
    return g;
  }

  function useWorklet(url) {
    return ctx.audioWorklet.addModule(url).then(function () {
      var node = new AudioWorkletNode(ctx, 'dzap-capture', { numberOfInputs: 1, numberOfOutputs: 1, outputChannelCount: [2] });
      node.port.onmessage = function (ev) {
        if (isActive()) send(new Uint8Array(ev.data));
      };
      bus.connect(node);
      node.connect(silentSink());
      DzAirPlay.log('capture: AudioWorklet');
    });
  }

  function useScriptProcessor() {
    var proc = ctx.createScriptProcessor(4096, 2, 2);
    proc.onaudioprocess = function (ev) {
      if (!isActive()) return;
      var ib = ev.inputBuffer;
      var l = ib.getChannelData(0);
      var r = ib.numberOfChannels > 1 ? ib.getChannelData(1) : l;
      var n = l.length, bytes = new Uint8Array(n * 4), dv = new DataView(bytes.buffer);
      for (var i = 0; i < n; i++) {
        var a = l[i], b = r[i];
        a = a > 1 ? 1 : (a < -1 ? -1 : a);
        b = b > 1 ? 1 : (b < -1 ? -1 : b);
        dv.setInt16(i * 4, a < 0 ? a * 32768 : a * 32767, true);
        dv.setInt16(i * 4 + 2, b < 0 ? b * 32768 : b * 32767, true);
      }
      send(bytes);
    };
    bus.connect(proc);
    proc.connect(silentSink());
    DzAirPlay.log('capture: ScriptProcessor (fallback)');
  }

  function ensureContext() {
    if (ctx) return ctx;
    var AC = window.AudioContext || window.webkitAudioContext;
    try { ctx = new AC({ sampleRate: 44100 }); } catch (e) { ctx = new AC(); }
    ctx.onstatechange = function () { DzAirPlay.log('AudioContext ' + ctx.state); };
    bus = ctx.createGain();              // every media element feeds this bus
    monitor = ctx.createGain();
    monitor.connect(ctx.destination);
    bus.connect(monitor);
    DzAirPlay.log('AudioContext ' + ctx.sampleRate + ' Hz');

    if (ctx.audioWorklet) {
      useWorklet(WORKLET_URL)
        .catch(function (e) {
          DzAirPlay.log('worklet via origin failed: ' + e);
          var blob = new Blob([DzAirPlay.workletSource()], { type: 'application/javascript' });
          return useWorklet(URL.createObjectURL(blob));
        })
        .catch(function (e) {
          DzAirPlay.log('worklet via blob failed: ' + e);
          useScriptProcessor();
        });
    } else {
      useScriptProcessor();
    }
    // keep the tablet speaker state right, and wake the audio engine whenever music is playing:
    // a context left "suspended" would silently swallow the first playback
    setInterval(function () {
      if (monitor) isActive();
      if (ctx.state !== 'running' && elements.some(function (el) { return !el.paused; })) resume('watchdog');
    }, 500);
    return ctx;
  }

  function resume(why) {
    if (!ctx || ctx.state === 'running') return;
    try {
      ctx.resume().then(function () { DzAirPlay.log('AudioContext resumed (' + why + ')'); },
                        function (e) { DzAirPlay.log('resume failed: ' + e); });
    } catch (e) {}
  }

  function hook(el) {
    if (!el) return;
    if (hooked) { if (hooked.has(el)) return; hooked.add(el); }
    else { if (el.__dzap) return; el.__dzap = true; }
    try {
      var c = ensureContext();
      c.createMediaElementSource(el).connect(bus);
      elements.push(el);
      DzAirPlay.hooked();
    } catch (e) {
      DzAirPlay.log('hook error: ' + e);
    }
  }

  var origPlay = HTMLMediaElement.prototype.play;
  HTMLMediaElement.prototype.play = function () {
    hook(this);
    resume('play');
    return origPlay.apply(this, arguments);
  };

  document.addEventListener('play', function (e) {
    if (e.target instanceof HTMLMediaElement) { hook(e.target); resume('play event'); }
  }, true);
  document.addEventListener('playing', function (e) {
    if (e.target instanceof HTMLMediaElement) { hook(e.target); resume('playing event'); }
  }, true);

  // Prepare the audio engine and load the capture worklet as soon as the page exists,
  // so they are ready before the first track starts.
  if (window.top === window) {
    if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', ensureContext);
    else ensureContext();
  }
})();
