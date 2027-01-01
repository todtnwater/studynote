// 녹음 소리를 16kHz 모노 16비트로 바꿔 0.25초씩 넘긴다 (live-caption.js가 사용). 스피커로는 아무 소리도 내지 않는다.
class StudyNotePcm extends AudioWorkletProcessor {
  constructor() {
    super();
    this.ratio = sampleRate / 16000;
    this.position = 0;
    this.sum = 0;
    this.weight = 0;
    this.output = new Int16Array(4000);
    this.length = 0;
  }

  emit(value) {
    const v = Math.max(-1, Math.min(1, value));
    this.output[this.length] = Math.round(v * 32767);
    this.length += 1;
    if (this.length === this.output.length) {
      const full = this.output;
      this.output = new Int16Array(4000);
      this.length = 0;
      this.port.postMessage(full.buffer, [full.buffer]);
    }
  }

  process(inputs) {
    const channels = inputs[0];
    if (!channels || !channels.length) return true;
    const count = channels[0].length;
    for (let i = 0; i < count; i += 1) {
      let sample = 0;
      for (let c = 0; c < channels.length; c += 1) sample += channels[c][i];
      sample /= channels.length;
      // 출력 샘플 하나가 차지하는 구간(ratio)만큼 입력을 평균낸다
      let left = 1;
      while (left > 0) {
        const room = this.ratio - this.position;
        const take = Math.min(left, room);
        this.sum += sample * take;
        this.weight += take;
        this.position += take;
        left -= take;
        if (this.ratio - this.position < 1e-9) {
          this.emit(this.sum / this.weight);
          this.sum = 0;
          this.weight = 0;
          this.position = 0;
        }
      }
    }
    return true;
  }
}

registerProcessor('studynote-pcm', StudyNotePcm);
