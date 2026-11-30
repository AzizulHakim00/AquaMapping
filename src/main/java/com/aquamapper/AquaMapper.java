package com.aquamapper;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class AquaMapper {
    public static void main(String[] args) {
        SpringApplication.run(AquaMapper.class, args);
    }
}
