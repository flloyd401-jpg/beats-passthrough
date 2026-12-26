package com.tookus.beatspassthrough;

/**
 * Enhanced passthrough DSP (Beats mic first, phone mic too).
 *
 * Chain: adaptive high-pass / wind cut -> spectral noise suppression
 * (512/1024-point FFT, 50% overlap-add, minima-tracked noise PSD,
 * Wiener-style gain with temporal + frequency smoothing) -> de-mud dip
 * (200-400 Hz) + presence lift (2-5 kHz) baked into per-bin gains ->
 * slow AGC -> adaptive noise gate/expander -> peak limiter.
 *
 * No Android dependencies so it can be unit-tested on a desktop JVM.
 * Streaming: feed input frames, get back however many output frames are
 * ready (one FFT window of latency, ~16-32 ms depending on rate).
 */
final class EnhancedDsp {
    private final int sampleRate;
    private final int fftSize;
    private final int hop;
    private int preset;          // 0 Conversation, 1 Room, 2 Outdoors
    private final boolean beatsMic;

    // FFT / OLA state
    private final float[] window;
    private final float[] inRing;      // last fftSize input samples
    private int inFill = 0;            // samples accumulated toward next hop
    private final float[] ola;         // overlap-add accumulator
    private final float[] olaNorm;     // window^2 accumulator
    private final float[] re, im;
    private final float[] noisePsd;    // per-bin noise estimate
    private final float[] gainSmooth;  // per-bin smoothed suppression gain
    private final float[] shapeGain;   // per-bin EQ shape (de-mud/presence/HP)
    private boolean noiseInit = false;
    private long framesSeen = 0;

    // Output queue (circular)
    private final float[] outQueue;
    private int outHead = 0, outTail = 0;

    // Time-domain state
    private float hpPrevIn = 0f, hpPrevOut = 0f;
    private float agcGain = 1f;
    private float rmsSmooth = 0f;
    private float gateEnv = 0f;
    private float gateGain = 1f;
    private float noiseRms = 0.004f;
    private float limitEnv = 0f;
    private float windSmooth = 0f;

    EnhancedDsp(int sampleRate, int preset, boolean beatsMic, boolean saver) { this(sampleRate, preset, beatsMic, saver, false); }
    EnhancedDsp(int sampleRate, int preset, boolean beatsMic, boolean saver, boolean lowLatency) {
        this.sampleRate = sampleRate;
        this.preset = preset;
        this.beatsMic = beatsMic;
        // 512 @16k = 32 ms window (16 ms hop); 512 @24k = 21 ms;
        // 1024 @48k = 21 ms. Saver keeps 512 even at 48k-equivalent rates.
        this.fftSize = sampleRate <= 8000 ? 256 : (beatsMic && lowLatency) ? 256 : (sampleRate >= 44100 && !saver) ? 1024 : 512; // 256 @16k = 16 ms window
        this.hop = fftSize / 2;
        window = new float[fftSize];
        for (int i = 0; i < fftSize; i++) {
            window[i] = (float) (0.5 - 0.5 * Math.cos(2.0 * Math.PI * i / fftSize));
        }
        inRing = new float[fftSize];
        ola = new float[fftSize];
        olaNorm = new float[fftSize];
        re = new float[fftSize];
        im = new float[fftSize];
        noisePsd = new float[fftSize / 2 + 1];
        gainSmooth = new float[fftSize / 2 + 1];
        shapeGain = new float[fftSize / 2 + 1];
        for (int i = 0; i < gainSmooth.length; i++) gainSmooth[i] = 1f;
        outQueue = new float[fftSize * 4];
        computeShape();
    }

    void setPreset(int preset) {
        if (preset != this.preset) {
            this.preset = preset;
            computeShape();
        }
    }

    int latencyMs() { return (int) Math.round(1000.0 * fftSize / sampleRate); }

    /** Per-bin EQ: wind/HP rolloff, de-mud dip, presence lift, hiss tame. */
    private void computeShape() {
        double hpFc = preset == 2 ? 220.0 : preset == 1 ? 70.0 : 90.0;
        double demud = preset == 1 ? 0.78 : 0.62;          // 200-400 Hz dip depth
        double presence = preset == 0 ? 1.45 : preset == 1 ? 1.28 : 1.35;
        if (beatsMic) presence *= 1.08; // call link is dull; lift a bit more
        for (int k = 0; k < shapeGain.length; k++) {
            double f = (double) k * sampleRate / fftSize;
            double g = 1.0;
            // High-pass / wind rolloff (2nd-order-ish slope in gain domain)
            g *= (f * f) / (f * f + hpFc * hpFc);
            if (f < 40) g *= f / 40.0;
            // De-mud: gaussian dip centered 300 Hz
            double d = (f - 300.0) / 150.0;
            g *= 1.0 - (1.0 - demud) * Math.exp(-d * d);
            // Presence: broad lift centered 3.2 kHz
            double p = (f - 3200.0) / 1600.0;
            g *= 1.0 + (presence - 1.0) * Math.exp(-p * p);
            // Tame top: mSBC hiss above ~6.5 kHz on Beats mic; gentle on phone
            if (f > 6500) g *= beatsMic ? 0.82 : 0.95;
            shapeGain[k] = (float) g;
        }
    }

