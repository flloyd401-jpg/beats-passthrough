package com.tookus.beatspassthrough;

/**
 * Enhanced passthrough DSP (Beats mic first, phone mic too).
 *
 * Chain: adaptive high-pass / wind cut -> spectral noise suppression
 * (FFT, 50% overlap-add, minima-tracked noise PSD gated by speech
 * presence, decision-directed a-priori-SNR gain in the Ephraim-Malah
 * family with temporal + frequency smoothing) -> stronger de-mud dip
 * (200-400 Hz) + presence/consonant lift (2-7 kHz) baked into per-bin
 * gains -> careful harmonic exciter (adds back brightness the dull
 * Bluetooth call link strips) -> AGC -> adaptive noise gate -> limiter.
 * Tuned for speech clarity on Beats and every other headphone mic;
 * the same chain cleans the phone mic.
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
    private final float[] prevXi;      // decision-directed a-priori SNR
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
    private float speechSnr = 0f; // voice-band signal/noise, for AGC gating
    private float excPrevIn = 0f, excPrevOut = 0f; // harmonic exciter HP state
    private final float excAlpha;

    EnhancedDsp(int sampleRate, int preset, boolean beatsMic, boolean saver) { this(sampleRate, preset, beatsMic, saver, false); }
    EnhancedDsp(int sampleRate, int preset, boolean beatsMic, boolean saver, boolean lowLatency) {
        this.sampleRate = sampleRate;
        this.preset = preset;
        this.beatsMic = beatsMic;
        // Low delay: 128-point FFT (8 ms @16k, ~5 ms @24k; 256 @48k)
        // so cleanup adds almost no delay. Otherwise 512/1024.
        this.fftSize = lowLatency ? (sampleRate >= 44100 ? 256 : 128)
                : sampleRate <= 8000 ? 256
                : (sampleRate >= 44100 && !saver) ? 1024 : 512;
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
        prevXi = new float[fftSize / 2 + 1];
        shapeGain = new float[fftSize / 2 + 1];
        for (int i = 0; i < gainSmooth.length; i++) gainSmooth[i] = 1f;
        outQueue = new float[fftSize * 4];
        excAlpha = (float) Math.exp(-2.0 * Math.PI * 2800.0 / sampleRate);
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
        double demud = preset == 1 ? 0.72 : 0.52;          // 200-400 Hz dip depth
        double presence = preset == 0 ? 1.68 : preset == 1 ? 1.38 : 1.50;
        if (beatsMic) presence *= 1.10; // call link is dull; lift a bit more
        for (int k = 0; k < shapeGain.length; k++) {
            double f = (double) k * sampleRate / fftSize;
            double g = 1.0;
            // High-pass / wind rolloff (2nd-order-ish slope in gain domain)
            g *= (f * f) / (f * f + hpFc * hpFc);
            if (f < 40) g *= f / 40.0;
            // De-mud: gaussian dip centered 300 Hz
            double d = (f - 300.0) / 150.0;
            g *= 1.0 - (1.0 - demud) * Math.exp(-d * d);
            // Presence: broad lift centered 3.2 kHz (vowel clarity)
            double p = (f - 3200.0) / 1500.0;
            g *= 1.0 + (presence - 1.0) * Math.exp(-p * p);
            // Consonant lift centered 5.5 kHz (s/f/t intelligibility),
            // gentler so mSBC hiss does not take over.
            double c = (f - 5500.0) / 1200.0;
            double consonant = preset == 0 ? 1.30 : preset == 1 ? 1.15 : 1.22;
            if (beatsMic) consonant *= 1.06;
            g *= 1.0 + (consonant - 1.0) * Math.exp(-c * c);
            // Tame top: mSBC hiss above ~7 kHz on headphone mic; gentle on phone
            if (f > 7000) g *= beatsMic ? 0.80 : 0.95;
            shapeGain[k] = (float) g;
        }
    }

    private float suppressionAlpha() {
        // Noise over-estimate factor feeding the a-priori SNR estimate.
        return preset == 0 ? 2.6f : preset == 1 ? 1.7f : 3.4f;
    }
    private float gainFloor() {
        return preset == 1 ? 0.12f : 0.035f;
    }
    private float exciterAmount() {
        // Harmonic exciter mix: most on Conversation/headphone mic,
        // least in Room so it stays natural. Kept small vs feedback.
        float base = preset == 0 ? 0.06f : preset == 1 ? 0.025f : 0.04f;
        return beatsMic ? base : base * 0.55f;
    }

    /**
     * Feed {@code n} input samples (float -1..1 in {@code input[0..n)}),
     * write ready output into {@code output}, return output count.
     * {@code userGain} is the UI volume; AGC works underneath it.
     */
    int process(float[] input, int n, float[] output, float userGain) {
        float alpha = (float) Math.exp(-2.0 * Math.PI
                * (preset == 2 ? 160.0 : 60.0) / sampleRate);
        for (int i = 0; i < n; i++) {
            // Gentle time-domain HP first (keeps wind thumps out of FFT)
            float x = input[i];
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
        // Voice-band SNR vs the noise estimate: distinguishes speech
        // from leftover room noise so AGC/gate do not boost the room.
        if (noiseInit) {
            double voiceP = 0, voiceN = 0;
            for (int k = 0; k < bins; k++) {
                double f = (double) k * sampleRate / fftSize;
                if (f >= 300 && f <= 3400) {
                    voiceP += (double) re[k] * re[k] + (double) im[k] * im[k];
                    voiceN += noisePsd[k];
                }
            }
            float snr = voiceN > 1e-12 ? (float) (voiceP / (suppressionAlpha() * voiceN)) : 0f;
            speechSnr += 0.25f * (snr - speechSnr);
        }
        windSmooth += 0.08f * (windRatio - windSmooth);
        boolean windy = windSmooth > 0.55f;

        // Noise PSD: minima tracking. Falls fast toward quieter bins,
        // rises very slowly, and only when the bin looks noise-dominated.
        for (int k = 0; k < bins; k++) {
            float p = re[k] * re[k] + im[k] * im[k];
            if (!noiseInit) {
                noisePsd[k] = p;
            } else if (p < noisePsd[k] * 2.5f) {
                // Noise-like bin: track both ways at the same rate.
                // (Fast-down minima tracking collapses far below the
                // mean and then everything looks like speech; tracking
                // speech bins up would erase the voice.)
                noisePsd[k] += 0.03f * (p - noisePsd[k]);
            }
            // else: speech-dominated bin, hold estimate
        }
        noiseInit = true;

        // Decision-directed gain: a-priori SNR xi is smoothed across
        // frames (Ephraim-Malah family), which suppresses steady noise
        // hard while leaving speech harmonics and onsets intact — much
        // less cloudy/musical than plain spectral subtraction.
        float prevGain = gainSmooth[0];
        for (int k = 0; k < bins; k++) {
            float p = re[k] * re[k] + im[k] * im[k];
            float xiInst = p / (alpha * noisePsd[k] + 1e-12f) - 1f;
            if (xiInst < 0f) xiInst = 0f;
            if (xiInst > 100f) xiInst = 100f;
            float xi = 0.72f * prevXi[k] + 0.28f * xiInst;
            prevXi[k] = xi;
            float g = xi / (1f + xi);
            // Outdoors: blend in extra over-subtraction for wind gusts.
            if (preset == 2) {
                float sub = 1f - alpha * noisePsd[k] / (p + 1e-12f);
                if (sub < floor) sub = floor;
                g = 0.6f * g + 0.4f * Math.min(1f, sub);
            }
            if (g < floor) g = floor;
            if (g > 1f) g = 1f;
            // Extra wind cut below 250 Hz when wind dominates
            double f = (double) k * sampleRate / fftSize;
            if (windy && f < 250) g *= 0.35f;
            // Temporal smoothing (attack faster than release to avoid pumping)
            float coeff = g < gainSmooth[k] ? 0.45f : 0.18f;
            float gs = gainSmooth[k] + coeff * (g - gainSmooth[k]);
            // Frequency smoothing against musical noise
            gs = 0.30f * prevGain + 0.70f * gs;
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
        // Adaptive noise floor for gate. When the frame is not speech,
        // track the actual residual level (otherwise the floor sticks
        // near zero, the gate never closes, and AGC boosts the room).
        if (speechSnr < 1.2f) {
            noiseRms += 0.05f * (hopRms - noiseRms);
        } else if (hopRms < noiseRms) {
            noiseRms += 0.06f * (hopRms - noiseRms);
        } else if (hopRms < noiseRms * 2.5f) {
            noiseRms += 0.02f * (hopRms - noiseRms);
        }
        if (noiseRms < 0.0008f) noiseRms = 0.0008f;

        // Slow AGC toward target RMS, only while speech is present
        rmsSmooth += 0.06f * (hopRms - rmsSmooth);
        float target = preset == 1 ? 0.17f : 0.22f;
        if (speechSnr > 1.3f && rmsSmooth > noiseRms * 2.2f && rmsSmooth > 0.030f) {
            float desired = target / rmsSmooth;
            if (desired > 3.2f) desired = 3.2f;
            if (desired < 0.40f) desired = 0.40f;
            // Faster up than down: quiet talkers come up promptly,
            // loud peaks do not make the level pump.
            float coeff = desired > agcGain ? 0.05f : 0.025f;
            agcGain += coeff * (desired - agcGain);
        } else {
            // No speech: relax AGC toward unity so leftover room noise
            // is not boosted in the quiet after talking.
            agcGain += 0.02f * (1f - agcGain);
        }

        float gateThresh = Math.max(noiseRms * 1.9f, 0.010f);
        float gateFloor = preset == 1 ? 0.18f : 0.05f;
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
            float gCoeff = want > gateGain ? 0.02f : 0.006f; // fast open, steady close
            gateGain += gCoeff * (want - gateGain);
            float y = s * agcGain * gateGain * userGain;
            // Harmonic exciter: soft-saturate a high-passed copy and mix
            // a little back. Generates upper harmonics the dull call
            // link stripped, so voices sound clearer, not just louder.
            // Gated with the voice so it never excites room noise, and
            // kept small to stay clear of feedback squeal.
            float excHp = excAlpha * (excPrevOut + s - excPrevIn);
            excPrevIn = s; excPrevOut = excHp;
            float exc = (float) Math.tanh(1.6 * excHp * agcGain);
            float speechFactor = Math.min(1f, gateEnv / (gateThresh * 1.5f));
            y += exciterAmount() * exc * gateGain * speechFactor * userGain;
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
