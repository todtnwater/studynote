package com.todtnwater.studynote.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public record AppProperties(
        String storageDir,
        String workerKey,
        boolean signupEnabled,
        Recording recording,
        Job job) {

    public record Recording(int maxHours, int chunkMinutes, int staleMinutes) {
    }

    public record Job(int leaseMinutes, int maxAttempts) {
    }
}
