package com.java.yincools;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.TimeZone;

@SpringBootApplication
public class YincoolsApplication {

    public static void main(String[] args) {
        // The shop runs on Lagos time; the server (Docker) defaults to UTC.
        // Every LocalDate.now() in the app -- job/quote dates, "today" on the
        // cost check -- should agree on when a day starts and ends.
        String zone = System.getenv().getOrDefault("APP_ZONE", "Africa/Lagos");
        TimeZone.setDefault(TimeZone.getTimeZone(zone));
        SpringApplication.run(YincoolsApplication.class, args);
    }

}
