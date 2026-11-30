package com.convo.audio_watermark.service;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The frequency-domain stage-1 score (WatermarkDsp.scoreSpectral) against
 * the exact time-domain score it stands in for (scoreWithAnalysis), and the
 * detector's pseudo-noise generator against the browser embedder's.
 */
class WatermarkDspTests {

    private static final int HOP = 256, N = 512, BANDS = 24, HOPS_PER_CYCLE = 750, FRAMES = 160;
    private static final double MARGIN = Math.pow(10.0, 4.0 / 20.0);

    @Test
    void pseudoNoiseDrawsMatchTheBrowserEmbedder() {
        // Produced by _hashString, _stateAfterDraws and _createMulberry32 in convo-frontend's
        // public/audio-watermark/audio-processor.worklet.js, as 32-bit integers (draw * 2^32).
        // Draws 1 and 3 from the seed, and 1, 2, 3, 5 and 7 from the last frame of the
        // cycle, are ones where the sum in mulberry32 carries past 32 bits.
        long seedState = WatermarkDsp.hashString("TEST01");
        assertThat(seedState).isEqualTo(3504333702L);
        assertDraws(seedState,
                1379137093L, 3149470587L, 2482404334L, 2373882901L,
                2908635935L, 398478249L, 596979164L, 2053746222L);

        long lastFrameState = WatermarkDsp.stateAfterDraws(seedState, 749L * N);
        assertThat(lastFrameState).isEqualTo(948143494L);
        assertDraws(lastFrameState,
                1727333664L, 1998138542L, 2841518540L, 1806707379L,
                686661093L, 2065116202L, 2596430545L, 746693596L);
    }

    private static void assertDraws(long initialState, long... expected) {
        long[] state = {initialState};
        for (int i = 0; i < expected.length; i++) {
            assertThat(WatermarkDsp.mulberry32Next(state) * 4294967296.0)
                    .as("draw %d", i)
                    .isEqualTo((double) expected[i]);
        }
    }

    @Test
    void spectralScoreRanksCandidatesLikeTheExactScore() {
        float[] window = WatermarkDsp.hannWindow(N);
        int[] binToBand = WatermarkDsp.buildBinToBandMap(N, 48000f, BANDS);
        WatermarkDsp.PnSpectra pn = WatermarkDsp.buildPnSpectra(WatermarkDsp.hashString("TEST01"), HOPS_PER_CYCLE, N);

        // Host audio: coloured noise; then hide this seed's watermark in it at cyclePos 321.
        Random rnd = new Random(7);
        float[] audio = new float[(FRAMES + 2) * HOP + N];
        double lp = 0;
        for (int i = 0; i < audio.length; i++) {
            lp = 0.9 * lp + 0.1 * rnd.nextGaussian();
            audio[i] = (float) (0.2 * lp);
        }
        int trueCyclePos = 321;
        WatermarkDsp.FrameAnalysis hostAnalysis = WatermarkDsp.analyzeAudioFrames(
                audio, 0, HOP, N, BANDS, window, binToBand, FRAMES);
        double[] watermark = new double[FRAMES * HOP + N];
        WatermarkDsp.synthesizeRecon(hostAnalysis, pn, trueCyclePos, HOPS_PER_CYCLE, HOP, N, window, binToBand,
                MARGIN, FRAMES, new double[N], new double[N], watermark);
        for (int i = 0; i < watermark.length && i < audio.length; i++) audio[i] += (float) watermark[i];

        WatermarkDsp.FrameAnalysis analysis = WatermarkDsp.analyzeAudioFrames(
                audio, 0, HOP, N, BANDS, window, binToBand, FRAMES);
        WatermarkDsp.SpectralFrames spectral = WatermarkDsp.buildSpectralFrames(
                audio, 0, analysis, FRAMES, HOP, N, window, binToBand);
        double[] pnRe = new double[N], pnIm = new double[N], recon = new double[FRAMES * HOP + N];

        double[] exact = new double[HOPS_PER_CYCLE], fast = new double[HOPS_PER_CYCLE];
        int exactBest = 0, fastBest = 0;
        for (int c = 0; c < HOPS_PER_CYCLE; c++) {
            exact[c] = WatermarkDsp.scoreWithAnalysis(audio, 0, analysis, pn, c, HOPS_PER_CYCLE, HOP, N, BANDS,
                    window, binToBand, MARGIN, FRAMES, pnRe, pnIm, recon);
            fast[c] = WatermarkDsp.scoreSpectral(spectral, pn, c, HOPS_PER_CYCLE, MARGIN);
            if (exact[c] > exact[exactBest]) exactBest = c;
            if (fast[c] > fast[fastBest]) fastBest = c;
        }

        assertThat(exactBest).isEqualTo(trueCyclePos);
        assertThat(fastBest).isEqualTo(trueCyclePos);
        assertThat(fast[trueCyclePos]).isCloseTo(exact[trueCyclePos], org.assertj.core.data.Percentage.withPercentage(10));
        assertThat(pearson(exact, fast)).isGreaterThan(0.95);
    }

