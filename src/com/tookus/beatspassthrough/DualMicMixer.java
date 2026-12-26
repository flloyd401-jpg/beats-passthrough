package com.tookus.beatspassthrough;

/**
 * Dual-mic blend: headphone mic (primary) + phone mic (secondary),
 * time-aligned and confidence-weighted.
 *
 * Honest hardware note: a Bluetooth headset sends ONE mono mix over the
 * call link — if the headphones have several mics, the headset itself
 * already combined them before sending. Android never sees the separate
 * headphone mics, so no app can combine those individually. What CAN be
 * combined is that headphone mix plus the phone's own microphone, which
 * hears the room from a second position with full bandwidth.
 *
 * The headphone signal arrives late (Bluetooth uplink delay) compared
 * with the phone mic, so the phone signal is delayed by an offset found
 * with normalized cross-correlation between the recent primary audio and
 * the secondary history. The blend weight follows the correlation
 * confidence: strong match -> up to ~40% phone mic; weak/no match ->
 * little or none, so a bad alignment never smears the sound. Both
 * sources are RMS-normalized slowly so neither dominates just for being
 * louder, and the secondary is high-passed (phone handling rumble).
 *
 * No Android dependencies: desktop-testable. All buffers preallocated;
 * correlation runs at most once per {@code estimateEverySamples} and is
 * cheaper in Battery Saver (longer interval, coarser lag step).
 */
final class DualMicMixer {
    private final int sampleRate;
    private final int maxDelaySamples;     // search phone-mic delay 0..this
    private final int corrWindow;          // primary samples per estimate
    private final int estimateEvery;       // primary samples between estimates
    private final int lagStep;             // coarse lag step, refined after

    // Secondary (phone mic) ring history, written by its capture thread.
    private final float[] secRing;
    private volatile long secWritten = 0;  // total secondary samples offered
    private final Object secLock = new Object();

    // Primary history for correlation (main audio thread only).
    private final float[] primHist;
    private int primHistFill = 0;

    private int delaySamples = -1;         // -1 = not estimated yet
    private float confidence = 0f;         // 0..1 correlation at best lag
    private float blend = 0f;              // current secondary weight 0..0.4
    private long samplesSinceEstimate = 0;
    private long primTotal = 0;

    // Slow RMS tracking for level matching.
    private float primRms = 0.02f, secRms = 0.02f;
    private float secHpPrevIn = 0f, secHpPrevOut = 0f;
    private final float secHpAlpha;

    DualMicMixer(int sampleRate, boolean saver) {
        this.sampleRate = sampleRate;
        // Bluetooth uplink + acoustic differences: search up to 220 ms.
        this.maxDelaySamples = (int) (sampleRate * 0.220);
        this.corrWindow = sampleRate <= 8000 ? 1024 : 2048;   // 128 ms @16k
        this.estimateEvery = saver ? sampleRate : sampleRate / 2;
        this.lagStep = saver ? 8 : 4;
        secRing = new float[maxDelaySamples + corrWindow + sampleRate / 2];
        primHist = new float[corrWindow];
        secHpAlpha = (float) Math.exp(-2.0 * Math.PI * 120.0 / sampleRate);
    }

    /** Phone-mic capture thread feeds samples here (float -1..1). */
    void offerSecondary(float[] samples, int n) {
        synchronized (secLock) {
            for (int i = 0; i < n; i++) {
                // High-pass: kill phone handling / pocket rumble before blend.
                float x = samples[i];
                float hp = secHpAlpha * (secHpPrevOut + x - secHpPrevIn);
                secHpPrevIn = x; secHpPrevOut = hp;
                secRing[(int) (secWritten % secRing.length)] = hp;
                secWritten++;
                secRms += 0.0005f * (Math.abs(hp) * 1.25f - secRms);
            }
        }
    }

    boolean secondaryFlowing() { return secWritten > sampleRate / 4; }
    int delayMs() {
        return delaySamples < 0 ? -1
                : (int) Math.round(1000.0 * delaySamples / sampleRate);
    }
    float confidence() { return confidence; }
    float blendWeight() { return blend; }

