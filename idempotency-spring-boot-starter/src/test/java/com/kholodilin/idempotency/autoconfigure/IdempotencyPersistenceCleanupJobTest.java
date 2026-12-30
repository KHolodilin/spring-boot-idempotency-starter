package com.kholodilin.idempotency.autoconfigure;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.kholodilin.idempotency.spi.IdempotencyPersistenceCleanup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class IdempotencyPersistenceCleanupJobTest {

    private static final Instant NOW = Instant.parse("2026-08-10T00:00:00Z");

    private final AtomicInteger calls = new AtomicInteger();
    private final Logger logger = (Logger) LoggerFactory.getLogger(IdempotencyPersistenceCleanupJob.class);
    private final Level originalLevel = logger.getLevel();
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void captureLogs() {
        logs.start();
        logger.addAppender(logs);
        logger.setLevel(Level.INFO);
    }

    @AfterEach
    void restoreLogger() {
        logger.detachAppender(logs);
        logger.setLevel(originalLevel);
    }

    private static IdempotencyPersistenceCleanupJob job(IdempotencyPersistenceCleanup cleanup, int batchSize) {
        PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
        when(tm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        return new IdempotencyPersistenceCleanupJob(cleanup, tm, Clock.fixed(NOW, ZoneOffset.UTC), batchSize);
    }

    @Test
    void rejectsNonPositiveBatchSize() {
        assertThatThrownBy(() -> job(mock(IdempotencyPersistenceCleanup.class), 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("batchSize");
    }

    @Test
    void deletesInBatchesUntilPartialBatch() {
        IdempotencyPersistenceCleanup cleanup = (before, limit) -> {
            assertThat(before).isEqualTo(NOW);
            assertThat(limit).isEqualTo(2);
            return calls.incrementAndGet() == 1 ? 2 : 1;
        };

        job(cleanup, 2).deleteExpired();

        assertThat(calls).hasValue(2);
        assertThat(logs.list)
                .extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly("Deleted 3 expired idempotency persistence row(s)");
    }

    @Test
    void noOpWhenNothingDeleted() {
        IdempotencyPersistenceCleanup cleanup = (before, limit) -> {
            calls.incrementAndGet();
            return 0;
        };

        job(cleanup, 10).deleteExpired();

        assertThat(calls).hasValue(1);
        assertThat(logs.list).isEmpty();
    }
}
