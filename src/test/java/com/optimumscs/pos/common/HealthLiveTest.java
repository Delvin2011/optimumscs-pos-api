package com.optimumscs.pos.common;

import com.optimumscs.pos.tenancy.routing.CustomerPools;
import com.optimumscs.pos.tenancy.web.CustomerHealthCheck;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * AZ-1: GET /health/live answers 200 UP with the server time and touches nothing else: not the platform database, not a
 * customer's, not the pools; so the probes never depend on SQL. Never cached.
 */
class HealthLiveTest {

    @Test
    void live_isUp_andAsksNoDatabase() {
        var database = mock(DatabaseHealthCheck.class);
        var pools = mock(CustomerPools.class);
        var customers = mock(CustomerHealthCheck.class);
        var now = Instant.parse("2026-12-09T08:00:00Z");
        var controller = new HealthController(database, Clock.fixed(now, ZoneOffset.UTC), pools, customers);

        var response = controller.live();

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(response.getBody()).isEqualTo(new HealthController.HealthDto("UP", now, null));
        verifyNoInteractions(database, pools, customers);
    }
}
