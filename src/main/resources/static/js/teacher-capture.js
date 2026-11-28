class TeacherCapture extends AudioWorkletProcessor {
    constructor() {
        super();
        this.frame = new Float32Array(Math.round(sampleRate / 50));
        this.offset = 0;
        this.port.onmessage = () => {
            this.frame = null;
            this.port.close();
        };
    }

    process(inputs) {
        if (!this.frame) return false;
        const channel = inputs[0]?.[0];
        if (!channel) return true;
        let read = 0;
        while (read < channel.length) {
            const length = Math.min(channel.length - read, this.frame.length - this.offset);
            this.frame.set(channel.subarray(read, read + length), this.offset);
            this.offset += length;
            read += length;
            if (this.offset === this.frame.length) {
                const size = this.frame.length;
                this.port.postMessage(this.frame, [this.frame.buffer]);
                this.frame = new Float32Array(size);
                this.offset = 0;
            }
        }
        return true;
    }
}

registerProcessor("teacher-capture", TeacherCapture);