    private float suppressionAlpha() {
        // Over-subtraction factor: stronger for Conversation/Outdoors.
        return preset == 0 ? 2.8f : preset == 1 ? 1.6f : 3.2f;
    }
    private float gainFloor() {
        return preset == 1 ? 0.14f : 0.05f;
    }

    /**
     * Feed {@code n} input samples (float -1..1 in {@code input[0..n)}),
     * write ready output into {@code output}, return output count.
     * {@code userGain} is the UI volume; AGC works underneath it.
     */
    int process(float[] input, int n, float[] output, float userGain) {
        for (int i = 0; i < n; i++) {
            // Gentle time-domain HP first (keeps wind thumps out of FFT)
            float x = input[i];
            float alpha = (float) Math.exp(-2.0 * Math.PI
                    * (preset == 2 ? 160.0 : 60.0) / sampleRate);
            float hp = alpha * (hpPrevOut + x - hpPrevIn);
            hpPrevIn = x; hpPrevOut = hp;
            // Shift ring by appending; simple memmove per hop below instead:
            inRing[inFill + hop] = hp; // upper half accumulates new hop
            inFill++;
            if (inFill == hop) {
                processFrame(userGain);
                // Slide: upper half becomes lower half for next frame
                System.arraycopy(inRing, hop, inRing, 0, hop);
                inFill = 0;
            }
        }
        int count = 0;
        while (outHead != outTail && count < output.length) {
            output[count++] = outQueue[outHead];
            outHead = (outHead + 1) % outQueue.length;
        }
        return count;
    }

