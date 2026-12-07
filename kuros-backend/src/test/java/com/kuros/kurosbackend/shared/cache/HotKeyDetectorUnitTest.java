package com.kuros.kurosbackend.shared.cache;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HotKeyDetectorUnitTest {
    @Test
    void detectsRepeatedKeysAndHonorsWhitelist() {
        HotKeyDetector detector = new HotKeyDetector(true, 4, 1024, 1.08, 10, 3, 0, "allow-me, ", () -> 0.0);
        for (int i = 0; i < 5; i++) detector.observe("popular");
        assertThat(detector.isHot("popular")).isTrue();
        assertThat(detector.currentHotKeys()).contains("popular");
        assertThat(detector.isHot("allow-me")).isTrue();
        assertThat(detector.isHot("cold")).isFalse();
    }

    @Test
    void decayRemovesColdTrackedKeysAndInvalidConfigurationFails() {
        HotKeyDetector detector = new HotKeyDetector(true, 2, 128, 1.08, 8, 2, 0, "", () -> 0.0);
        for (int i = 0; i < 8; i++) detector.observe("old");
        assertThat(detector.isHot("old")).isTrue();
        detector.decay();
        detector.decay();
        detector.decay();
        assertThat(detector.isHot("old")).isFalse();
        assertThatThrownBy(() -> new HotKeyDetector(true, 0, 1, 1.08, 1, 1, 0, ""))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void collisionProbabilityProtectsHighCountAndReplacesLowCount() {
        HotKeyDetector highCount = new HotKeyDetector(true, 1, 1, 1.08, 5, 2, 0, "", () -> 0.0);
        for (int i = 0; i < 8; i++) highCount.observe("incumbent");
        highCount.observe("challenger");
        assertThat(highCount.isHot("incumbent")).isTrue();
        assertThat(highCount.isHot("challenger")).isFalse();

        HotKeyDetector lowCount = new HotKeyDetector(true, 1, 1, 1.08, 5, 1, 0, "", () -> 0.0);
        lowCount.observe("incumbent");
        lowCount.observe("challenger");
        assertThat(lowCount.isHot("challenger")).isTrue();
        highCount.close();
        lowCount.close();
    }

    @Test
    void concurrentObserveDecayAndHotLookupsComplete() throws Exception {
        HotKeyDetector detector = new HotKeyDetector(true, 4, 512, 1.08, 20, 4, 0, "", () -> 0.0);
        int workers = 4;
        CountDownLatch start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(workers);
        try {
            for (int i = 0; i < workers; i++) pool.submit(() -> {
                start.await();
                for (int n = 0; n < 5000; n++) {
                    detector.observe("shared");
                    detector.isHot("shared");
                    if (n % 100 == 0) detector.decay();
                }
                return null;
            });
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(detector.isHot("shared")).isTrue();
        } finally {
            pool.shutdownNow();
            detector.close();
        }
    }
}
