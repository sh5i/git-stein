package jp.ac.titech.c.se.stein.util;

import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Logs how many commits a phase has processed, at most once per interval. With the total
 * known, it also logs the percentage and the estimated time left. Safe to tick from
 * multiple threads.
 */
@Slf4j
public class Progress {
    private static final long INTERVAL = TimeUnit.SECONDS.toNanos(10);

    private final String phase;

    private final long total;

    private final long start = System.nanoTime();

    private final AtomicLong count = new AtomicLong();

    private final AtomicLong due = new AtomicLong(start + INTERVAL);

    /**
     * Creates a progress of the given phase, of which the total is 0 if unknown.
     */
    public Progress(final String phase, final long total) {
        this.phase = phase;
        this.total = total;
    }

    /**
     * Counts a processed commit, logging the progress if the interval has passed.
     */
    public void tick() {
        final long n = count.incrementAndGet();
        final long now = System.nanoTime();
        final long d = due.get();
        if (now >= d && due.compareAndSet(d, now + INTERVAL)) {
            final double elapsed = (now - start) / 1e9;
            final double rate = n / elapsed;
            if (total > 0) {
                log.info("{}: {}/{} ({}%), {} commits/s, elapsed {}, ETA {}", phase,
                        String.format("%,d", n), String.format("%,d", total),
                        String.format("%.1f", n * 100.0 / total), String.format("%,.0f", rate),
                        format((long) elapsed), format((long) (Math.max(0, total - n) / rate)));
            } else {
                log.info("{}: {}, {} commits/s, elapsed {}", phase,
                        String.format("%,d", n), String.format("%,.0f", rate), format((long) elapsed));
            }
        }
    }

    /**
     * Logs the number of commits processed and the time taken.
     */
    public void finish() {
        log.info("{}: {} commits in {}", phase, String.format("%,d", count.get()),
                format(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start)));
    }

    private static String format(final long seconds) {
        final long h = seconds / 3600, m = seconds / 60 % 60, s = seconds % 60;
        return h > 0 ? String.format("%dh%02dm%02ds", h, m, s)
                : m > 0 ? String.format("%dm%02ds", m, s) : s + "s";
    }
}
