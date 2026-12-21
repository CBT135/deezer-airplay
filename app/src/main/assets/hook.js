// Injected into deezer.com: routes every <audio>/<video> element through Web Audio
// and hands the decoded PCM (16-bit stereo) to the app, which streams it over AirPlay.
(function () {
  if (window.__dzap) return;
  window.__dzap = true;
  if (typeof DzAirPlay === 'undefined') return;

  var ctx = null, proc = null, monitor = null;
  var hooked = (typeof WeakSet !== 'undefined') ? new WeakSet() : null;

  function ensureContext() {
    if (ctx) return ctx;
    var AC = window.AudioContext || window.webkitAudioContext;
    try { ctx = new AC({ sampleRate: 44100 }); } catch (e) { ctx = new AC(); }
    proc = ctx.createScriptProcessor(4096, 2, 2);
    var sink = ctx.createGain();
    sink.gain.value = 0;                 // the processor must reach the output to run, but silently
    proc.connect(sink);
    sink.connect(ctx.destination);
    monitor = ctx.createGain();          // local playback on the tablet when not streaming
    monitor.connect(ctx.destination);

    proc.onaudioprocess = function (ev) {
      var active = false;
      try { active = DzAirPlay.active(); } catch (e) {}
      monitor.gain.value = active ? 0 : 1;
      if (!active) return;
      var ib = ev.inputBuffer;
      var l = ib.getChannelData(0);
      var r = ib.numberOfChannels > 1 ? ib.getChannelData(1) : l;
      var n = l.length;
      var bytes = new Uint8Array(n * 4);
      var dv = new DataView(bytes.buffer);
      for (var i = 0; i < n; i++) {
        var a = l[i], b = r[i];
        a = a > 1 ? 1 : (a < -1 ? -1 : a);
        b = b > 1 ? 1 : (b < -1 ? -1 : b);
        dv.setInt16(i * 4, a < 0 ? a * 32768 : a * 32767, true);
        dv.setInt16(i * 4 + 2, b < 0 ? b * 32768 : b * 32767, true);
      }
      var bin = '';
      for (var j = 0; j < bytes.length; j += 0x8000) {
        bin += String.fromCharCode.apply(null, bytes.subarray(j, j + 0x8000));
      }
      DzAirPlay.pcm(btoa(bin), ctx.sampleRate);
    };
    DzAirPlay.log('AudioContext ' + ctx.sampleRate + ' Hz');
    return ctx;
  }

  function hook(el) {
    if (!el) return;
    if (hooked) { if (hooked.has(el)) return; hooked.add(el); }
    else { if (el.__dzap) return; el.__dzap = true; }
    try {
      var c = ensureContext();
      var src = c.createMediaElementSource(el);
      src.connect(proc);
      src.connect(monitor);
      DzAirPlay.hooked();
    } catch (e) {
      DzAirPlay.log('hook error: ' + e);
    }
  }

  var origPlay = HTMLMediaElement.prototype.play;
  HTMLMediaElement.prototype.play = function () {
    hook(this);
    if (ctx && ctx.state !== 'running') { try { ctx.resume(); } catch (e) {} }
    return origPlay.apply(this, arguments);
  };

  // Elements that were already playing before injection
  document.addEventListener('play', function (e) {
    if (e.target instanceof HTMLMediaElement) hook(e.target);
  }, true);
})();
