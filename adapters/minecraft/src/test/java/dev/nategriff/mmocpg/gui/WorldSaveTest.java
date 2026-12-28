package dev.nategriff.mmocpg.gui;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The save itself needs a running world. This covers the waiting around it. */
class WorldSaveTest {
    @Test
    void waitsForTheSaveToFinish() {
        AtomicBoolean finished = new AtomicBoolean();

        assertTrue(WorldSave.runAndWait(() -> finished.set(true), 10_000));

        assertTrue(finished.get());
    }

    @Test
    void aSaveThatThrowsCountsAsFailed() {
        assertFalse(WorldSave.runAndWait(() -> {
            throw new IllegalStateException("disk full");
        }, 10_000));
    }

    /** A server that is shutting down may never run the save. */
    @Test
    void aSaveThatNeverFinishesIsGivenUpOn() {
        CountDownLatch never = new CountDownLatch(1);
        try {
            assertFalse(WorldSave.runAndWait(() -> {
                try {
                    never.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, 50));
        } finally {
            never.countDown();
        }
    }

    @Test
    void thereIsNothingToSaveOnARemoteServer() {
        assertTrue(WorldSave.saveAndWait(null));
    }
}
