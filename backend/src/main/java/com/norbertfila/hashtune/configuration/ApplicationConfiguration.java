package com.norbertfila.hashtune.configuration;

import com.norbertfila.hashtune.security.AuthenticatedIdentityResolver;
import com.norbertfila.hashtune.security.RateLimitInterceptor;
import com.norbertfila.hashtune.security.RequestRateLimiter;
import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.web.client.RestClient;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

@Configuration
@EnableScheduling
@EnableConfigurationProperties({
    StorageProperties.class,
    AudioProperties.class,
    AudioSafetyProperties.class,
    IndexingProperties.class,
    MtgJamendoSeedProperties.class,
    RateLimitProperties.class,
    IdentityProviderProperties.class
})
public class ApplicationConfiguration implements WebMvcConfigurer {
    private final RequestRateLimiter requestRateLimiter;
    private final AuthenticatedIdentityResolver identityResolver;

    @Bean
    io.micrometer.observation.ObservationPredicate operationalObservations() {
        return (name, context) -> !name.equals("tasks.scheduled.execution")
                && !name.startsWith("spring.security.")
                && !(context
                                instanceof
                                org.springframework.http.server.observation.ServerRequestObservationContext request
                        && request.getCarrier().getRequestURI().startsWith("/actuator/"));
    }

    public ApplicationConfiguration(
            RequestRateLimiter requestRateLimiter, AuthenticatedIdentityResolver identityResolver) {
        this.requestRateLimiter = requestRateLimiter;
        this.identityResolver = identityResolver;
    }

    @Bean
    S3Client s3Client(StorageProperties properties) {
        return S3Client.builder()
                .endpointOverride(URI.create(properties.getEndpoint()))
                .region(Region.US_EAST_1)
                .forcePathStyle(true)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(properties.getAccessKey(), properties.getSecretKey())))
                .build();
    }

    @Bean
    RestClient deezerClient(io.micrometer.observation.ObservationRegistry observations) {
        return RestClient.builder()
                .observationRegistry(observations)
                .baseUrl("https://api.deezer.com")
                .build();
    }

    @Bean
    Executor indexingExecutor(@Value("${app.indexing.workers:4}") int workers) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        if (workers < 1) throw new IllegalArgumentException("app.indexing.workers must be positive");
        executor.setCorePoolSize(workers);
        executor.setMaxPoolSize(workers);
        executor.setQueueCapacity(0);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setThreadNamePrefix("indexing-");
        executor.setTaskDecorator(new org.springframework.core.task.support.ContextPropagatingTaskDecorator());
        executor.initialize();
        return executor;
    }

    @Bean
    Executor artistImageExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(50);
        executor.setThreadNamePrefix("artist-images-");
        executor.initialize();
        return executor;
    }

    @Bean
    CorsFilter corsFilter(@Value("${app.web.allowed-origin:http://localhost:3000}") String allowedOrigin) {
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(
                Arrays.stream(allowedOrigin.split(",")).map(String::trim).toList());
        configuration.setAllowedMethods(List.of("GET", "POST", "PATCH", "DELETE", "OPTIONS"));
        configuration.setAllowedHeaders(List.of("*"));
        configuration.setAllowCredentials(true);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", configuration);
        return new CorsFilter(source);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new RateLimitInterceptor(requestRateLimiter, identityResolver))
                .addPathPatterns("/api/**");
    }
}
