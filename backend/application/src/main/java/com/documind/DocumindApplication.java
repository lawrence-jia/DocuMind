package com.documind;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication(scanBasePackages = "com.documind")
public class DocumindApplication {

    public static void main(String[] args) {
        SpringApplication.run(DocumindApplication.class, args);
    }
}
