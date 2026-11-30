package com.glr.deenwallet.monime;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.UUID;

/**
 * Builds the RestClient used for all Monime API calls: base URL, credentials,
 * timeouts, and an automatic Idempotency-Key on every POST that has none.
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
public class MonimeClientConfig {

    private final MonimeProperties monimeProperties;

    /** Logs only whether each credential is set, so a missing value is visible without exposing anything about it. */
    @PostConstruct
    public void logCredentialStatus() {
        boolean hasAccessToken = monimeProperties.accessToken() != null && !monimeProperties.accessToken().isBlank();
        boolean hasSpaceId = monimeProperties.spaceId() != null && !monimeProperties.spaceId().isBlank();
        boolean hasWebhookSecret = monimeProperties.webhookSecret() != null && !monimeProperties.webhookSecret().isBlank();
        log.info("Monime credentials - accessToken set: {}, spaceId set: {}, webhookSecret set: {}",
                hasAccessToken, hasSpaceId, hasWebhookSecret);
    }

    @Bean
    public RestClient monimeRestClient() {
        // Timeouts are required: without them a hung Monime call would hold a Tomcat thread
        // and a database connection (initiate() holds one) until the app runs out of both.
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofSeconds(15));

        return RestClient.builder()
                .requestFactory(requestFactory)
                .baseUrl(monimeProperties.baseUrl())
                .defaultHeader("Authorization", "Bearer " + monimeProperties.accessToken())
                .defaultHeader("Monime-Space-Id", monimeProperties.spaceId())
                .defaultHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .requestInterceptor((request, body, execution) -> {
                    if (request.getMethod().name().equals("POST")
                            && request.getHeaders().getFirst("Idempotency-Key") == null) {
                        request.getHeaders().add("Idempotency-Key", UUID.randomUUID().toString());
                    }
                    return execution.execute(request, body);
                })
                .build();
    }
}