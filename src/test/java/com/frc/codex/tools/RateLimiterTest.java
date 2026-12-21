package com.frc.codex.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class RateLimiterTest {

	@Test
	void computesPerRequestIntervalFromLimitAndWindow() {
		RateLimiter limiter = new RateLimiter(20, 10_000);
		assertEquals(500L, limiter.getRequestIntervalMs());
	}

	@Test
	void roundsUpSubMillisecondFractionalIntervals() {
		RateLimiter limiter = new RateLimiter(3, 1_000);
		assertEquals(334L, limiter.getRequestIntervalMs());
	}

	@Test
	void zeroLimitOrWindowDisablesWait() {
		assertEquals(0L, new RateLimiter(0, 10_000).getRequestIntervalMs());
		assertEquals(0L, new RateLimiter(20, 0).getRequestIntervalMs());
	}

	@Test
	void waitsOnlyPerRequestIntervalNotFullWindow() throws Exception {
		// 20 requests per 1000ms => 50ms per request (not 1000ms)
		RateLimiter limiter = new RateLimiter(20, 1_000);
		limiter.registerTimestamp();
		long start = System.currentTimeMillis();
		limiter.waitForRapidRateLimit();
		long elapsed = System.currentTimeMillis() - start;

		assertTrue(elapsed >= 35L, "Expected at least ~50ms wait, got " + elapsed + "ms");
		assertTrue(elapsed < 500L, "Expected much less than full 1000ms window, got " + elapsed + "ms");
	}
}
