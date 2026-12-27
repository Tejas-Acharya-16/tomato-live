package com.tomato.config;

import io.lettuce.core.resource.Delay;
import io.netty.resolver.DefaultAddressResolverGroup;
import java.time.Duration;
import org.springframework.boot.autoconfigure.data.redis.ClientResourcesBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * How a server finds Redis again after it was gone. Docker may start Redis with a new address, and a server that
 * keeps trying the old one loses pings and dispatch work, although everybody else can reach Redis.
 */
@Configuration
public class RedisConfig {
    @Bean
    ClientResourcesBuilderCustomizer findRedisAgain() {
        return client -> client
                // Ask Java for the address, see TomatoApplication. The client's own lookup may remember one for 10 minutes.
                .addressResolverGroup(DefaultAddressResolverGroup.INSTANCE)
                // Try every second. By default the client waits longer after each failure, up to 30 s.
                .reconnectDelay(Delay.constant(Duration.ofSeconds(1)));
    }
}
