package com.optimumscs.pos.common;

import com.optimumscs.pos.tenancy.context.CustomerContext;
import com.optimumscs.pos.tenancy.routing.CustomerPools;
import com.optimumscs.pos.tenancy.web.CustomerHealthCheck;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Instant;

/**
 * O1: GET /health for the till's online check and clock check. Public, and outside device trust,
 * login protection and request logging. 200 UP when the database answers within 2 seconds,
 * otherwise 503 DOWN; serverTimeUtc is always present. Never cached by the browser or a proxy.
 *
 * <p>T1-2: "the database" is the platform database, and customerPools gives the customer databases'
 * pools as counts only (open, and failing their last connection), read from memory: no customer
 * database is touched and no customer is named.
 * T1-3: that is the answer at the backend's own addresses; at a customer's address it reports that
 * customer's database (CustomerHealthCheck), with no pool counts and no name.
 *
 * <p>AZ-1: GET {@value #LIVE_PATH}, for Container Apps' probes and Front Door's health probe: 200 UP while the process
 * answers, touching no database, so the probes never depend on SQL. Answered at the backend's own addresses only
 * (app.tenancy.platform-hosts; the customer filter gives 404 elsewhere).
 */
@RestController
public class HealthController {
    public static final String LIVE_PATH = "/health/live";

    private final DatabaseHealthCheck databaseHealthCheck;
    private final Clock clock;
    private final CustomerPools customerPools;
    private final CustomerHealthCheck customerHealth;

    public HealthController(DatabaseHealthCheck databaseHealthCheck, Clock clock, CustomerPools customerPools,
                            CustomerHealthCheck customerHealth) {
        this.databaseHealthCheck = databaseHealthCheck;
        this.clock = clock;
        this.customerPools = customerPools;
        this.customerHealth = customerHealth;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record HealthDto(String status, Instant serverTimeUtc, CustomerPoolsDto customerPools) {
    }

    public record CustomerPoolsDto(int open, int failing) {
    }

    /** AZ-1: liveness: the process answers; no database is asked. */
    @GetMapping(LIVE_PATH)
    public ResponseEntity<HealthDto> live() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new HealthDto("UP", clock.instant(), null));
    }

    @GetMapping("/health")
    public ResponseEntity<HealthDto> health() {
        var customer = CustomerContext.current();
        if (customer.isPresent()) {
            var customerUp = customerHealth.databaseUp(customer.get());
            return ResponseEntity.status(customerUp ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
                    .cacheControl(CacheControl.noStore())
                    .body(new HealthDto(customerUp ? "UP" : "DOWN", clock.instant(), null));
        }
        var up = databaseHealthCheck.databaseUp();
        var state = customerPools.state();
        var poolsDto = new CustomerPoolsDto(state.open(), state.failing());
        return ResponseEntity.status(up ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
                .cacheControl(CacheControl.noStore())
                .body(new HealthDto(up ? "UP" : "DOWN", clock.instant(), poolsDto));
    }
}
