package com.frc.codex;

import java.net.http.HttpClient;
import java.time.Duration;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;
import software.amazon.awssdk.services.s3.S3Client;

@Configuration
public class AppConfig {
    private static final Duration HTTP_CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration HTTP_READ_TIMEOUT = Duration.ofSeconds(60);

    public static RestTemplate createPooledRestTemplate() {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(HTTP_CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(HTTP_READ_TIMEOUT);
        return new RestTemplate(requestFactory);
    }

    @Bean
    public RestTemplate restTemplate() {
        return createPooledRestTemplate();
    }

    @Bean
    public S3Client s3Client() {
        return S3Client.builder().forcePathStyle(true).build();
    }
}
