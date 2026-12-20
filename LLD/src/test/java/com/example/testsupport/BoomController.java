package com.example.testsupport;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * An endpoint with a bug, to check what a 500 looks like and what gets logged.
 * Lives OUTSIDE com.example.wallet on purpose so component scanning never finds it; it is
 * registered only as a @Bean in TestDoubles, so the mapping exists exactly once.
 */
@RestController
public class BoomController {

    public static final String FAKE_JWT = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiI0MiJ9.c2lnbmF0dXJlLW5vdC1yZWFs";
    public static final String FAKE_PAN = "ABCDE1234F";

    @GetMapping("/test/boom")
    String boom() {
        throw new IllegalStateException("bug while handling token " + FAKE_JWT + " pan " + FAKE_PAN);
    }
}
