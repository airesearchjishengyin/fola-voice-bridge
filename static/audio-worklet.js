// AudioWorklet processors for low-latency 24kHz Int16 PCM capture & playback

class CaptureProcessor extends AudioWorkletProcessor {
  constructor(options) {
    super();
    const opts = (options && options.processorOptions) || {};
    this.targetRate = opts.targetRate || 24000;
    this.frameSamples = opts.frameSamples || 480; // 20ms @ 24kHz
    this.muted = false;
    this._acc = [];
    this._accLen = 0;
    this._ratio = sampleRate / this.targetRate;
    this._phase = 0;

    this.port.onmessage = (e) => {
      if (e.data && typeof e.data.muted === "boolean") {
        this.muted = e.data.muted;
      }
    };
  }

  process(inputs, outputs) {
    // Explicitly zero outputs so mic capture NEVER leaks to local speaker
    if (outputs && outputs[0]) {
      for (let c = 0; c < outputs[0].length; c++) {
        outputs[0][c].fill(0);
      }
    }
    const input = inputs[0];
    if (!input || !input[0] || input[0].length === 0) {
      return true;
    }
    const ch = input[0];
    const out = [];
    let pos = this._phase;
    while (pos < ch.length) {
      const idx = Math.floor(pos);
      const frac = pos - idx;
      const s0 = ch[idx] || 0;
      const s1 = idx + 1 < ch.length ? ch[idx + 1] : s0;
      const val = this.muted ? 0 : s0 + (s1 - s0) * frac;
      out.push(val);
      pos += this._ratio;
    }
    this._phase = pos - ch.length;

    if (out.length > 0) {
      this._acc.push(out);
      this._accLen += out.length;
    }

    while (this._accLen >= this.frameSamples) {
      const pcm16 = new Int16Array(this.frameSamples);
      let written = 0;
      while (written < this.frameSamples) {
        const head = this._acc[0];
        const need = this.frameSamples - written;
        if (head.length <= need) {
          for (let i = 0; i < head.length; i++) {
            const s = Math.max(-1, Math.min(1, head[i]));
            pcm16[written++] = s < 0 ? s * 32768 : s * 32767;
          }
          this._acc.shift();
          this._accLen -= head.length;
        } else {
          for (let i = 0; i < need; i++) {
            const s = Math.max(-1, Math.min(1, head[i]));
            pcm16[written++] = s < 0 ? s * 32768 : s * 32767;
          }
          this._acc[0] = head.slice(need);
          this._accLen -= need;
        }
      }
      this.port.postMessage(pcm16.buffer, [pcm16.buffer]);
    }
    return true;
  }
}

class PlaybackProcessor extends AudioWorkletProcessor {
  constructor(options) {
    super();
    const opts = (options && options.processorOptions) || {};
    this.srcRate = opts.srcRate || 24000;
    this.gain = 1.0;
    this.muted = false;
    this._queue = [];
    this._queuedSamples = 0;
    // Cap jitter buffer at ~350ms to prevent drift
    this._maxQueued = Math.floor(sampleRate * 0.35);
    this._targetTrim = Math.floor(sampleRate * 0.08);

    this.port.onmessage = (e) => {
      const msg = e.data;
      if (msg instanceof ArrayBuffer) {
        const pcm16 = new Int16Array(msg);
        if (pcm16.length === 0) return;
        const f32 = this._resampleToContext(pcm16);
        this._queue.push(f32);
        this._queuedSamples += f32.length;
        while (this._queuedSamples > this._maxQueued && this._queue.length > 1) {
          const dropped = this._queue.shift();
          this._queuedSamples -= dropped.length;
          if (this._queuedSamples <= this._targetTrim) break;
        }
      } else if (msg && typeof msg === "object") {
        if (typeof msg.gain === "number") this.gain = msg.gain;
        if (typeof msg.muted === "boolean") this.muted = msg.muted;
        if (msg.clear) {
          this._queue = [];
          this._queuedSamples = 0;
        }
      }
    };
  }

  _resampleToContext(pcm16) {
    const ratio = sampleRate / this.srcRate;
    const dstLen = Math.max(1, Math.round(pcm16.length * ratio));
    const out = new Float32Array(dstLen);
    for (let i = 0; i < dstLen; i++) {
      const srcPos = i / ratio;
      const idx = Math.floor(srcPos);
      const frac = srcPos - idx;
      const s0 = pcm16[Math.min(idx, pcm16.length - 1)] / 32768.0;
      const s1 = pcm16[Math.min(idx + 1, pcm16.length - 1)] / 32768.0;
      out[i] = s0 + (s1 - s0) * frac;
    }
    return out;
  }

  process(_inputs, outputs) {
    const output = outputs[0];
    if (!output || !output[0]) return true;
    const ch0 = output[0];
    const frames = ch0.length;
    let filled = 0;

    while (filled < frames && this._queue.length > 0) {
      const head = this._queue[0];
      const need = frames - filled;
      if (head.length <= need) {
        for (let i = 0; i < head.length; i++) {
          ch0[filled++] = this.muted ? 0 : head[i] * this.gain;
        }
        this._queue.shift();
        this._queuedSamples -= head.length;
      } else {
        for (let i = 0; i < need; i++) {
          ch0[filled++] = this.muted ? 0 : head[i] * this.gain;
        }
        this._queue[0] = head.subarray(need);
        this._queuedSamples -= need;
      }
    }
    while (filled < frames) {
      ch0[filled++] = 0;
    }
    for (let c = 1; c < output.length; c++) {
      output[c].set(ch0);
    }
    return true;
  }
}

registerProcessor("capture-processor", CaptureProcessor);
registerProcessor("playback-processor", PlaybackProcessor);
