package com.convo.audio_watermark;

import com.convo.audio_watermark.service.MeetingParticipantClient;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * Real server on a random port, not MockMvc. When a controller rejects a
 * request, Tomcat forwards it to /error to render the response, and that
 * forward passes through Spring Security again; MockMvc never makes it, so
 * only a real server shows whether clients receive the intended status.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ErrorStatusOverHttpTests {

    // Must match app.jwt.secret in src/test/resources/application.properties.
    private static final String SECRET = "test-only-secret-key-at-least-32-bytes-long";
    private static final String ROOM = "http-status-room";
    private static final UUID MEMBER = UUID.randomUUID();
    private static final UUID OUTSIDER = UUID.randomUUID();

    @LocalServerPort
    private int port;

    @MockitoBean
    private MeetingParticipantClient participantClient;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void stubParticipants() {
        when(participantClient.listParticipants(ROOM)).thenReturn(
                List.of(new MeetingParticipantClient.Participant(MEMBER, "Member", Instant.now())));
    }

    private int getConfig(String query, UUID caller) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/api/audio-watermark/config?" + query));
        if (caller != null) {
            request.header("Authorization", bearer(caller));
        }
        return http.send(request.GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    @Test
    void configForSomeoneElsesUserIdIs403() throws Exception {
        assertThat(getConfig("roomId=" + ROOM + "&userId=" + OUTSIDER, MEMBER)).isEqualTo(403);
    }

    @Test
    void configForNonParticipantIs404() throws Exception {
        assertThat(getConfig("roomId=" + ROOM, OUTSIDER)).isEqualTo(404);
    }

    @Test
    void configWithOutOfRangeSampleRateIs400() throws Exception {
        assertThat(getConfig("roomId=" + ROOM + "&sampleRate=12", MEMBER)).isEqualTo(400);
    }

    @Test
    void configWithoutTokenStaysAt401() throws Exception {
        assertThat(getConfig("roomId=" + ROOM, null)).isEqualTo(401);
    }

    private static String bearer(UUID userId) {
        Instant now = Instant.now();
        String jwt = Jwts.builder()
                .subject("someone@example.com")
                .claim("uid", userId.toString())
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(300)))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)))
                .compact();
        return "Bearer " + jwt;
    }
}
