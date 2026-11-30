package com.convo.audio_watermark;

import com.convo.audio_watermark.dto.WatermarkDetectionResponse;
import com.convo.audio_watermark.service.WatermarkDetectionService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Detection is open to anyone with a meeting code and each one uses every CPU
 * core, so only a couple may run at once; the rest are turned away with 429
 * rather than queued behind them.
 */
@SpringBootTest
@AutoConfigureMockMvc
class DetectionConcurrencyTests {

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private WatermarkDetectionService detectionService;

    private int detect() throws Exception {
        MockMultipartFile audio = new MockMultipartFile("audio", "a.wav", "audio/wav", new byte[] {1, 2, 3});
        return mvc.perform(multipart("/api/audio-watermark/detect").file(audio).param("sessionId", "room"))
                .andReturn().getResponse().getStatus();
    }

    @Test
    void beyondTwoRunningDetections_RequestsGet429_UntilASlotFrees() throws Exception {
        CountDownLatch running = new CountDownLatch(2);
        CountDownLatch finish = new CountDownLatch(1);
        when(detectionService.detect(any(), any())).thenAnswer(invocation -> {
            running.countDown();
            finish.await(10, TimeUnit.SECONDS);
            return new WatermarkDetectionResponse();
        });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> first = pool.submit(this::detect);
            Future<Integer> second = pool.submit(this::detect);
            assertThat(running.await(10, TimeUnit.SECONDS)).as("two detections running").isTrue();

            MockMultipartFile audio = new MockMultipartFile("audio", "a.wav", "audio/wav", new byte[] {1, 2, 3});
            mvc.perform(multipart("/api/audio-watermark/detect").file(audio).param("sessionId", "room"))
                    .andExpect(status().isTooManyRequests())
                    .andExpect(header().exists("Retry-After"))
                    .andExpect(jsonPath("$.error").exists());

            finish.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(200);
            assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(200);
        } finally {
            finish.countDown();
            pool.shutdownNow();
        }

        assertThat(detect()).as("slots are released afterwards").isEqualTo(200);
    }
}