    @Test
    void frameTermsFromTheThirdFrameOnDontDependOnWhereTheWindowStarts() {
        // What lets lock windows share stage-1 work (WatermarkSearchEngine.Stage1Cache).
        float[] window = WatermarkDsp.hannWindow(N);
        int[] binToBand = WatermarkDsp.buildBinToBandMap(N, 48000f, BANDS);
        WatermarkDsp.PnSpectra pn = WatermarkDsp.buildPnSpectra(WatermarkDsp.hashString("TEST01"), HOPS_PER_CYCLE, N);
        float[] audio = colouredNoise(24000 + FRAMES * HOP + N, 11);

        // Window A from the start at phase 192; window B cropped 0.5s in (93.75 hops), as the
        // service crops, at phase 0 — so B's frame f is A's frame 93 + f.
        WatermarkDsp.SpectralFrames a = spectralFrames(audio, 192, window, binToBand);
        WatermarkDsp.SpectralFrames b = spectralFrames(
                java.util.Arrays.copyOfRange(audio, 24000, audio.length), 0, window, binToBand);

        for (int f = 2; f < FRAMES - 93; f++) {
            for (int cp : new int[] {0, 1, 374, 749}) {
                assertThat(WatermarkDsp.spectralFrameTerm(b, pn, f, cp, HOPS_PER_CYCLE, MARGIN))
                        .isEqualTo(WatermarkDsp.spectralFrameTerm(a, pn, 93 + f, cp, HOPS_PER_CYCLE, MARGIN));
            }
        }
        // Frame 1 still carries the warm-up, which is why it's never shared.
        assertThat(WatermarkDsp.spectralFrameTerm(b, pn, 1, 5, HOPS_PER_CYCLE, MARGIN))
                .isNotEqualTo(WatermarkDsp.spectralFrameTerm(a, pn, 94, 5, HOPS_PER_CYCLE, MARGIN));
    }

    private static WatermarkDsp.SpectralFrames spectralFrames(float[] audio, int phase, float[] window, int[] binToBand) {
        WatermarkDsp.FrameAnalysis analysis = WatermarkDsp.analyzeAudioFrames(
                audio, phase, HOP, N, BANDS, window, binToBand, FRAMES);
        return WatermarkDsp.buildSpectralFrames(audio, phase, analysis, FRAMES, HOP, N, window, binToBand);
    }

    static float[] colouredNoise(int length, long seed) {
        Random rnd = new Random(seed);
        float[] audio = new float[length];
        double lp = 0;
        for (int i = 0; i < audio.length; i++) {
            lp = 0.9 * lp + 0.1 * rnd.nextGaussian();
            audio[i] = (float) (0.2 * lp);
        }
        return audio;
    }

    private static double pearson(double[] a, double[] b) {
        double ma = 0, mb = 0;
        for (int i = 0; i < a.length; i++) { ma += a[i]; mb += b[i]; }
        ma /= a.length; mb /= b.length;
        double sab = 0, saa = 0, sbb = 0;
        for (int i = 0; i < a.length; i++) {
            sab += (a[i] - ma) * (b[i] - mb); saa += (a[i] - ma) * (a[i] - ma); sbb += (b[i] - mb) * (b[i] - mb);
        }
        return sab / Math.sqrt(saa * sbb);
    }
}
