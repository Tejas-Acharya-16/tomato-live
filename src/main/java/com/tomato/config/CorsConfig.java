package com.tomato.config;

import java.util.List;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

/** Any website may call the API. That is safe because there are no cookies: a caller needs a token. */
@Configuration
public class CorsConfig {
    @Bean
    FilterRegistrationBean<CorsFilter> cors() {
        var rules = new CorsConfiguration();
        rules.setAllowedOrigins(List.of("*"));
        rules.setAllowedMethods(List.of("GET", "POST"));
        rules.setAllowedHeaders(List.of("*"));
        var source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", rules);
        var filter = new FilterRegistrationBean<>(new CorsFilter(source));
        filter.setOrder(Ordered.HIGHEST_PRECEDENCE + 1); // before the token check: a browser's preflight has no token
        return filter;
    }
}
