package com.massivemarketmanager.backend.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Periodic housekeeping, e.g. removing expired verification tokens. */
@Configuration
@EnableScheduling
public class SchedulingConfig {
}
