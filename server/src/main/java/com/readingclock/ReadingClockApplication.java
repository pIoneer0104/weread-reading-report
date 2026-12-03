package com.readingclock;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
@MapperScan("com.readingclock.mapper")
public class ReadingClockApplication {

    public static void main(String[] args) {
        SpringApplication.run(ReadingClockApplication.class, args);
    }
}
