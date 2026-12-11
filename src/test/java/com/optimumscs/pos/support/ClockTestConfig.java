package com.optimumscs.pos.support;

import com.optimumscs.pos.common.locale.SiteLocale;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.time.Clock;

@TestConfiguration
public class ClockTestConfig {
    /** In the business zone, as the app's own clock (ClockConfig), never the machine's: CI runs in UTC. */
    @Bean
    @Primary
    public MutableClock testClock(SiteLocale siteLocale) {
        return new MutableClock(Clock.system(siteLocale.zone()));
    }
}
