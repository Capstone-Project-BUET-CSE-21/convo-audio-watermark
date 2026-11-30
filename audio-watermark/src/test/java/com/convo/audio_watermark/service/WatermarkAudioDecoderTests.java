package com.convo.audio_watermark.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The decoder's limits: a hung ffmpeg is stopped at the timeout, and only
 * the first maxDecodedSeconds of a recording are decoded on either path.
 * Uses the real ffmpeg (the service won't start without it) except where a
 * stand-in is needed to hang.
 */
class WatermarkAudioDecoderTests {

    private static final int RATE = 48000;

    @TempDir
    Path tempDir;

    /** A mono 16-bit WAV of low-level noise, so ffmpeg has real audio to decode. */
    private static byte[] wav(double seconds) throws IOException {
        int frames = (int) (seconds * RATE);
        byte[] pcm = new byte[frames * 2];
        java.util.Random random = new java.util.Random(7);
        for (int i = 0; i < frames; i++) {
            short s = (short) (random.nextGaussian() * 1000);
            pcm[2 * i] = (byte) s;
            pcm[2 * i + 1] = (byte) (s >> 8);
        }
        AudioFormat format = new AudioFormat(RATE, 16, 1, true, false);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        AudioSystem.write(new AudioInputStream(new ByteArrayInputStream(pcm), format, frames),
                AudioFileFormat.Type.WAVE, out);
        return out.toByteArray();
    }

    @Test
    void ffmpegThatHangs_IsStoppedAtTheTimeout() throws Exception {
        Path hangingFfmpeg = tempDir.resolve("ffmpeg");
        Files.writeString(hangingFfmpeg, "#!/bin/sh\nexec sleep 30\n");
        hangingFfmpeg.toFile().setExecutable(true);
        WatermarkAudioDecoder decoder = new WatermarkAudioDecoder(hangingFfmpeg.toString(), Duration.ofSeconds(1), 600);

        long start = System.nanoTime();
        IOException e = assertThrows(IOException.class, () -> decoder.decodeAtRate(wav(0.1), "x.mp3", RATE));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(e.getMessage()).contains("timed out");
        assertThat(elapsedMs).as("returns at the 1 s timeout, not after ffmpeg's 30 s").isLessThan(10_000);
    }

    @Test
    void wavLongerThanTheCap_IsTruncated() throws Exception {
        WatermarkAudioDecoder decoder = new WatermarkAudioDecoder("ffmpeg", Duration.ofSeconds(60), 1);

        WatermarkAudioDecoder.DecodedAudio decoded = decoder.decode(wav(3), "x.wav");

        assertThat(decoded.samples).hasSize(RATE);
        assertThat(decoded.truncated).isTrue();
    }

    @Test
    void ffmpegPathAlsoStopsAtTheCap() throws Exception {
        WatermarkAudioDecoder decoder = new WatermarkAudioDecoder("ffmpeg", Duration.ofSeconds(60), 1);

        WatermarkAudioDecoder.DecodedAudio decoded = decoder.decodeAtRate(wav(3), "x.wav", RATE);

        assertThat(decoded.samples.length).isBetween(RATE - RATE / 100, RATE + RATE / 100);
        assertThat(decoded.truncated).isTrue();
    }

    @Test
    void recordingShorterThanTheCap_IsDecodedWhole() throws Exception {
        WatermarkAudioDecoder decoder = new WatermarkAudioDecoder("ffmpeg", Duration.ofSeconds(60), 10);

        WatermarkAudioDecoder.DecodedAudio decoded = decoder.decode(wav(3), "x.wav");

        assertThat(decoded.samples).hasSize(3 * RATE);
        assertThat(decoded.truncated).isFalse();
    }

    @Test
    void undecodableInput_FailsWithFfmpegsReason() throws Exception {
        WatermarkAudioDecoder decoder = new WatermarkAudioDecoder("ffmpeg", Duration.ofSeconds(60), 600);

        IOException e = assertThrows(IOException.class,
                () -> decoder.decode("definitely not audio".getBytes(), "x.mp3"));

        assertThat(e.getMessage()).contains("exit=");
    }
}
