package com.glr.deenwallet.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Turns on @Scheduled methods across the app, for example the transaction expiry scheduler. */
@Configuration
@EnableScheduling
public class SchedulingConfig {
}
