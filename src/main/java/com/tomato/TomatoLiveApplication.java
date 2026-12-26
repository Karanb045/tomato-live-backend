package com.tomato;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import com.tomato.shared.ratelimit.RateLimitProperties;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(RateLimitProperties.class)
public class TomatoLiveApplication {
    public static void main(String[] args) {
        SpringApplication.run(TomatoLiveApplication.class, args);
    }
}
