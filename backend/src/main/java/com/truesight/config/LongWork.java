package com.truesight.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

/**
 * Keeps background work from using up the database's connections.
 *
 * <p>Reading a report, searching for a name, a second check and judging news each keep one database connection for as
 * long as the SEC or the AI takes to answer, which can be minutes: the connection holds the {@code DatabaseLock} that
 * stops two servers doing the same work. While it waits, each also needs a second connection for a moment, to record
 * the AI call or to save a new company. With nothing limiting them, the analysis, the news check and the earlier
 * reports together could hold every connection in the pool, each waiting for a second one that never comes: every page
 * would then wait 30 seconds and fail.
 *
 * <p>So each such piece of work takes a place here before it opens its transaction, and gives it back when the
 * transaction has ended. There are {@code truesight.work.long-work-at-once} places (4 unless it is set). Each place
 * can use two connections, so keep twice that number at least two below the pool's size
 * ({@code spring.datasource.hikari.maximum-pool-size}), which leaves connections free for people using the website.
 *
 * <p>Places are given in the order they were asked for, so a long analysis cannot keep a news check waiting for ever.
 * Work that already has a place keeps it for anything it calls, and never waits for a second one.
 */
@Component
public class LongWork {

    private final Semaphore places;
    private final ThreadLocal<Boolean> hasPlace = ThreadLocal.withInitial(() -> false);

    public LongWork(@Value("${truesight.work.long-work-at-once:4}") int atOnce) {
        this.places = new Semaphore(Math.max(1, atOnce), true);
    }

    /** Runs {@code work} once a place is free, and gives the place back when it ends, however it ends. */
    public void run(Runnable work) {
        call(() -> {
            work.run();
            return null;
        });
    }

    /** As {@link #run}, returning what {@code work} returns. */
    public <T> T call(Supplier<T> work) {
        if (hasPlace.get()) {
            return work.get();
        }
        places.acquireUninterruptibly();
        hasPlace.set(true);
        try {
            return work.get();
        } finally {
            hasPlace.set(false);
            places.release();
        }
    }

    /** How many places are free now. For tests. */
    int free() {
        return places.availablePermits();
    }
}
