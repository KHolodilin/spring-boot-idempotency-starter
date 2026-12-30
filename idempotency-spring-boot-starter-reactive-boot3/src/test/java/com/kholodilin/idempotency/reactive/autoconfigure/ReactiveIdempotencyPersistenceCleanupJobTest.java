package com.kholodilin.idempotency.reactive.autoconfigure;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ReactiveIdempotencyPersistenceCleanupJobTest {

    private static final Instant NOW = Instant.parse("2026-08-10T00:00:00Z");

    private final AtomicInteger calls = new AtomicInteger();
    private final Logger logger = (Logger) LoggerFactory.getLogger(ReactiveIdempotencyPersistenceCleanupJob.class);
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

    static ReactiveIdempotencyPersistenceCleanupJob job(
            BiFunction<Instant, Integer, Mono<Integer>> cleanup, int batchSize) {
        TransactionalOperator operator = mock(TransactionalOperator.class);
        when(operator.transactional(any(Mono.class))).thenAnswer(invocation -> invocation.getArgument(0));
        return new ReactiveIdempotencyPersistenceCleanupJob(
                cleanup, operator, Clock.fixed(NOW, ZoneOffset.UTC), batchSize);
    }

    @Test
    void rejectsNonPositiveBatchSize() {
        assertThatThrownBy(() -> job((before, limit) -> Mono.just(0), 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("batchSize");
    }

    @Test
    void deletesInBatchesUntilPartialBatch() {
        job(
                        (before, limit) -> {
                            assertThat(before).isEqualTo(NOW);
                            assertThat(limit).isEqualTo(2);
                            return Mono.just(calls.incrementAndGet() == 1 ? 2 : 1);
                        },
                        2)
                .deleteExpired();

        assertThat(calls).hasValue(2);
        assertThat(logs.list)
                .extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly("Deleted 3 expired idempotency persistence row(s)");
    }

    @Test
    void noOpWhenNothingDeleted() {
        job(
                        (before, limit) -> {
                            calls.incrementAndGet();
                            return Mono.just(0);
                        },
                        10)
                .deleteExpired();

        assertThat(calls).hasValue(1);
        assertThat(logs.list).isEmpty();
    }

    @Test
    void treatsNullBatchAsZeroDeleted() {
        job((before, limit) -> Mono.empty(), 10).deleteExpired();

        assertThat(logs.list).isEmpty();
    }
}
