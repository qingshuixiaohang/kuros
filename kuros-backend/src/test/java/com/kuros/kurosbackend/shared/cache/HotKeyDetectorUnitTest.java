package com.kuros.kurosbackend.shared.cache;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HotKeyDetectorUnitTest {
    @Test
    void springCanInstantiateDetectorUsingAutowiredConstructor() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(HotKeyDetector.class);
            context.refresh();
            assertThat(context.getBean(HotKeyDetector.class)).isNotNull();
        }
    }

    @Test
    void detectsRepeatedKeysAndHonorsWhitelist() {
        HotKeyDetector detector = new HotKeyDetector(true, 4, 1024, 1.08, 10, 3, 0, "allow-me, ", () -> 0.0);
        for (int i = 0; i < 5; i++) detector.observe("popular");
        assertThat(detector.isHot("popular")).isTrue();
        assertThat(detector.currentHotKeys()).contains("popular");
        assertThat(detector.isHot("allow-me")).isTrue();
        assertThat(detector.isHot("cold")).isFalse();
        detector.close();
    }

    @Test
    void decayRemovesOldKeyAndAllowsNewSpikeToEnterTopK() {
        HotKeyDetector detector = new HotKeyDetector(true, 2, 128, 1.08, 8, 2, 0, "", () -> 0.0);
        for (int i = 0; i < 8; i++) detector.observe("old");
        assertThat(detector.isHot("old")).isTrue();
        detector.decay();
        detector.decay();
        detector.decay();
        assertThat(detector.isHot("old")).isFalse();
        for (int i = 0; i < 3; i++) detector.observe("spike");
        assertThat(detector.isHot("spike")).isTrue();
        assertThatThrownBy(() -> new HotKeyDetector(true, 0, 1, 1.08, 1, 1, 0, ""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotKeyDetector(true, 1, 1, Double.POSITIVE_INFINITY, 1, 1, 0, ""))
                .isInstanceOf(IllegalArgumentException.class);
        detector.close();
    }

    @Test
    void collisionProbabilityProtectsHighCountAndReplacesLowCount() {
        HotKeyDetector highCount = new HotKeyDetector(true, 1, 1, 1.08, 5, 2, 0, "", () -> 0.6);
        for (int i = 0; i < 8; i++) highCount.observe("incumbent");
        for (int i = 0; i < 8; i++) highCount.observe("challenger");
        assertThat(highCount.isHot("incumbent")).isTrue();
        assertThat(highCount.isHot("challenger")).isFalse();

        HotKeyDetector lowCount = new HotKeyDetector(true, 1, 1, 1.08, 5, 1, 0, "", () -> 0.6);
        lowCount.observe("incumbent");
        lowCount.observe("challenger");
        assertThat(lowCount.currentHotKeys()).contains("challenger");
        highCount.close();
        lowCount.close();
    }

    @Test
    void scheduledDecayDetectorClosesNormally() {
        HotKeyDetector detector = new HotKeyDetector(true, 1, 16, 1.08, 2, 1, 1, "");
        detector.close();
        detector.close();
    }

    @Test
    void concurrentObserveDecayAndHotLookupsPropagateWorkerFailures() throws Exception {
        HotKeyDetector detector = new HotKeyDetector(true, 4, 512, 1.08, 20, 4, 0, "", () -> 0.0);
        int workers = 4;
        CountDownLatch start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(workers);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < workers; i++) futures.add(pool.submit(() -> {
                start.await();
                for (int n = 0; n < 1000; n++) {
                    detector.observe("shared");
                    detector.isHot("shared");
                    if (n % 250 == 0) detector.decay();
                }
                return null;
            }));
            start.countDown();
            for (Future<?> future : futures) future.get(5, TimeUnit.SECONDS);
            detector.observe("shared");
            assertThat(detector.isHot("shared")).isTrue();
        } finally {
            pool.shutdownNow();
            detector.close();
        }
    }
}
