// Runs on the browser's audio thread, so page scrolling or rendering cannot make it miss audio.
// Packs 4096 stereo frames into 16-bit PCM and posts them to the page.
class DzapCapture extends AudioWorkletProcessor {
  constructor() {
    super();
    this.n = 4096;
    this.buf = new Int16Array(this.n * 2);
    this.i = 0;
  }

  process(inputs) {
    const input = inputs[0];
    if (input && input.length > 0) {
      const l = input[0];
      const r = input.length > 1 ? input[1] : input[0];
      for (let k = 0; k < l.length; k++) {
        let a = l[k], b = r[k];
        a = a > 1 ? 1 : (a < -1 ? -1 : a);
        b = b > 1 ? 1 : (b < -1 ? -1 : b);
        this.buf[this.i * 2] = a < 0 ? a * 32768 : a * 32767;
        this.buf[this.i * 2 + 1] = b < 0 ? b * 32768 : b * 32767;
        if (++this.i === this.n) {
          this.port.postMessage(this.buf.buffer, [this.buf.buffer]);
          this.buf = new Int16Array(this.n * 2);
          this.i = 0;
        }
      }
    }
    return true;
  }
}

registerProcessor('dzap-capture', DzapCapture);
