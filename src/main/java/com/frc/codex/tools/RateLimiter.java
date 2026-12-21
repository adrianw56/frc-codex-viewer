package com.frc.codex.tools;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class RateLimiter
{
	private static final Logger LOG = LoggerFactory.getLogger(RateLimiter.class);
	private static final long MONITOR_WINDOW_MS = 60_000L;
	protected final Queue<Long> monitorTimestamps;
	protected final int rapidRateLimit;
	protected final int rapidRateWindow;
	protected final long requestIntervalMs;
	private long waitUntilMs;

	public RateLimiter(int rapidRateLimit, int rapidRateWindow) {
		this.rapidRateLimit = rapidRateLimit;
		this.rapidRateWindow = rapidRateWindow;
		if (rapidRateLimit > 0 && rapidRateWindow > 0) {
			this.requestIntervalMs = Math.max(1L, (long) Math.ceil((double) rapidRateWindow / rapidRateLimit));
		} else {
			this.requestIntervalMs = 0L;
		}
		this.monitorTimestamps = new ConcurrentLinkedQueue<>();
		waitUntilMs = System.currentTimeMillis();
	}

	public long getRequestIntervalMs() {
		return requestIntervalMs;
	}

	public synchronized void registerTimestamp() {
		long now = System.currentTimeMillis();
		monitorTimestamps.add(now);

		// Remove timestamps older than the monitoring window
		long monitorWindow = Math.max(MONITOR_WINDOW_MS, rapidRateWindow);
		long threshold = now - monitorWindow;
		while (!monitorTimestamps.isEmpty() && monitorTimestamps.peek() < threshold) {
			monitorTimestamps.poll();
		}
		waitUntilMs = now + requestIntervalMs;
	}

	public synchronized void waitForRapidRateLimit() throws InterruptedException {
		long now = System.currentTimeMillis();
		long waitTime = waitUntilMs - now;
		Long oldest = monitorTimestamps.peek();
		int requests = monitorTimestamps.size();
		double seconds = 0;
		double approximateRate = 0;
		if (oldest != null) {
			seconds = (now - oldest) / 1000.0;
			if (seconds > 0) {
				approximateRate = (((double) requests / seconds) + (((double) requests - 1) / seconds)) * 0.5;
			}
		}
		if (waitTime > 0) {
			if (waitTime >= 1000L) {
				LOG.info(
						"Waiting for rapid rate limit: {} ms (requests={},seconds={},requestsPerSecond={})",
						waitTime, requests, String.format("%.2f", seconds), String.format("%.2f", approximateRate)
				);
			} else {
				LOG.debug(
						"Waiting for rapid rate limit: {} ms (requests={},seconds={},requestsPerSecond={})",
						waitTime, requests, String.format("%.2f", seconds), String.format("%.2f", approximateRate)
				);
			}
			Thread.sleep(waitTime);
		}
	}
}
