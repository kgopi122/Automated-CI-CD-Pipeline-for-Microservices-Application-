package com.platform.cicd;

import com.platform.cicd.config.DotenvLoader;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class Application {

    public static void main(String[] args) {
        // Eagerly load .env file from working directory or parent folders before SpringApplication bootstrap
        DotenvLoader.load();
        SpringApplication.run(Application.class, args);
    }
}