    private void processFrame(float userGain) {
        framesSeen++;
        // Wind detection: ratio of <200 Hz energy to total (pre-window sums
        // are cheap approximations via bin energies after FFT; do post-FFT).
        for (int i = 0; i < fftSize; i++) {
            re[i] = inRing[i] * window[i];
            im[i] = 0f;
        }
        fft(re, im, false);
        int bins = fftSize / 2 + 1;
        float alpha = suppressionAlpha();
        float floor = gainFloor();

        // Frame energy + low-band share for wind / speech decisions
        double total = 0, low = 0;
        for (int k = 0; k < bins; k++) {
            double p = (double) re[k] * re[k] + (double) im[k] * im[k];
            total += p;
            double f = (double) k * sampleRate / fftSize;
            if (f < 200) low += p;
        }
        float windRatio = total > 1e-12 ? (float) (low / total) : 0f;
        windSmooth += 0.08f * (windRatio - windSmooth);
        boolean windy = windSmooth > 0.55f;

        // Noise PSD: minima tracking. Falls fast toward quieter bins,
        // rises very slowly, and only when the bin looks noise-dominated.
        for (int k = 0; k < bins; k++) {
            float p = re[k] * re[k] + im[k] * im[k];
            if (!noiseInit) {
                noisePsd[k] = p;
            } else if (p < noisePsd[k]) {
                noisePsd[k] += 0.35f * (p - noisePsd[k]);   // fast down
            } else if (p < noisePsd[k] * 4f) {
                noisePsd[k] += 0.012f * (p - noisePsd[k]);  // slow up
            }
            // else: speech-dominated bin, hold estimate
        }
        noiseInit = true;

        // Wiener-style gain with floor, smoothed across time and frequency
        float prevGain = gainSmooth[0];
        for (int k = 0; k < bins; k++) {
            float p = re[k] * re[k] + im[k] * im[k];
            float g = 1f - alpha * noisePsd[k] / (p + 1e-12f);
            if (g < floor) g = floor;
            if (g > 1f) g = 1f;
            // Extra wind cut below 250 Hz when wind dominates
            double f = (double) k * sampleRate / fftSize;
            if (windy && f < 250) g *= 0.35f;
            // Temporal smoothing (attack faster than release to avoid pumping)
            float coeff = g < gainSmooth[k] ? 0.45f : 0.18f;
            float gs = gainSmooth[k] + coeff * (g - gainSmooth[k]);
            // Frequency smoothing against musical noise
            gs = 0.25f * prevGain + 0.75f * gs;
            prevGain = gainSmooth[k];
            gainSmooth[k] = gs;
            float totalGain = gs * shapeGain[k];
            re[k] *= totalGain;
            im[k] *= totalGain;
            if (k > 0 && k < fftSize / 2) {
                re[fftSize - k] *= totalGain;
                im[fftSize - k] *= totalGain;
            }
        }
        fft(re, im, true);

        // Overlap-add with window normalization; emit oldest hop
        for (int i = 0; i < fftSize; i++) {
            ola[i] += re[i] * window[i];
            olaNorm[i] += window[i] * window[i];
        }
        // AGC + gate statistics from this hop before gain staging
        double sumSq = 0;
        for (int i = 0; i < hop; i++) {
            float norm = olaNorm[i] > 1e-4f ? olaNorm[i] : 1e-4f;
            float s = ola[i] / norm;
            sumSq += (double) s * s;
        }
        float hopRms = (float) Math.sqrt(sumSq / hop);
        // Adaptive noise floor for gate (falls fast, rises slow)
        if (hopRms < noiseRms) noiseRms += 0.25f * (hopRms - noiseRms);
        else if (hopRms < noiseRms * 2.5f) noiseRms += 0.01f * (hopRms - noiseRms);
        if (noiseRms < 0.0008f) noiseRms = 0.0008f;

        // Slow AGC toward target RMS, only while speech is present
        rmsSmooth += 0.06f * (hopRms - rmsSmooth);
        float target = preset == 1 ? 0.16f : 0.20f;
        if (rmsSmooth > noiseRms * 3.0f && rmsSmooth > 0.035f) {
            float desired = target / rmsSmooth;
            if (desired > 2.6f) desired = 2.6f;
            if (desired < 0.45f) desired = 0.45f;
            agcGain += 0.03f * (desired - agcGain); // slow, no pumping
        }

        float gateThresh = Math.max(noiseRms * 2.4f, 0.008f);
        float gateFloor = preset == 1 ? 0.22f : 0.08f;
        float envAttack = (float) Math.exp(-1.0 / (sampleRate * 0.004));
        float envRelease = (float) Math.exp(-1.0 / (sampleRate * 0.12));
        float limDecay = (float) Math.exp(-1.0 / (sampleRate * 0.08));

        for (int i = 0; i < hop; i++) {
            float norm = olaNorm[i] > 1e-4f ? olaNorm[i] : 1e-4f;
            float s = ola[i] / norm;
            // Gate/expander
            float a = Math.abs(s);
            float coeff = a > gateEnv ? envAttack : envRelease;
            gateEnv = coeff * gateEnv + (1f - coeff) * a;
            float want = gateEnv > gateThresh ? 1f
                    : gateFloor + (1f - gateFloor)
                            * Math.min(1f, gateEnv / gateThresh);
            float gCoeff = want > gateGain ? 0.02f : 0.002f; // fast open, slow close
            gateGain += gCoeff * (want - gateGain);
            float y = s * agcGain * gateGain * userGain;
            // Peak limiter
            float ay = Math.abs(y);
            limitEnv = Math.max(ay, limitEnv * limDecay);
            if (limitEnv > 0.88f) {
                float gr = 0.88f + (limitEnv - 0.88f) * 0.4f;
                y *= gr / limitEnv;
            }
            if (y > 0.97f) y = 0.97f + (y - 0.97f) * 0.1f;
            else if (y < -0.97f) y = -0.97f + (y + 0.97f) * 0.1f;
            if (y > 1f) y = 1f; else if (y < -1f) y = -1f;
            int next = (outTail + 1) % outQueue.length;
            if (next != outHead) {
                outQueue[outTail] = y;
                outTail = next;
            }
        }
        // Slide OLA buffers by one hop
        System.arraycopy(ola, hop, ola, 0, fftSize - hop);
        System.arraycopy(olaNorm, hop, olaNorm, 0, fftSize - hop);
        for (int i = fftSize - hop; i < fftSize; i++) {
            ola[i] = 0f; olaNorm[i] = 0f;
        }
    }

    /** Iterative radix-2 FFT. Inverse includes 1/N scaling. */
    private static void fft(float[] re, float[] im, boolean inverse) {
        int n = re.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                float t = re[i]; re[i] = re[j]; re[j] = t;
                t = im[i]; im[i] = im[j]; im[j] = t;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = 2.0 * Math.PI / len * (inverse ? 1 : -1);
            float wRe = (float) Math.cos(ang), wIm = (float) Math.sin(ang);
            for (int i = 0; i < n; i += len) {
                float curRe = 1f, curIm = 0f;
                for (int k = 0; k < len / 2; k++) {
                    int u = i + k, v = i + k + len / 2;
                    float vRe = re[v] * curRe - im[v] * curIm;
                    float vIm = re[v] * curIm + im[v] * curRe;
                    re[v] = re[u] - vRe; im[v] = im[u] - vIm;
                    re[u] += vRe;        im[u] += vIm;
                    float nextRe = curRe * wRe - curIm * wIm;
                    curIm = curRe * wIm + curIm * wRe;
                    curRe = nextRe;
                }
            }
        }
        if (inverse) {
            float scale = 1f / n;
            for (int i = 0; i < n; i++) { re[i] *= scale; im[i] *= scale; }
        }
    }
}
