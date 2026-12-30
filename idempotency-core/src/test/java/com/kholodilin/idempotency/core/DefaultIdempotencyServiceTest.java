package com.kholodilin.idempotency.core;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import com.kholodilin.idempotency.ExecutionResult;
import com.kholodilin.idempotency.ExecutionResult.Rejected;
import com.kholodilin.idempotency.ExecutionResult.Success;
import com.kholodilin.idempotency.exception.IdempotencyConflictException;
import com.kholodilin.idempotency.exception.MissingTransactionException;
import com.kholodilin.idempotency.model.IdempotencyKey;
import com.kholodilin.idempotency.model.IdempotencyRecord;
import com.kholodilin.idempotency.model.IdempotencyStatus;
import com.kholodilin.idempotency.spi.IdempotencyMetrics;
import com.kholodilin.idempotency.spi.PersistenceStore;
import com.kholodilin.idempotency.spi.TransactionContext;
import com.kholodilin.idempotency.testsupport.InMemoryCache;
import com.kholodilin.idempotency.testsupport.InMemoryPersistenceCleanup;
import com.kholodilin.idempotency.testsupport.InMemoryStore;
import com.kholodilin.idempotency.testsupport.TestFingerprintStrategy;
import com.kholodilin.idempotency.testsupport.TestIdempotencySerializer;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DefaultIdempotencyServiceTest {

    private static final Instant NOW = Instant.parse("2026-08-09T00:00:00Z");
    private static final String OPERATION = "CREATE_PAYMENT";
    private static final String KEY = "abc-123";

    record Command(String orderId, BigDecimal amount) {}

    record PaymentResult(String paymentId) {}

    record Details(long amount, long balance) {}

    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final InMemoryStore store = new InMemoryStore(clock);
    private final InMemoryCache local = new InMemoryCache();
    private final InMemoryCache distributed = new InMemoryCache();
    private final Command command = new Command("o-1", new BigDecimal("10.00"));
    private final AtomicInteger actionCalls = new AtomicInteger();
    private final IdempotencyMetrics metrics = mock(IdempotencyMetrics.class);

    private DefaultIdempotencyServiceBuilder serviceBuilder() {
        return new DefaultIdempotencyServiceBuilder(store)
                .serializer(new TestIdempotencySerializer())
                .fingerprintStrategy(new TestFingerprintStrategy())
                .clock(clock)
                .metrics(metrics)
                .requireActiveTransaction(false);
    }

    private ExecutionResult<PaymentResult> countingAction() {
        actionCalls.incrementAndGet();
        return ExecutionResult.success(new PaymentResult("pay-42"));
    }

    @Test
    void firstExecutionRunsActionAndPersistsCompleted() {
        DefaultIdempotencyService service =
                serviceBuilder().persistenceTtl(Duration.ofHours(24)).build();

        ExecutionResult<PaymentResult> result = service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, this::countingAction);

        assertThat(actionCalls).hasValue(1);
        assertThat(result).isEqualTo(ExecutionResult.success(new PaymentResult("pay-42")));

        IdempotencyRecord record = store.data.get(new IdempotencyKey(OPERATION, KEY));
        assertThat(record.status()).isEqualTo(IdempotencyStatus.COMPLETED);
        assertThat(record.resultType()).isEqualTo(PaymentResult.class.getName());
        assertThat(record.resultPayload()).contains("pay-42");
        assertThat(record.expiresAt()).isEqualTo(NOW.plus(Duration.ofHours(24)));
        verify(metrics).acquired();
        verify(metrics).persisted(IdempotencyStatus.COMPLETED);
    }

    @Test
    void duplicateRequestReplaysCompletedWithoutExecutingAction() {
        DefaultIdempotencyService service = serviceBuilder().build();

        ExecutionResult<PaymentResult> first = service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, this::countingAction);
        ExecutionResult<PaymentResult> second = service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, this::countingAction);

        assertThat(actionCalls).hasValue(1);
        assertThat(second).isEqualTo(first);
    }

    @Test
    void rejectedOutcomeIsPersistedAndReplayedIdentically() {
        DefaultIdempotencyService service = serviceBuilder().build();

        ExecutionResult<PaymentResult> first = service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(
                        PaymentResult.class,
                        () -> ExecutionResult.rejected(
                                "INSUFFICIENT_FUNDS", new Details(1500, 200), new TestIdempotencySerializer()));

        ExecutionResult<PaymentResult> replayed = service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, () -> {
                    throw new AssertionError("action must not run on replay");
                });

        assertThat(store.data.get(new IdempotencyKey(OPERATION, KEY)).status()).isEqualTo(IdempotencyStatus.REJECTED);
        Rejected<PaymentResult> firstRejected = (Rejected<PaymentResult>) first;
        Rejected<PaymentResult> replayedRejected = (Rejected<PaymentResult>) replayed;
        assertThat(replayedRejected.errorCode()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(replayedRejected.detailsJson()).isEqualTo(firstRejected.detailsJson());
        assertThat(replayedRejected.detailsAs(Details.class, new TestIdempotencySerializer()))
                .isEqualTo(new Details(1500, 200));
    }

    @Test
    void sameKeyWithDifferentPayloadThrowsConflict() {
        DefaultIdempotencyService service = serviceBuilder().build();
        service.operation(OPERATION).key(KEY).request(command).execute(PaymentResult.class, this::countingAction);

        Command otherPayload = new Command("o-1", new BigDecimal("999.00"));

        assertThatThrownBy(() -> service.operation(OPERATION)
                        .key(KEY)
                        .request(otherPayload)
                        .execute(PaymentResult.class, this::countingAction))
                .isInstanceOfSatisfying(IdempotencyConflictException.class, e -> {
                    TestFingerprintStrategy fingerprints = new TestFingerprintStrategy();
                    assertThat(e.key()).isEqualTo(new IdempotencyKey(OPERATION, KEY));
                    assertThat(e.storedFingerprint()).isEqualTo(fingerprints.calculate(command));
                    assertThat(e.requestFingerprint()).isEqualTo(fingerprints.calculate(otherPayload));
                });
        assertThat(actionCalls).hasValue(1);
        verify(metrics).conflict();
        verify(metrics, never()).replayed(any());
    }

    @Test
    void sameKeyForDifferentOperationsAreIndependentRecords() {
        DefaultIdempotencyService service = serviceBuilder().build();

        service.operation("CREATE_ORDER").key(KEY).request(command).execute(PaymentResult.class, this::countingAction);
        service.operation("CANCEL_ORDER").key(KEY).request(command).execute(PaymentResult.class, this::countingAction);

        assertThat(actionCalls).hasValue(2);
        assertThat(store.data)
                .containsKeys(new IdempotencyKey("CREATE_ORDER", KEY), new IdempotencyKey("CANCEL_ORDER", KEY));
    }

    @Test
    void technicalExceptionPropagatesAndNoTerminalStatusIsPersisted() {
        DefaultIdempotencyService service =
                serviceBuilder().localCache(local).distributedCache(distributed).build();

        assertThatThrownBy(() -> service.operation(OPERATION)
                        .key(KEY)
                        .request(command)
                        .execute(PaymentResult.class, () -> {
                            throw new IllegalStateException("SQL timeout");
                        }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("SQL timeout");

        IdempotencyRecord record = store.data.get(new IdempotencyKey(OPERATION, KEY));
        assertThat(record.status()).isEqualTo(IdempotencyStatus.PROCESSING);
        assertThat(local.data).isEmpty();
        assertThat(distributed.data).isEmpty();
    }

    @Test
    void voidResultIsPersistedAndReplayed() {
        DefaultIdempotencyService service = serviceBuilder().build();

        ExecutionResult<Void> first = service.operation("PROCESS_EVENT")
                .key("evt-1")
                .request(command)
                .execute(Void.class, () -> ExecutionResult.success(null));
        ExecutionResult<Void> replayed = service.operation("PROCESS_EVENT")
                .key("evt-1")
                .request(command)
                .execute(Void.class, () -> {
                    throw new AssertionError("action must not run on replay");
                });

        assertThat(first).isInstanceOf(Success.class);
        assertThat(((Success<Void>) replayed).value()).isNull();
        assertThat(store.data.get(new IdempotencyKey("PROCESS_EVENT", "evt-1")).resultPayload())
                .isNull();
    }

    @Test
    void missingTransactionIsRejectedWhenRequired() {
        TransactionContext inactive = new TransactionContext() {
            @Override
            public boolean isActive() {
                return false;
            }

            @Override
            public void afterCommit(Runnable action) {
                action.run();
            }
        };
        DefaultIdempotencyService service = new DefaultIdempotencyServiceBuilder(store)
                .serializer(new TestIdempotencySerializer())
                .fingerprintStrategy(new TestFingerprintStrategy())
                .clock(clock)
                .transactionContext(inactive)
                .build();

        assertThatThrownBy(() -> service.operation(OPERATION)
                        .key(KEY)
                        .request(command)
                        .execute(PaymentResult.class, this::countingAction))
                .isInstanceOf(MissingTransactionException.class);
        assertThat(actionCalls).hasValue(0);
    }

    @Test
    void nullActionResultIsRejected() {
        DefaultIdempotencyService service = serviceBuilder().build();

        assertThatThrownBy(() ->
                        service.operation(OPERATION).key(KEY).request(command).execute(PaymentResult.class, () -> null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("ExecutionResult.success(null)");
    }

    // ---------------------------------------------------------------- cache routing

    @Test
    void localCacheHitSkipsDistributedCacheAndPersistence() {
        DefaultIdempotencyService service =
                serviceBuilder().localCache(local).distributedCache(distributed).build();
        IdempotencyRecord record = completedRecord();
        local.data.put(record.key(), record);

        ExecutionResult<PaymentResult> result = service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, this::countingAction);

        assertThat(actionCalls).hasValue(0);
        assertThat(result.isSuccess()).isTrue();
        assertThat(distributed.gets).hasValue(0);
        assertThat(store.findCalls).hasValue(0);
        assertThat(store.acquireCalls).hasValue(0);
        verify(metrics).lookupHit("local");
        verify(metrics).replayed(IdempotencyStatus.COMPLETED);
    }

    @Test
    void distributedCacheHitIsPromotedToLocalCache() {
        DefaultIdempotencyService service =
                serviceBuilder().localCache(local).distributedCache(distributed).build();
        IdempotencyRecord record = completedRecord();
        distributed.data.put(record.key(), record);

        service.operation(OPERATION).key(KEY).request(command).execute(PaymentResult.class, this::countingAction);

        assertThat(actionCalls).hasValue(0);
        assertThat(local.data).containsEntry(record.key(), record);
        assertThat(store.findCalls).hasValue(0);
        verify(metrics).lookupHit("distributed");
    }

    @Test
    void persistenceHitAfterAcquireConflictIsPromotedToBothCaches() {
        DefaultIdempotencyService service =
                serviceBuilder().localCache(local).distributedCache(distributed).build();
        IdempotencyRecord record = completedRecord();
        store.data.put(record.key(), record);

        service.operation(OPERATION).key(KEY).request(command).execute(PaymentResult.class, this::countingAction);

        assertThat(actionCalls).hasValue(0);
        assertThat(store.acquireCalls).hasValue(1);
        assertThat(store.findCalls).hasValue(1);
        assertThat(local.data).containsEntry(record.key(), record);
        assertThat(distributed.data).containsEntry(record.key(), record);
        verify(metrics).lookupHit("persistence");
    }

    @Test
    void insertFirstSkipsPersistenceFindOnCacheMiss() {
        DefaultIdempotencyService service = serviceBuilder().build();

        service.operation(OPERATION).key(KEY).request(command).execute(PaymentResult.class, this::countingAction);

        assertThat(store.acquireCalls).hasValue(1);
        assertThat(store.findCalls)
                .as("default insert-first must not find before acquire")
                .hasValue(0);
    }

    @Test
    void lookupBeforeAcquireReplaysTerminalWithoutAcquire() {
        IdempotencyRecord record = completedRecord();
        store.data.put(record.key(), record);
        DefaultIdempotencyService service =
                serviceBuilder().lookupBeforeAcquire(true).build();

        ExecutionResult<PaymentResult> result = service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, this::countingAction);

        assertThat(result).isEqualTo(ExecutionResult.success(new PaymentResult("pay-42")));

        assertThat(actionCalls).hasValue(0);
        assertThat(store.findCalls).hasValue(1);
        assertThat(store.acquireCalls).hasValue(0);
    }

    @Test
    void worksWithCachesDisabled() {
        DefaultIdempotencyService service = serviceBuilder().build();

        service.operation(OPERATION).key(KEY).request(command).execute(PaymentResult.class, this::countingAction);
        service.operation(OPERATION).key(KEY).request(command).execute(PaymentResult.class, this::countingAction);

        assertThat(actionCalls).hasValue(1);
    }

    @Test
    void expiredTerminalCacheEntryIsStillReplayed() {
        DefaultIdempotencyService service = serviceBuilder().localCache(local).build();
        IdempotencyRecord base = completedRecord();
        IdempotencyRecord expired = new IdempotencyRecord(
                base.key(),
                IdempotencyStatus.COMPLETED,
                base.requestHash(),
                PaymentResult.class.getName(),
                "{\"paymentId\":\"pay-42\"}",
                null,
                NOW.minusSeconds(7200),
                NOW.minusSeconds(7200),
                NOW.minusSeconds(3600));
        local.data.put(expired.key(), expired);

        ExecutionResult<PaymentResult> result = service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, this::countingAction);

        assertThat(actionCalls).hasValue(0);
        assertThat(result.isSuccess()).isTrue();
        assertThat(local.evicts).hasValue(0);
        assertThat(store.acquireCalls).hasValue(0);
    }

    @Test
    void physicalCleanupAllowsNewAcquire() {
        DefaultIdempotencyService service =
                serviceBuilder().persistenceTtl(Duration.ofHours(1)).build();
        service.operation(OPERATION).key(KEY).request(command).execute(PaymentResult.class, this::countingAction);
        assertThat(actionCalls).hasValue(1);

        new InMemoryPersistenceCleanup(store).deleteExpired(NOW.plus(Duration.ofHours(2)), 100);

        service.operation(OPERATION).key(KEY).request(command).execute(PaymentResult.class, this::countingAction);
        assertThat(actionCalls).hasValue(2);
    }

    @Test
    void acquireConflictAndWaitAreRecorded() {
        IdempotencyRecord record = completedRecord();
        store.data.put(record.key(), record);
        DefaultIdempotencyService service = serviceBuilder().build();

        service.operation(OPERATION).key(KEY).request(command).execute(PaymentResult.class, this::countingAction);

        verify(metrics).acquireConflict();
        verify(metrics).acquireWait(any(Duration.class));
    }

    @Test
    void conflictIsDetectedOnCachedRecordWithoutTouchingPersistence() {
        DefaultIdempotencyService service = serviceBuilder().localCache(local).build();
        IdempotencyRecord record = completedRecord();
        local.data.put(record.key(), record);

        Command otherPayload = new Command("o-2", new BigDecimal("1.00"));

        assertThatThrownBy(() -> service.operation(OPERATION)
                        .key(KEY)
                        .request(otherPayload)
                        .execute(PaymentResult.class, this::countingAction))
                .isInstanceOf(IdempotencyConflictException.class);
        assertThat(store.findCalls).hasValue(0);
    }

    @Test
    void freshOutcomePopulatesCachesImmediatelyWithoutActiveSynchronization() {
        DefaultIdempotencyService service =
                serviceBuilder().localCache(local).distributedCache(distributed).build();

        service.operation(OPERATION).key(KEY).request(command).execute(PaymentResult.class, this::countingAction);

        IdempotencyKey key = new IdempotencyKey(OPERATION, KEY);
        assertThat(local.data.get(key).status()).isEqualTo(IdempotencyStatus.COMPLETED);
        assertThat(distributed.data.get(key).status()).isEqualTo(IdempotencyStatus.COMPLETED);
    }

    @Test
    void noAfterCommitCallbackIsRegisteredWithoutCaches() {
        List<Runnable> deferred = new ArrayList<>();
        DefaultIdempotencyService service =
                serviceBuilder().transactionContext(capturing(deferred)).build();

        service.operation(OPERATION).key(KEY).request(command).execute(PaymentResult.class, this::countingAction);

        assertThat(actionCalls).hasValue(1);
        assertThat(deferred).isEmpty();
    }

    @Test
    void cachePopulationIsDeferredUntilAfterCommit() {
        List<Runnable> deferred = new ArrayList<>();
        TransactionContext capturing = capturing(deferred);
        DefaultIdempotencyService service = serviceBuilder()
                .localCache(local)
                .distributedCache(distributed)
                .transactionContext(capturing)
                .build();

        service.operation(OPERATION).key(KEY).request(command).execute(PaymentResult.class, this::countingAction);

        assertThat(local.data).as("cache must not contain uncommitted state").isEmpty();
        assertThat(distributed.data).isEmpty();
        assertThat(deferred).hasSize(1);

        deferred.forEach(Runnable::run);

        IdempotencyKey key = new IdempotencyKey(OPERATION, KEY);
        assertThat(local.data.get(key).status()).isEqualTo(IdempotencyStatus.COMPLETED);
        assertThat(distributed.data.get(key).status()).isEqualTo(IdempotencyStatus.COMPLETED);
    }

    // ---------------------------------------------------------------- concurrency edges

    @Test
    void lostAcquireRaceReplaysRecordCommittedByConcurrentRequest() {
        PersistenceStore racingStore = mock(PersistenceStore.class);
        IdempotencyRecord committedByOther = completedRecord();
        when(racingStore.find(any())).thenReturn(Optional.of(committedByOther));
        when(racingStore.acquire(any(), any(), any(), any())).thenReturn(false);

        DefaultIdempotencyService service = new DefaultIdempotencyServiceBuilder(racingStore)
                .serializer(new TestIdempotencySerializer())
                .fingerprintStrategy(new TestFingerprintStrategy())
                .clock(clock)
                .requireActiveTransaction(false)
                .build();

        ExecutionResult<PaymentResult> result = service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, this::countingAction);

        assertThat(actionCalls).hasValue(0);
        assertThat(((Success<PaymentResult>) result).value()).isEqualTo(new PaymentResult("pay-42"));
        verify(racingStore, times(1)).find(any());
    }

    @Test
    void acquireIsRetriedAfterConcurrentRollback() {
        PersistenceStore racingStore = mock(PersistenceStore.class);
        when(racingStore.find(any())).thenReturn(Optional.empty());
        when(racingStore.acquire(any(), any(), any(), any()))
                .thenReturn(false) // lost the race
                .thenReturn(true); // concurrent transaction rolled back, second attempt wins

        DefaultIdempotencyService service = new DefaultIdempotencyServiceBuilder(racingStore)
                .serializer(new TestIdempotencySerializer())
                .fingerprintStrategy(new TestFingerprintStrategy())
                .clock(clock)
                .requireActiveTransaction(false)
                .build();

        ExecutionResult<PaymentResult> result = service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, this::countingAction);

        assertThat(actionCalls).hasValue(1);
        assertThat(result.isSuccess()).isTrue();
        verify(racingStore, times(2)).acquire(any(), any(), any(), any());
    }

    @Test
    void acquireLoopExhaustionThrowsIllegalStateException() {
        PersistenceStore racingStore = mock(PersistenceStore.class);
        when(racingStore.find(any())).thenReturn(Optional.empty());
        when(racingStore.acquire(any(), any(), any(), any())).thenReturn(false);

        DefaultIdempotencyService service = new DefaultIdempotencyServiceBuilder(racingStore)
                .serializer(new TestIdempotencySerializer())
                .fingerprintStrategy(new TestFingerprintStrategy())
                .clock(clock)
                .requireActiveTransaction(false)
                .build();

        assertThatThrownBy(() -> service.operation(OPERATION)
                        .key(KEY)
                        .request(command)
                        .execute(PaymentResult.class, this::countingAction))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("after 3 attempts");
        assertThat(actionCalls).hasValue(0);
        verify(racingStore, times(3)).acquire(any(), any(), any(), any());
    }

    @Test
    void nonTerminalCacheEntryIsEvictedAndAcquisitionContinues() {
        DefaultIdempotencyService service = serviceBuilder().localCache(local).build();
        IdempotencyRecord processing = IdempotencyRecord.processing(
                new IdempotencyKey(OPERATION, KEY), completedRecord().requestHash(), NOW.minusSeconds(1), null);
        local.data.put(processing.key(), processing);

        ExecutionResult<PaymentResult> result = service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, this::countingAction);

        assertThat(actionCalls).hasValue(1);
        assertThat(result.isSuccess()).isTrue();
        assertThat(local.evicts).hasValue(1);
    }

    @Test
    void lookupBeforeAcquireSkipsNonTerminalPersistenceRow() {
        IdempotencyRecord processing = IdempotencyRecord.processing(
                new IdempotencyKey(OPERATION, KEY), completedRecord().requestHash(), NOW.minusSeconds(1), null);
        store.data.put(processing.key(), processing);
        DefaultIdempotencyService service =
                serviceBuilder().lookupBeforeAcquire(true).build();

        // acquire fails (row present), find returns non-terminal → loop exhausts
        assertThatThrownBy(() -> service.operation(OPERATION)
                        .key(KEY)
                        .request(command)
                        .execute(PaymentResult.class, this::countingAction))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("after 3 attempts");
        assertThat(actionCalls).hasValue(0);
        assertThat(store.findCalls.get()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void builderAcceptsCustomFingerprintAndSerializer() {
        DefaultIdempotencyService service = new DefaultIdempotencyServiceBuilder(store)
                .fingerprintStrategy(request -> "fixed-hash")
                .serializer(new TestIdempotencySerializer())
                .clock(clock)
                .requireActiveTransaction(false)
                .build();

        service.operation(OPERATION).key(KEY).request(command).execute(PaymentResult.class, this::countingAction);

        assertThat(store.data.get(new IdempotencyKey(OPERATION, KEY)).requestHash())
                .isEqualTo("fixed-hash");
    }

    @Test
    void immediateTransactionContextReportsActiveAndRunsAfterCommit() {
        var ran = new java.util.concurrent.atomic.AtomicBoolean();
        assertThat(com.kholodilin.idempotency.spi.TransactionContext.IMMEDIATE.isActive())
                .isTrue();
        com.kholodilin.idempotency.spi.TransactionContext.IMMEDIATE.afterCommit(() -> ran.set(true));
        assertThat(ran).isTrue();
    }

    @Test
    void activeImmediateTransactionSatisfiesRequireActiveTransaction() {
        DefaultIdempotencyService service = new DefaultIdempotencyServiceBuilder(store)
                .serializer(new TestIdempotencySerializer())
                .fingerprintStrategy(new TestFingerprintStrategy())
                .clock(clock)
                .transactionContext(TransactionContext.IMMEDIATE)
                .requireActiveTransaction(true)
                .build();

        ExecutionResult<PaymentResult> result = service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, this::countingAction);

        assertThat(result.isSuccess()).isTrue();
        assertThat(actionCalls).hasValue(1);
    }

    @Test
    void rejectedWithoutDetailsPersistsNullPayload() {
        DefaultIdempotencyService service = serviceBuilder().build();

        ExecutionResult<PaymentResult> first = service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, () -> ExecutionResult.rejected("GONE"));

        assertThat(first).isInstanceOf(Rejected.class);
        assertThat(store.data.get(new IdempotencyKey(OPERATION, KEY)).resultPayload())
                .isNull();
    }

    @Test
    void distributedOnlyCacheHitReplaysWithoutLocalPromotion() {
        DefaultIdempotencyService service =
                serviceBuilder().distributedCache(distributed).build();
        IdempotencyRecord record = completedRecord();
        distributed.data.put(record.key(), record);

        ExecutionResult<PaymentResult> result = service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, this::countingAction);

        assertThat(actionCalls).hasValue(0);
        assertThat(result.isSuccess()).isTrue();
        assertThat(store.acquireCalls).hasValue(0);
        assertThat(local.data).isEmpty();
    }

    @Test
    void lookupBeforeAcquireWithEmptyStoreProceedsToAcquire() {
        DefaultIdempotencyService service =
                serviceBuilder().lookupBeforeAcquire(true).build();

        service.operation(OPERATION).key(KEY).request(command).execute(PaymentResult.class, this::countingAction);

        assertThat(actionCalls).hasValue(1);
        assertThat(store.findCalls).hasValue(1);
        assertThat(store.acquireCalls).hasValue(1);
    }

    @Test
    void onlyDistributedCacheIsPopulatedAfterCommit() {
        DefaultIdempotencyService service =
                serviceBuilder().distributedCache(distributed).build();

        service.operation(OPERATION).key(KEY).request(command).execute(PaymentResult.class, this::countingAction);

        assertThat(distributed.data).containsKey(new IdempotencyKey(OPERATION, KEY));
        assertThat(local.data).isEmpty();
    }

    @Test
    void perCallTtlOverridesServiceDefault() {
        DefaultIdempotencyService service =
                serviceBuilder().persistenceTtl(Duration.ofHours(24)).build();

        service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .ttl(Duration.ofMinutes(5))
                .execute(PaymentResult.class, this::countingAction);

        assertThat(store.data.get(new IdempotencyKey(OPERATION, KEY)).expiresAt())
                .isEqualTo(NOW.plus(Duration.ofMinutes(5)));
    }

    @Test
    void explicitNullTtlClearsExpiryOnAcquire() {
        DefaultIdempotencyService service =
                serviceBuilder().persistenceTtl(Duration.ofHours(24)).build();

        service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .ttl(null)
                .execute(PaymentResult.class, this::countingAction);

        assertThat(store.data.get(new IdempotencyKey(OPERATION, KEY)).expiresAt())
                .isNull();
    }

    @Test
    void omittedTtlUsesServiceDefault() {
        DefaultIdempotencyService service =
                serviceBuilder().persistenceTtl(Duration.ofHours(24)).build();

        service.operation(OPERATION).key(KEY).request(command).execute(PaymentResult.class, this::countingAction);

        assertThat(store.data.get(new IdempotencyKey(OPERATION, KEY)).expiresAt())
                .isEqualTo(NOW.plus(Duration.ofHours(24)));
    }

    @Test
    void executeWithoutKeyFails() {
        DefaultIdempotencyService service = serviceBuilder().build();

        assertThatThrownBy(() -> service.operation(OPERATION)
                        .request(command)
                        .execute(PaymentResult.class, this::countingAction))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("idempotency key");
        assertThat(actionCalls).hasValue(0);
    }

    @Test
    void blankOperationFails() {
        DefaultIdempotencyService service = serviceBuilder().build();

        assertThatThrownBy(() -> service.operation(" "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("operation");
    }

    @Test
    void nullOperationFails() {
        DefaultIdempotencyService service = serviceBuilder().build();

        assertThatThrownBy(() -> service.operation(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("operation");
    }

    @Test
    void blankKeyFails() {
        DefaultIdempotencyService service = serviceBuilder().build();

        assertThatThrownBy(() -> service.operation(OPERATION).key(" "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("idempotencyKey");
    }

    @Test
    void nullKeyFails() {
        DefaultIdempotencyService service = serviceBuilder().build();

        assertThatThrownBy(() -> service.operation(OPERATION).key(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("idempotencyKey");
    }

    @Test
    void nullRequestIsAllowed() {
        DefaultIdempotencyService service = serviceBuilder().build();

        ExecutionResult<PaymentResult> result =
                service.operation(OPERATION).key(KEY).request(null).execute(PaymentResult.class, this::countingAction);

        assertThat(result).isInstanceOf(Success.class);
        assertThat(actionCalls).hasValue(1);
    }

    @Test
    void omittedTtlWithNullServiceDefaultLeavesExpiresAtNull() {
        DefaultIdempotencyService service =
                serviceBuilder().persistenceTtl(null).build();

        service.operation(OPERATION).key(KEY).request(command).execute(PaymentResult.class, this::countingAction);

        assertThat(store.data.get(new IdempotencyKey(OPERATION, KEY)).expiresAt())
                .isNull();
    }

    @Test
    void replayThrowsOnUnexpectedProcessingRecord() throws Exception {
        DefaultIdempotencyService service = serviceBuilder().build();
        IdempotencyRecord processing =
                IdempotencyRecord.processing(new IdempotencyKey(OPERATION, KEY), "hash", NOW, null);
        var replay = DefaultIdempotencyService.class.getDeclaredMethod(
                "replay", IdempotencyRecord.class, String.class, Class.class);
        replay.setAccessible(true);

        assertThatThrownBy(() -> {
                    try {
                        replay.invoke(service, processing, "hash", PaymentResult.class);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                })
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Unexpected committed PROCESSING");
    }

    // ---------------------------------------------------------------- fixtures

    private static TransactionContext capturing(List<Runnable> deferred) {
        return new TransactionContext() {
            @Override
            public boolean isActive() {
                return true;
            }

            @Override
            public void afterCommit(Runnable action) {
                deferred.add(action);
            }
        };
    }

    private IdempotencyRecord completedRecord() {
        DefaultIdempotencyService probe = serviceBuilder().build();
        // fingerprint must match what the service calculates for `command`
        String fingerprint = new TestFingerprintStrategy().calculate(command);
        return IdempotencyRecord.processing(new IdempotencyKey(OPERATION, KEY), fingerprint, NOW.minusSeconds(60), null)
                .completed(PaymentResult.class.getName(), "{\"paymentId\":\"pay-42\"}", NOW.minusSeconds(60));
    }
}
