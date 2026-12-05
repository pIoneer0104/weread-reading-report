package com.readingreport;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
@MapperScan("com.readingreport.mapper")
public class ReadingReportApplication {

    public static void main(String[] args) {
        SpringApplication.run(ReadingReportApplication.class, args);
    }
}
