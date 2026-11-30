package com.convo.audio_watermark.service;

import com.convo.audio_watermark.entity.WatermarkConfig;
import com.convo.audio_watermark.repository.WatermarkConfigRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

/**
 * Issuing a participant's watermark config when two requests race, against
 * the real repository: the losing insert must not fail the request.
 */
@SpringBootTest
class WatermarkConfigServiceTests {

    @Autowired
    private WatermarkConfigService service;

    @MockitoSpyBean
    private WatermarkConfigRepository repository;

    @MockitoBean
    private MeetingParticipantClient participantClient;

    private final String room = "room-" + UUID.randomUUID();
    private final UUID user = UUID.randomUUID();

    @BeforeEach
    void participant() {
        when(participantClient.listParticipants(room)).thenReturn(
                List.of(new MeetingParticipantClient.Participant(user, "User", Instant.now())));
    }

    // The repository is a JDK proxy, so Mockito can't "call the real method"
    // of a spy on it; the spy's default answer delegates to the real
    // repository instead, so stubs that need the real result call that.
    private Answer<Object> realRepository() {
        @SuppressWarnings("unchecked")
        Answer<Object> answer = (Answer<Object>) Mockito.mockingDetails(repository).getMockCreationSettings().getDefaultAnswer();
        return answer;
    }

    @Test
    void simultaneousFirstRequests_ForOneParticipant_BothGetTheSameConfig() throws Exception {
        // Hold both requests after their "not created yet?" lookup until both
        // have looked, so both go on to insert, as two simultaneous first
        // requests (e.g. two tabs) do.
        CyclicBarrier bothLooked = new CyclicBarrier(2);
        AtomicInteger lookups = new AtomicInteger();
        Answer<Object> real = realRepository();
        doAnswer(invocation -> {
            Object result = real.answer(invocation);
            if (lookups.incrementAndGet() <= 2) {
                bothLooked.await(10, TimeUnit.SECONDS);
            }
            return result;
        }).when(repository).findByMeetingCodeAndUserId(any(), any());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<WatermarkConfig> first = pool.submit(() -> service.getOrCreateConfig(room, user.toString(), 48000));
            Future<WatermarkConfig> second = pool.submit(() -> service.getOrCreateConfig(room, user.toString(), 48000));

            String firstSeed = first.get(20, TimeUnit.SECONDS).getSeed();
            String secondSeed = second.get(20, TimeUnit.SECONDS).getSeed();

            assertThat(secondSeed).as("both requests get the one config that was stored").isEqualTo(firstSeed);
            assertThat(repository.findByMeetingCode(room)).hasSize(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void seedAlreadyTaken_IsRetriedWithAFreshSeed() {
        // Another participant's config already holds this seed.
        String takenSeed = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        WatermarkConfig other = new WatermarkConfig();
        other.setMeetingCode("room-" + UUID.randomUUID());
        other.setUserId(UUID.randomUUID());
        other.setSeed(takenSeed);
        other.setAlpha(4.0);
        other.setFrameSize(256);
        other.setAnalysisWindowSize(512);
        other.setNumBands(24);
        other.setCycleSeconds(4.0);
        other.setCreatedAt(LocalDateTime.now());
        repository.saveAndFlush(other);

        // A concurrent issuance picked the same seed after the pre-check, so
        // the first insert really fails on the seed's unique constraint.
        Answer<Object> real = realRepository();
        doAnswer(invocation -> {
            invocation.<WatermarkConfig>getArgument(0).setSeed(takenSeed);
            return real.answer(invocation);
        }).doAnswer(real).when(repository).saveAndFlush(any(WatermarkConfig.class));

        WatermarkConfig config = service.getOrCreateConfig(room, user.toString(), 48000);

        assertThat(config.getSeed()).isNotEqualTo(takenSeed);
        assertThat(repository.findByMeetingCode(room)).hasSize(1);
    }
}
