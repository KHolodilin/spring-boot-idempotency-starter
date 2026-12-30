package com.kholodilin.idempotency.reactive.core;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import com.kholodilin.idempotency.ExecutionResult;
import com.kholodilin.idempotency.ExecutionResult.Rejected;
import com.kholodilin.idempotency.ExecutionResult.Success;
import com.kholodilin.idempotency.exception.IdempotencyConflictException;
import com.kholodilin.idempotency.exception.MissingTransactionException;
import com.kholodilin.idempotency.model.IdempotencyKey;
import com.kholodilin.idempotency.model.IdempotencyRecord;
import com.kholodilin.idempotency.model.IdempotencyStatus;
import com.kholodilin.idempotency.reactive.spi.ReactivePersistenceStore;
import com.kholodilin.idempotency.reactive.spi.ReactiveTransactionContext;
import com.kholodilin.idempotency.reactive.testsupport.InMemoryReactiveDistributedCache;
import com.kholodilin.idempotency.reactive.testsupport.InMemoryReactiveStore;
import com.kholodilin.idempotency.spi.IdempotencyMetrics;
import com.kholodilin.idempotency.testsupport.InMemoryCache;
import com.kholodilin.idempotency.testsupport.TestFingerprintStrategy;
import com.kholodilin.idempotency.testsupport.TestIdempotencySerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DefaultReactiveIdempotencyServiceTest {

    private static final Instant NOW = Instant.parse("2026-08-09T00:00:00Z");
    private static final String OPERATION = "CREATE_PAYMENT";
    private static final String KEY = "abc-123";

    record Command(String orderId, BigDecimal amount) {}

    record PaymentResult(String paymentId) {}

    record Details(long amount, long balance) {}

    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final InMemoryReactiveStore store = new InMemoryReactiveStore();
    private final InMemoryCache local = new InMemoryCache();
    private final InMemoryReactiveDistributedCache distributed = new InMemoryReactiveDistributedCache();
    private final Command command = new Command("o-1", new BigDecimal("10.00"));
    private final AtomicInteger actionCalls = new AtomicInteger();
    private final IdempotencyMetrics metrics = mock(IdempotencyMetrics.class);

    private DefaultReactiveIdempotencyServiceBuilder serviceBuilder() {
        return new DefaultReactiveIdempotencyServiceBuilder(store)
                .serializer(new TestIdempotencySerializer())
                .fingerprintStrategy(new TestFingerprintStrategy())
                .clock(clock)
                .metrics(metrics)
                .requireActiveTransaction(false);
    }

    private Mono<ExecutionResult<PaymentResult>> execute(DefaultReactiveIdempotencyService service) {
        return service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, this::countingAction);
    }

    private Mono<ExecutionResult<PaymentResult>> countingAction() {
        actionCalls.incrementAndGet();
        return Mono.just(ExecutionResult.success(new PaymentResult("pay-42")));
    }

    @Test
    void firstExecutionRunsActionAndPersistsCompleted() {
        DefaultReactiveIdempotencyService service =
                serviceBuilder().persistenceTtl(Duration.ofHours(24)).build();

        StepVerifier.create(service.operation(OPERATION)
                        .key(KEY)
                        .request(command)
                        .execute(PaymentResult.class, this::countingAction))
                .assertNext(
                        result -> assertThat(result).isEqualTo(ExecutionResult.success(new PaymentResult("pay-42"))))
                .verifyComplete();

        assertThat(actionCalls).hasValue(1);
        IdempotencyRecord record = store.delegate.data.get(new IdempotencyKey(OPERATION, KEY));
        assertThat(record.status()).isEqualTo(IdempotencyStatus.COMPLETED);
        assertThat(record.resultType()).isEqualTo(PaymentResult.class.getName());
        assertThat(record.resultPayload()).contains("pay-42");
        assertThat(record.expiresAt()).isEqualTo(NOW.plus(Duration.ofHours(24)));
        verify(metrics).acquired();
        verify(metrics).persisted(IdempotencyStatus.COMPLETED);
    }

    @Test
    void duplicateRequestReplaysCompletedWithoutExecutingAction() {
        DefaultReactiveIdempotencyService service = serviceBuilder().build();

        ExecutionResult<PaymentResult> first = service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, this::countingAction)
                .block();
        ExecutionResult<PaymentResult> second = service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, this::countingAction)
                .block();

        assertThat(actionCalls).hasValue(1);
        assertThat(second).isEqualTo(first);
        verify(metrics).lookupHit("persistence");
        verify(metrics).replayed(IdempotencyStatus.COMPLETED);
    }

    @Test
    void rejectedOutcomeIsPersistedAndReplayedIdentically() {
        DefaultReactiveIdempotencyService service = serviceBuilder().build();

        ExecutionResult<PaymentResult> first = service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(
                        PaymentResult.class,
                        () -> Mono.just(ExecutionResult.rejected(
                                "INSUFFICIENT_FUNDS", new Details(1500, 200), new TestIdempotencySerializer())))
                .block();

        ExecutionResult<PaymentResult> replayed = service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, () -> Mono.error(new AssertionError("action must not run on replay")))
                .block();

        assertThat(store.delegate.data.get(new IdempotencyKey(OPERATION, KEY)).status())
                .isEqualTo(IdempotencyStatus.REJECTED);
        Rejected<PaymentResult> firstRejected = (Rejected<PaymentResult>) first;
        Rejected<PaymentResult> replayedRejected = (Rejected<PaymentResult>) replayed;
        assertThat(replayedRejected.errorCode()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(replayedRejected.detailsJson()).isEqualTo(firstRejected.detailsJson());
        assertThat(replayedRejected.detailsAs(Details.class, new TestIdempotencySerializer()))
                .isEqualTo(new Details(1500, 200));
        verify(metrics).persisted(IdempotencyStatus.REJECTED);
    }

    @Test
    void sameKeyWithDifferentPayloadThrowsConflict() {
        DefaultReactiveIdempotencyService service = serviceBuilder().build();
        service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, this::countingAction)
                .block();

        Command otherPayload = new Command("o-1", new BigDecimal("999.00"));

        StepVerifier.create(service.operation(OPERATION)
                        .key(KEY)
                        .request(otherPayload)
                        .execute(PaymentResult.class, this::countingAction))
                .verifyError(IdempotencyConflictException.class);
        assertThat(actionCalls).hasValue(1);
        verify(metrics).conflict();
    }

    @Test
    void sameKeyForDifferentOperationsAreIndependentRecords() {
        DefaultReactiveIdempotencyService service = serviceBuilder().build();

        service.operation("CREATE_ORDER")
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, this::countingAction)
                .block();
        service.operation("CANCEL_ORDER")
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, this::countingAction)
                .block();

        assertThat(actionCalls).hasValue(2);
        assertThat(store.delegate.data)
                .containsKeys(new IdempotencyKey("CREATE_ORDER", KEY), new IdempotencyKey("CANCEL_ORDER", KEY));
    }

    @Test
    void technicalExceptionPropagatesAndNoTerminalStatusIsPersisted() {
        DefaultReactiveIdempotencyService service =
                serviceBuilder().localCache(local).distributedCache(distributed).build();

        StepVerifier.create(service.operation(OPERATION)
                        .key(KEY)
                        .request(command)
                        .execute(PaymentResult.class, () -> Mono.error(new IllegalStateException("SQL timeout"))))
                .verifyErrorSatisfies(error -> {
                    assertThat(error).isInstanceOf(IllegalStateException.class).hasMessage("SQL timeout");
                });

        IdempotencyRecord record = store.delegate.data.get(new IdempotencyKey(OPERATION, KEY));
        assertThat(record.status()).isEqualTo(IdempotencyStatus.PROCESSING);
        assertThat(local.data).isEmpty();
        assertThat(distributed.delegate.data).isEmpty();
    }

    @Test
    void voidResultIsPersistedAndReplayed() {
        DefaultReactiveIdempotencyService service = serviceBuilder().build();

        ExecutionResult<Void> first = service.operation("PROCESS_EVENT")
                .key("evt-1")
                .request(command)
                .execute(Void.class, () -> Mono.just(ExecutionResult.success(null)))
                .block();
        ExecutionResult<Void> replayed = service.operation("PROCESS_EVENT")
                .key("evt-1")
                .request(command)
                .execute(Void.class, () -> Mono.error(new AssertionError("action must not run on replay")))
                .block();

        assertThat(first).isInstanceOf(Success.class);
        assertThat(((Success<Void>) replayed).value()).isNull();
        assertThat(store.delegate
                        .data
                        .get(new IdempotencyKey("PROCESS_EVENT", "evt-1"))
                        .resultPayload())
                .isNull();
    }

    @Test
    void missingTransactionIsRejectedWhenRequired() {
        ReactiveTransactionContext inactive = new ReactiveTransactionContext() {
            @Override
            public Mono<Boolean> isActive() {
                return Mono.just(false);
            }

            @Override
            public Mono<Void> afterCommit(Supplier<Mono<Void>> action) {
                return Mono.defer(action);
            }
        };
        DefaultReactiveIdempotencyService service = new DefaultReactiveIdempotencyServiceBuilder(store)
                .serializer(new TestIdempotencySerializer())
                .fingerprintStrategy(new TestFingerprintStrategy())
                .clock(clock)
                .transactionContext(inactive)
                .build();

        StepVerifier.create(service.operation(OPERATION)
                        .key(KEY)
                        .request(command)
                        .execute(PaymentResult.class, this::countingAction))
                .verifyError(MissingTransactionException.class);
        assertThat(actionCalls).hasValue(0);
    }

    @Test
    void localCacheHitSkipsDistributedCacheAndPersistence() {
        DefaultReactiveIdempotencyService service =
                serviceBuilder().localCache(local).distributedCache(distributed).build();
        IdempotencyRecord record = seedCompletedRecord();
        local.data.put(record.key(), record);

        service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, this::countingAction)
                .block();

        assertThat(actionCalls).hasValue(0);
        assertThat(distributed.delegate.gets).hasValue(0);
        assertThat(store.delegate.findCalls).hasValue(0);
        assertThat(store.delegate.acquireCalls).hasValue(0);
        verify(metrics).lookupHit("local");
    }

    @Test
    void distributedCacheHitIsPromotedToLocalCache() {
        DefaultReactiveIdempotencyService service =
                serviceBuilder().localCache(local).distributedCache(distributed).build();
        IdempotencyRecord record = seedCompletedRecord();
        distributed.delegate.data.put(record.key(), record);

        service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, this::countingAction)
                .block();

        assertThat(actionCalls).hasValue(0);
        assertThat(local.data).containsEntry(record.key(), record);
        assertThat(store.delegate.findCalls).hasValue(0);
        verify(metrics).lookupHit("distributed");
    }

    @Test
    void lookupBeforeAcquireReplaysTerminalWithoutAcquire() {
        IdempotencyRecord record = seedCompletedRecord();
        store.delegate.data.put(record.key(), record);
        DefaultReactiveIdempotencyService service =
                serviceBuilder().lookupBeforeAcquire(true).build();

        StepVerifier.create(execute(service))
                .expectNext(ExecutionResult.success(new PaymentResult("pay-42")))
                .verifyComplete();

        assertThat(actionCalls).hasValue(0);
        assertThat(store.delegate.findCalls).hasValue(1);
        assertThat(store.delegate.acquireCalls).hasValue(0);
        verify(metrics).lookupHit("persistence");
    }

    @Test
    void insertFirstSkipsPersistenceFindOnCacheMiss() {
        DefaultReactiveIdempotencyService service = serviceBuilder().build();

        service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, this::countingAction)
                .block();

        assertThat(store.delegate.acquireCalls).hasValue(1);
        assertThat(store.delegate.findCalls).hasValue(0);
    }

    @Test
    void ttlOverrideIsWrittenOnAcquire() {
        DefaultReactiveIdempotencyService service =
                serviceBuilder().persistenceTtl(Duration.ofHours(24)).build();

        service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .ttl(Duration.ofMinutes(5))
                .execute(PaymentResult.class, this::countingAction)
                .block();

        assertThat(store.delegate.data.get(new IdempotencyKey(OPERATION, KEY)).expiresAt())
                .isEqualTo(NOW.plus(Duration.ofMinutes(5)));
    }

    @Test
    void nullTtlOverrideMeansNoExpiry() {
        DefaultReactiveIdempotencyService service =
                serviceBuilder().persistenceTtl(Duration.ofHours(24)).build();

        service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .ttl(null)
                .execute(PaymentResult.class, this::countingAction)
                .block();

        assertThat(store.delegate.data.get(new IdempotencyKey(OPERATION, KEY)).expiresAt())
                .isNull();
    }

    @Test
    void noAfterCommitCallbackIsRegisteredWithoutCaches() {
        List<Supplier<Mono<Void>>> deferred = new ArrayList<>();
        DefaultReactiveIdempotencyService service =
                serviceBuilder().transactionContext(capturing(deferred)).build();

        execute(service).block();

        assertThat(actionCalls).hasValue(1);
        assertThat(deferred).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void singleConfiguredCacheIsPopulatedAfterCommit(boolean localOnly) {
        List<Supplier<Mono<Void>>> deferred = new ArrayList<>();
        DefaultReactiveIdempotencyServiceBuilder builder = serviceBuilder().transactionContext(capturing(deferred));
        DefaultReactiveIdempotencyService service =
                (localOnly ? builder.localCache(local) : builder.distributedCache(distributed)).build();

        execute(service).block();

        assertThat(deferred).hasSize(1);
        deferred.get(0).get().block();
        InMemoryCache populated = localOnly ? local : distributed.delegate;
        assertThat(populated.data).containsKey(new IdempotencyKey(OPERATION, KEY));
    }

    @Test
    void cachePopulationIsDeferredUntilAfterCommit() {
        List<Supplier<Mono<Void>>> deferred = new ArrayList<>();
        ReactiveTransactionContext capturing = capturing(deferred);
        DefaultReactiveIdempotencyService service = serviceBuilder()
                .localCache(local)
                .distributedCache(distributed)
                .transactionContext(capturing)
                .requireActiveTransaction(false)
                .build();

        service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, this::countingAction)
                .block();

        IdempotencyKey key = new IdempotencyKey(OPERATION, KEY);
        assertThat(local.data).isEmpty();
        assertThat(distributed.delegate.data).isEmpty();
        assertThat(deferred).hasSize(1);

        deferred.get(0).get().block();
        assertThat(local.data.get(key).status()).isEqualTo(IdempotencyStatus.COMPLETED);
        assertThat(distributed.delegate.data.get(key).status()).isEqualTo(IdempotencyStatus.COMPLETED);
    }

    @Test
    void acquireConflictAndWaitAreRecorded() {
        IdempotencyRecord record = seedCompletedRecord();
        store.delegate.data.put(record.key(), record);
        DefaultReactiveIdempotencyService service = serviceBuilder().build();

        service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, this::countingAction)
                .block();

        verify(metrics).acquireConflict();
        verify(metrics).acquireWait(any(Duration.class));
    }

    @Test
    void blankOperationIsRejected() {
        DefaultReactiveIdempotencyService service = serviceBuilder().build();
        assertThatThrownBy(() -> service.operation(" "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("operation");
    }

    @Test
    void nullOperationIsRejected() {
        DefaultReactiveIdempotencyService service = serviceBuilder().build();
        assertThatThrownBy(() -> service.operation(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("operation");
    }

    @Test
    void blankKeyIsRejected() {
        DefaultReactiveIdempotencyService service = serviceBuilder().build();
        assertThatThrownBy(() -> service.operation(OPERATION).key(" "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("idempotencyKey");
    }

    @Test
    void nullKeyIsRejected() {
        DefaultReactiveIdempotencyService service = serviceBuilder().build();
        assertThatThrownBy(() -> service.operation(OPERATION).key(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("idempotencyKey");
    }

    @Test
    void executeWithoutKeyErrors() {
        DefaultReactiveIdempotencyService service = serviceBuilder().build();
        StepVerifier.create(service.operation(OPERATION).execute(PaymentResult.class, this::countingAction))
                .verifyError(IllegalStateException.class);
    }

    @Test
    void emptyActionMonoIsRejected() {
        DefaultReactiveIdempotencyService service = serviceBuilder().build();
        StepVerifier.create(service.operation(OPERATION)
                        .key(KEY)
                        .request(command)
                        .execute(PaymentResult.class, Mono::empty))
                .verifyError(NullPointerException.class);
    }

    @Test
    void staleProcessingCacheEntryIsEvictedAndFallsThrough() {
        DefaultReactiveIdempotencyService service =
                serviceBuilder().localCache(local).distributedCache(distributed).build();
        IdempotencyRecord processing =
                IdempotencyRecord.processing(new IdempotencyKey(OPERATION, KEY), "stale", NOW, null);
        local.data.put(processing.key(), processing);
        distributed.delegate.data.put(processing.key(), processing);

        StepVerifier.create(service.operation(OPERATION)
                        .key(KEY)
                        .request(command)
                        .execute(PaymentResult.class, this::countingAction))
                .assertNext(result -> assertThat(result.isSuccess()).isTrue())
                .verifyComplete();

        assertThat(actionCalls).hasValue(1);
        assertThat(local.evicts).hasValue(1);
    }

    @Test
    void activeImmediateTransactionSatisfiesRequireActiveTransaction() {
        DefaultReactiveIdempotencyService service = new DefaultReactiveIdempotencyServiceBuilder(store)
                .serializer(new TestIdempotencySerializer())
                .fingerprintStrategy(new TestFingerprintStrategy())
                .clock(clock)
                .transactionContext(ReactiveTransactionContext.IMMEDIATE)
                .requireActiveTransaction(true)
                .build();

        StepVerifier.create(service.operation(OPERATION)
                        .key(KEY)
                        .request(command)
                        .execute(PaymentResult.class, this::countingAction))
                .assertNext(result -> assertThat(result.isSuccess()).isTrue())
                .verifyComplete();
        assertThat(actionCalls).hasValue(1);
    }

    @Test
    void lookupBeforeAcquireWithEmptyStoreProceedsToAcquire() {
        DefaultReactiveIdempotencyService service =
                serviceBuilder().lookupBeforeAcquire(true).build();

        service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, this::countingAction)
                .block();

        assertThat(actionCalls).hasValue(1);
        assertThat(store.delegate.findCalls).hasValue(1);
        assertThat(store.delegate.acquireCalls).hasValue(1);
    }

    @Test
    void lookupBeforeAcquireSkipsNonTerminalPersistenceRow() {
        IdempotencyRecord processing = IdempotencyRecord.processing(
                new IdempotencyKey(OPERATION, KEY), seedCompletedRecord().requestHash(), NOW.minusSeconds(1), null);
        store.delegate.data.put(processing.key(), processing);
        DefaultReactiveIdempotencyService service =
                serviceBuilder().lookupBeforeAcquire(true).build();

        StepVerifier.create(service.operation(OPERATION)
                        .key(KEY)
                        .request(command)
                        .execute(PaymentResult.class, this::countingAction))
                .verifyErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("after 3 attempts"));
        assertThat(actionCalls).hasValue(0);
        assertThat(store.delegate.findCalls.get()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void acquireIsRetriedAfterConcurrentRollback() {
        ReactivePersistenceStore racingStore = mock(ReactivePersistenceStore.class);
        when(racingStore.find(any())).thenReturn(Mono.just(Optional.empty()));
        when(racingStore.acquire(any(), any(), any(), any()))
                .thenReturn(Mono.just(false))
                .thenReturn(Mono.just(true));
        when(racingStore.complete(any(), any(), any(), any())).thenReturn(Mono.empty());

        DefaultReactiveIdempotencyService service = new DefaultReactiveIdempotencyServiceBuilder(racingStore)
                .serializer(new TestIdempotencySerializer())
                .fingerprintStrategy(new TestFingerprintStrategy())
                .clock(clock)
                .requireActiveTransaction(false)
                .build();

        StepVerifier.create(service.operation(OPERATION)
                        .key(KEY)
                        .request(command)
                        .execute(PaymentResult.class, this::countingAction))
                .assertNext(result -> assertThat(result.isSuccess()).isTrue())
                .verifyComplete();
        assertThat(actionCalls).hasValue(1);
        verify(racingStore, times(2)).acquire(any(), any(), any(), any());
    }

    @Test
    void acquireLoopExhaustionThrowsIllegalStateException() {
        ReactivePersistenceStore racingStore = mock(ReactivePersistenceStore.class);
        when(racingStore.find(any())).thenReturn(Mono.just(Optional.empty()));
        when(racingStore.acquire(any(), any(), any(), any())).thenReturn(Mono.just(false));

        DefaultReactiveIdempotencyService service = new DefaultReactiveIdempotencyServiceBuilder(racingStore)
                .serializer(new TestIdempotencySerializer())
                .fingerprintStrategy(new TestFingerprintStrategy())
                .clock(clock)
                .requireActiveTransaction(false)
                .build();

        StepVerifier.create(service.operation(OPERATION)
                        .key(KEY)
                        .request(command)
                        .execute(PaymentResult.class, this::countingAction))
                .verifyErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("after 3 attempts"));
        assertThat(actionCalls).hasValue(0);
        verify(racingStore, times(3)).acquire(any(), any(), any(), any());
    }

    @Test
    void builderAcceptsCustomFingerprintAndSerializer() {
        DefaultReactiveIdempotencyService service = new DefaultReactiveIdempotencyServiceBuilder(store)
                .fingerprintStrategy(request -> "fixed-hash")
                .serializer(new TestIdempotencySerializer())
                .clock(clock)
                .requireActiveTransaction(false)
                .build();

        service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, this::countingAction)
                .block();

        assertThat(store.delegate.data.get(new IdempotencyKey(OPERATION, KEY)).requestHash())
                .isEqualTo("fixed-hash");
    }

    @Test
    void rejectedWithoutDetailsPersistsNullPayload() {
        DefaultReactiveIdempotencyService service = serviceBuilder().build();

        ExecutionResult<PaymentResult> first = service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, () -> Mono.just(ExecutionResult.rejected("GONE")))
                .block();

        assertThat(first).isInstanceOf(Rejected.class);
        assertThat(store.delegate.data.get(new IdempotencyKey(OPERATION, KEY)).resultPayload())
                .isNull();
    }

    @Test
    void distributedOnlyCacheHitReplaysWithoutLocalPromotion() {
        DefaultReactiveIdempotencyService service =
                serviceBuilder().distributedCache(distributed).build();
        IdempotencyRecord record = seedCompletedRecord();
        distributed.delegate.data.put(record.key(), record);

        ExecutionResult<PaymentResult> result = service.operation(OPERATION)
                .key(KEY)
                .request(command)
                .execute(PaymentResult.class, this::countingAction)
                .block();

        assertThat(actionCalls).hasValue(0);
        assertThat(result.isSuccess()).isTrue();
        assertThat(store.delegate.acquireCalls).hasValue(0);
        assertThat(local.data).isEmpty();
    }

    @Test
    void nullRequestIsAllowed() {
        DefaultReactiveIdempotencyService service = serviceBuilder().build();

        ExecutionResult<PaymentResult> result = service.operation(OPERATION)
                .key(KEY)
                .request(null)
                .execute(PaymentResult.class, this::countingAction)
                .block();

        assertThat(result).isInstanceOf(Success.class);
        assertThat(actionCalls).hasValue(1);
    }

    @Test
    void replayThrowsOnUnexpectedProcessingRecord() throws Exception {
        DefaultReactiveIdempotencyService service = serviceBuilder().build();
        IdempotencyRecord processing =
                IdempotencyRecord.processing(new IdempotencyKey(OPERATION, KEY), "hash", NOW, null);
        var replay = DefaultReactiveIdempotencyService.class.getDeclaredMethod(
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

    private static ReactiveTransactionContext capturing(List<Supplier<Mono<Void>>> deferred) {
        return new ReactiveTransactionContext() {
            @Override
            public Mono<Boolean> isActive() {
                return Mono.just(true);
            }

            @Override
            public Mono<Void> afterCommit(Supplier<Mono<Void>> action) {
                deferred.add(action);
                return Mono.empty();
            }
        };
    }

    private IdempotencyRecord seedCompletedRecord() {
        return IdempotencyRecord.processing(
                        new IdempotencyKey(OPERATION, KEY),
                        new TestFingerprintStrategy().calculate(command),
                        NOW.minusSeconds(60),
                        null)
                .completed(PaymentResult.class.getName(), "{\"paymentId\":\"pay-42\"}", NOW);
    }
}
