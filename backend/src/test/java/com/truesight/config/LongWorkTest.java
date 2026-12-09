package com.truesight.config;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The limit on background work that holds a database connection while it waits for the SEC or the AI. */
class LongWorkTest {

    @Test
    void neverRunsMoreAtOnceThanItHasPlaces() throws Exception {
        LongWork longWork = new LongWork(2);
        AtomicInteger running = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        CountDownLatch twoStarted = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(6);
        try {
            List<Future<?>> all = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                all.add(workers.submit(() -> longWork.run(() -> {
                    most.accumulateAndGet(running.incrementAndGet(), Math::max);
                    twoStarted.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    } finally {
                        running.decrementAndGet();
                    }
                })));
            }
            assertThat(twoStarted.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(longWork.free()).isZero();
            release.countDown();
            for (Future<?> one : all) one.get(5, TimeUnit.SECONDS);

            assertThat(most.get()).isEqualTo(2);
            assertThat(longWork.free()).isEqualTo(2);
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void workThatAlreadyHasAPlaceNeverWaitsForASecondOne() throws Exception {
        LongWork longWork = new LongWork(1);
        AtomicBoolean innerRan = new AtomicBoolean();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            // With one place, waiting for a second would never end.
            worker.submit(() -> longWork.run(() -> longWork.run(() -> innerRan.set(true)))).get(3, TimeUnit.SECONDS);

            assertThat(innerRan).isTrue();
            assertThat(longWork.free()).isEqualTo(1);
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void givesItsPlaceBackWhenTheWorkFails() {
        LongWork longWork = new LongWork(1);

        assertThatThrownBy(() -> longWork.call(() -> {
            throw new IllegalStateException("The AI could not be reached.");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(longWork.free()).isEqualTo(1);
        assertThat(longWork.call(() -> "next")).isEqualTo("next");
    }

    @Test
    void aSettingOfNoneStillLeavesOnePlaceSoWorkIsNeverStoppedForGood() {
        assertThat(new LongWork(0).free()).isEqualTo(1);
    }
}