    /**
     * Mix secondary into {@code primary[0..n)} in place. Primary is the
     * headphone-mic chunk being played now; the matching phone-mic audio
     * was captured {@code delaySamples} earlier in secondary time, but
     * the secondary capture clock runs ahead of the delayed primary by
     * roughly that same offset, so we read the secondary ring back from
     * its newest sample by (delay + chunk alignment). Correlation finds
     * the read-back offset directly, which absorbs clock drift between
     * estimates.
     */
    void mix(float[] primary, int n) {
        // Track primary RMS + history for correlation.
        double sumSq = 0;
        for (int i = 0; i < n; i++) sumSq += (double) primary[i] * primary[i];
        float chunkRms = (float) Math.sqrt(sumSq / Math.max(1, n));
        primRms += 0.05f * (chunkRms - primRms);
        if (n >= corrWindow) {
            System.arraycopy(primary, n - corrWindow, primHist, 0, corrWindow);
            primHistFill = corrWindow;
        } else {
            int keep = Math.min(primHistFill, corrWindow - n);
            System.arraycopy(primHist, primHistFill - keep, primHist, 0, keep);
            System.arraycopy(primary, 0, primHist, keep, n);
            primHistFill = keep + n;
        }
        primTotal += n;
        samplesSinceEstimate += n;

        if (samplesSinceEstimate >= estimateEvery
                && primHistFill >= corrWindow && secondaryFlowing()) {
            samplesSinceEstimate = 0;
            estimateDelay();
        }

        // Target blend from confidence: below 0.35 correlation the phone
        // mic adds smear, not clarity, so fade it (almost) out.
        float target = confidence < 0.45f ? 0f
                : Math.min(0.25f, (confidence - 0.45f) * 0.6f);
        blend += 0.08f * (target - blend); // smooth, no zipper noise
        if (blend < 0.01f || delaySamples < 0) return;

        float levelMatch = primRms / Math.max(0.004f, secRms);
        if (levelMatch > 3f) levelMatch = 3f;
        if (levelMatch < 0.33f) levelMatch = 0.33f;
        float wSec = blend * levelMatch;
        float wPrim = 1f - blend * 0.7f; // keep headphone mic dominant
        synchronized (secLock) {
            long newest = secWritten;
            // Secondary sample matching primary[i]: the primary chunk
            // ends "now"; its audio left the room delaySamples ago in
            // secondary-clock terms, and primary[i] is (n-1-i) older.
            for (int i = 0; i < n; i++) {
                long idx = newest - 1 - delaySamples - (n - 1 - i);
                if (idx < 0 || newest - idx > secRing.length) continue;
                float s = secRing[(int) (idx % secRing.length)];
                primary[i] = primary[i] * wPrim + s * wSec;
            }
        }
    }

    /**
     * Normalized cross-correlation on block-averaged (decimated x4)
     * audio: primary history against secondary history at read-back
     * lags 0..maxDelay. Decimation kills the sample-to-sample noise
     * that makes raw/differenced correlation unreliable on a Bluetooth
     * call link, while 0.25 ms lag resolution is plenty for a blend.
     * Best lag = delaySamples, peak = confidence.
     */
    private void estimateDelay() {
        final int dec = sampleRate <= 8000 ? 2 : 4;
        float[] sec;
        synchronized (secLock) {
            long newest = secWritten;
            int need = maxDelaySamples + corrWindow;
            if (newest < need) return;
            sec = new float[need];
            for (int i = 0; i < need; i++) {
                long idx = newest - need + i;
                sec[i] = secRing[(int) (idx % secRing.length)];
            }
        }
        int pw = corrWindow / dec;
        float[] primD = new float[pw];
        double primMean = 0;
        for (int i = 0; i < pw; i++) {
            float acc = 0;
            for (int j = 0; j < dec; j++) acc += primHist[i * dec + j];
            primD[i] = acc / dec;
            primMean += primD[i];
        }
        primMean /= pw;
        double primEnergy = 0;
        for (int i = 0; i < pw; i++) {
            primD[i] -= (float) primMean;
            primEnergy += (double) primD[i] * primD[i];
        }
        if (primEnergy < pw * 0.000064) return; // silence: keep previous estimate

        int secDlen = sec.length / dec;
        float[] secD = new float[secDlen];
        for (int i = 0; i < secDlen; i++) {
            float acc = 0;
            for (int j = 0; j < dec; j++) acc += sec[i * dec + j];
            secD[i] = acc / dec;
        }
        int maxLagD = maxDelaySamples / dec;
        int stepD = Math.max(1, lagStep / dec);
        int bestLagD = -1;
        double bestCorr = 0;
        for (int pass = 0; pass < 2; pass++) {
            int from = pass == 0 ? 0 : Math.max(0, bestLagD - stepD);
            int to = pass == 0 ? maxLagD : Math.min(maxLagD, bestLagD + stepD);
            int step = pass == 0 ? stepD : 1;
            for (int lagD = from; lagD <= to; lagD += step) {
                int start = secDlen - pw - lagD;
                if (start < 0) continue;
                double cross = 0, secEnergy = 0, secMean = 0;
                for (int i = 0; i < pw; i++) secMean += secD[start + i];
                secMean /= pw;
                for (int i = 0; i < pw; i++) {
                    double sd = secD[start + i] - secMean;
                    cross += primD[i] * sd;
                    secEnergy += sd * sd;
                }
                if (secEnergy < 1e-7) continue;
                double corr = cross / Math.sqrt(primEnergy * secEnergy);
                if (corr > bestCorr) { bestCorr = corr; bestLagD = lagD; }
            }
            if (bestLagD < 0) return;
        }
        if (bestCorr < 0.30) {
            // Weak match (silence, one mic covered, uncorrelated noise):
            // keep the last good delay, just fade confidence slowly.
            confidence *= 0.7f;
            return;
        }
        int bestLag = bestLagD * dec;
        if (delaySamples < 0 || Math.abs(bestLag - delaySamples) > sampleRate / 20) {
            delaySamples = bestLag;
        } else {
            delaySamples += (bestLag - delaySamples) / 4;
        }
        confidence = (float) Math.max(0, Math.min(1, bestCorr));
    }
}
