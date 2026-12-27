package com.tomato;

import java.security.Security;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class TomatoApplication {
    public static void main(String[] args) {
        // Java remembers the address of a name for 30 s, and that a name is unknown for 10 s. After a restart Postgres
        // and Redis may have a new address, so look it up again. Only a new connection asks: this costs nothing.
        Security.setProperty("networkaddress.cache.ttl", "1");
        Security.setProperty("networkaddress.cache.negative.ttl", "1");
        SpringApplication.run(TomatoApplication.class, args);
    }
}
