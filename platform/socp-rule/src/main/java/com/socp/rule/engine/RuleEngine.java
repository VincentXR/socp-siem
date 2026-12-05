package com.socp.rule.engine;

import com.socp.rule.model.Alert;
import com.socp.rule.model.SecurityEvent;
import com.socp.rule.model.Severity;
import com.socp.rule.partition.DetectionRoutingKey;
import com.socp.rule.partition.DetectionDelivery;
import com.socp.rule.rules.Rule;
import com.socp.rule.state.StatefulRule;
import com.socp.rule.state.StateMutation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Single-worker stateful rule engine.
 *
 * <p>The legacy {@link #ingest(SecurityEvent)} method keeps its non-blocking
 * admission contract. Kafka uses {@link #ingestAndAwait(SecurityEvent)} so the
 * caller receives a completion signal only after every durable sink has
 * returned. This distinction is what lets the transport commit offset lag
 * behind business processing without serialising the Kafka poll loop.</p>
 */
public final class RuleEngine implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(RuleEngine.class);
    private static final SecurityEvent POISON_EVENT = new SecurityEvent(
            Instant.EPOCH, "POISON", "POISON", "POISON", Map.of(), Severity.INFO);
    /** Ordered marker that completes when every earlier accepted event has finished. */
    private static final SecurityEvent IDLE_BARRIER_EVENT = new SecurityEvent(
            Instant.EPOCH, "IDLE_BARRIER", "IDLE_BARRIER", "IDLE_BARRIER", Map.of(), Severity.INFO);

    private final AtomicReference<List<Rule>> rulesRef;
    private final List<AlertSink> sinks;
    private final Suppressor suppressor;
    private final RuleProcessingObserver observer;
    private final RuleExecutionScope executionScope;
    private final Runnable durableCommitGuard;
    private volatile Map<String, String> stateCompatibilityVersions;
    private List<Rule> rulesWithConfiguredVersions;
    private volatile Map<String, String> ruleDefinitions;
    private static final int QUEUE_CAPACITY = 100_000;
    public static final int MAX_BATCH_EVENTS = 128;
    /** Coalesce already admitted work without increasing caller or queue limits. */
    public static final int MAX_COMMIT_EVENTS = 256;
    private final BlockingQueue<WorkItem> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final java.util.concurrent.Semaphore queuedEvents = new java.util.concurrent.Semaphore(QUEUE_CAPACITY);
    private final Map<String, RuleCircuitState> ruleCircuits = new java.util.concurrent.ConcurrentHashMap<>();
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();
    private volatile boolean running = true;
    private Thread worker;

    private final AtomicLong eventCount = new AtomicLong();
    private final AtomicLong alertCount = new AtomicLong();
    private final AtomicLong dropCount = new AtomicLong();
    /**
     * Alerts this engine decided to suppress. The shared {@link Suppressor}
     * keeps a process-wide total, which cannot be attributed to a tenant or a
     * shard, so each engine counts its own decisions for statistics.
     */
    private final AtomicLong suppressedCount = new AtomicLong();
    private final AtomicLong routingMismatchWindows = new AtomicLong();
    /** Declared grouping dimension per rule; makes partition-locality observable. */
    private volatile Map<String, RoutingDimension> routingDimensions;
    private final Map<String, RoutingMismatchState> routingMismatches =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** Serializes rule mutation, durable position callbacks, and snapshots. */
    private final java.util.concurrent.locks.ReentrantLock stateLock = new java.util.concurrent.locks.ReentrantLock();
    private static final int RULE_FAILURE_THRESHOLD = Math.max(1,
            Integer.getInteger("socp.rule.failure-threshold", 3));
    private static final long RULE_FUSE_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(
            Math.max(1L, Long.getLong("socp.rule.fuse-cooldown-seconds", 60L)));

    /** Immediate queue admission plus an optional durable completion signal. */
    public record Submission(boolean accepted, CompletableFuture<Void> completion) {
    }

    /**
     * Failure barrier for at most 64 ordered submissions to one engine. A failed
     * sub-batch cancels its unevaluated successors; an already committed prefix
     * keeps its successful completion signals. Callers must settle every original
     * submission before retrying the failed suffix with a fresh token.
     */
    public static final class OrderedBatch {
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final AtomicReference<RuleEngine> engine = new AtomicReference<>();
        private final java.util.concurrent.atomic.AtomicInteger submissions =
                new java.util.concurrent.atomic.AtomicInteger();

        public void fail(Throwable cause) {
            failure.compareAndSet(null, java.util.Objects.requireNonNull(cause));
        }

        public Throwable failure() { return failure.get(); }

        private boolean register(RuleEngine target) {
            engine.compareAndSet(null, target);
            if (engine.get() != target) {
                fail(new IllegalArgumentException("ordered batch cannot span rule engines"));
            } else if (submissions.incrementAndGet() > 64) {
                fail(new IllegalArgumentException("ordered batch exceeds 64 events"));
            }
            return failure() == null;
        }
    }

    /**
     * The event dimension a rule groups its state on, plus the cadence its
     * routing diagnostic may report at (normally one rule window).
     */
    public record RoutingDimension(String declaredField, long reportIntervalSeconds) {
    }

    public record BatchEvent(SecurityEvent event, DetectionResult.InputPosition position,
                             RuleExecutionScope scope) {
        public BatchEvent {
            java.util.Objects.requireNonNull(event, "event");
            java.util.Objects.requireNonNull(position, "position");
            java.util.Objects.requireNonNull(scope, "scope");
        }
    }

    private record WorkItem(SecurityEvent event, CompletableFuture<Void> completion,
                            boolean durable, Runnable onDurable, Runnable durableCommitGuard,
                            DetectionResult.InputPosition inputPosition, RuleExecutionScope scope,
                            OrderedBatch orderedBatch, List<BatchEvent> batch) {
        WorkItem(SecurityEvent event, CompletableFuture<Void> completion, boolean durable,
                 Runnable onDurable, Runnable guard, DetectionResult.InputPosition position,
                 RuleExecutionScope scope, OrderedBatch orderedBatch) {
            this(event, completion, durable, onDurable, guard, position, scope, orderedBatch, List.of());
        }
        int weight() {
            return event == POISON_EVENT || event == IDLE_BARRIER_EVENT ? 0 : Math.max(1, batch.size());
        }
    }

    public RuleEngine(List<Rule> rules, List<AlertSink> sinks) {
        this(rules, sinks, null, RuleProcessingObserver.NOOP);
    }

    public RuleEngine(List<Rule> rules, List<AlertSink> sinks, Suppressor suppressor) {
        this(rules, sinks, suppressor, RuleProcessingObserver.NOOP);
    }

    public RuleEngine(List<Rule> rules, List<AlertSink> sinks, Suppressor suppressor,
                      RuleProcessingObserver observer) {
        this(rules, sinks, suppressor, observer, RuleExecutionScope.NOOP);
    }

    public RuleEngine(List<Rule> rules, List<AlertSink> sinks, Suppressor suppressor,
                      RuleProcessingObserver observer, RuleExecutionScope executionScope) {
        this(rules, sinks, suppressor, observer, executionScope, null);
    }

    /**
     * Create an engine with a guard that is evaluated around the durable sink
     * boundary. The Detection service uses this hook for a database fencing
     * token while the shared rule engine remains storage-agnostic.
     */
    public RuleEngine(List<Rule> rules, List<AlertSink> sinks, Suppressor suppressor,
                      RuleProcessingObserver observer, RuleExecutionScope executionScope,
                      Runnable durableCommitGuard) {
        this(rules, sinks, suppressor, observer, executionScope, durableCommitGuard, Map.of());
    }

    /**
     * Create an engine with explicit per-rule state compatibility versions.
     * Detection supplies a semantic fingerprint so configuration changes do
     * not reuse a state window merely because the serialized format is stable.
     */
    public RuleEngine(List<Rule> rules, List<AlertSink> sinks, Suppressor suppressor,
                      RuleProcessingObserver observer, RuleExecutionScope executionScope,
                      Runnable durableCommitGuard, Map<String, String> stateCompatibilityVersions) {
        this(rules, sinks, suppressor, observer, executionScope, durableCommitGuard,
                stateCompatibilityVersions, Map.of());
    }

    /**
     * Create an engine that also knows each rule's declared grouping dimension.
     * The engine compares it with the dimension the event actually routes on so
     * a partial-state rule is observable instead of only documented.
     */
    public RuleEngine(List<Rule> rules, List<AlertSink> sinks, Suppressor suppressor,
                      RuleProcessingObserver observer, RuleExecutionScope executionScope,
                      Runnable durableCommitGuard, Map<String, String> stateCompatibilityVersions,
                      Map<String, RoutingDimension> routingDimensions) {
        this(rules, sinks, suppressor, observer, executionScope, durableCommitGuard,
                stateCompatibilityVersions, routingDimensions, Map.of());
    }

    /** Definition fingerprints include output metadata, not only state compatibility. */
    public RuleEngine(List<Rule> rules, List<AlertSink> sinks, Suppressor suppressor,
                      RuleProcessingObserver observer, RuleExecutionScope executionScope,
                      Runnable durableCommitGuard, Map<String, String> stateCompatibilityVersions,
                      Map<String, RoutingDimension> routingDimensions, Map<String, String> ruleDefinitions) {
        this.rulesRef = new AtomicReference<>(List.copyOf(rules));
        this.sinks = List.copyOf(sinks);
        this.suppressor = suppressor;
        this.observer = observer == null ? RuleProcessingObserver.NOOP : observer;
        this.executionScope = executionScope == null ? RuleExecutionScope.NOOP : executionScope;
        this.durableCommitGuard = durableCommitGuard;
        this.stateCompatibilityVersions = stateCompatibilityVersions == null
                ? Map.of() : Map.copyOf(stateCompatibilityVersions);
        this.routingDimensions = routingDimensions == null ? Map.of() : Map.copyOf(routingDimensions);
        this.ruleDefinitions = ruleDefinitions == null ? Map.of() : Map.copyOf(ruleDefinitions);
        matchConfiguredVersions(rulesRef.get());
    }

    public void start() {
        lifecycle.writeLock().lock();
        try {
            if (!running) throw new IllegalStateException("detection engine is closed");
            if (worker != null && worker.isAlive()) return;
            worker = Thread.startVirtualThread(this::loop);
        } finally {
            lifecycle.writeLock().unlock();
        }
    }

    /**
     * Rebuild stateful rule windows without replaying historical alerts.
     * Historical rows supplied here are completed durable events only.
     */
    public void restore(List<SecurityEvent> history) {
        if (history == null || history.isEmpty()) return;
        stateLock.lock();
        try {
            for (SecurityEvent event : history) {
                if (DetectionDelivery.isRouted(event)
                        && DetectionDelivery.kind(event) != DetectionDelivery.Kind.STATEFUL) {
                    continue;
                }
                List<Rule> selected = rulesFor(event);
                for (Rule rule : selected) rule.accept(event);
                for (Rule rule : selected) rule.drain();
            }
        } finally {
            stateLock.unlock();
        }
        log.info("Detection rule state restored events={}", history.size());
    }

    private boolean checkpointValid = true;
    private static final int COMMIT_BATCH_SIZE = Math.max(1,
            Math.min(64, Integer.getInteger("socp.rule.commit-batch-size", 32)));
    private static final long COMMIT_BATCH_UNDO_BYTES = 4L * 1024 * 1024;

    private void loop() {
        WorkItem carry = null;
        while (true) {
            try {
                WorkItem item = carry == null ? queue.take() : carry;
                if (carry == null) queuedEvents.release(item.weight());
                carry = null;
                if (item.event() == POISON_EVENT) break;
                if (item.event() == IDLE_BARRIER_EVENT) {
                    if (item.completion() != null) item.completion().complete(null);
                    continue;
                }
                Throwable cancelled = orderedFailure(item);
                if (cancelled != null) {
                    notifyFailure(item.event(), cancelled);
                    item.completion().completeExceptionally(cancelled);
                    continue;
                }
                if (batchEligible(item)) {
                    carry = processBatch(item);
                    continue;
                }
                if (!item.batch().isEmpty()) {
                    processAtomicBatches(item);
                    continue;
                }
                try {
                    process(item);
                    if (item.completion() != null) item.completion().complete(null);
                } catch (Throwable ex) {
                    Throwable reported = failOrderedBatch(item, ex);
                    notifyFailure(item.event(), reported);
                    if (item.completion() != null) {
                        item.completion().completeExceptionally(reported);
                    } else {
                        log.error("Alert processing failed eventId={}: {}",
                                item.event().id(), ex.getMessage(), ex);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private boolean batchEligible(WorkItem item) {
        return item.event() != POISON_EVENT && item.event() != IDLE_BARRIER_EVENT && item.durable()
                && item.batch().isEmpty()
                && (commitGuard(item) == null || commitGuard(item) instanceof OrderedCommitGuard)
                && sinks.size() == 1 && sinks.getFirst() instanceof BatchEventAlertSink sink
                && sink.supportsAtomicBatch();
    }

    private record Prepared(WorkItem item, DetectionResult result,
                            Map<StatefulRule, StateMutation> undo) { }

    /**
     * Prepare in event order, then acknowledge only after one atomic sink commit.
     * Stop at the first alert candidate: only that final event reserves suppression
     * keys, so batching cannot change within-window suppression decisions.
     */
    private WorkItem processBatch(WorkItem first) {
        List<Prepared> prepared = new ArrayList<>();
        WorkItem current = first;
        WorkItem carry = null;
        Map<StatefulRule, StateMutation> currentUndo = null;
        Suppressor.Batch suppression = null;
        Throwable failure = null;
        boolean committed = false;
        long undoBytes = 0;
        var sharedEvidence = new com.socp.rule.state.StateUndoBudget();
        stateLock.lock();
        long preparationStarted = System.nanoTime();
        boolean preparationRecorded = false;
        try {
            while (true) {
                Throwable cancelled = orderedFailure(current);
                if (cancelled != null) throw cancelled;
                SecurityEvent event = current.event();
                List<Rule> selected = rulesFor(event);
                currentUndo = beginMutations(selected);
                List<Alert> candidates;
                DetectionResult result;
                try (RuleExecutionScope.Scope ignored = current.scope().open(event)) {
                    candidates = evaluateRules(event, currentUndo, selected);
                    if (!candidates.isEmpty() && suppressor != null) suppression = suppressor.begin(candidates);
                    List<Alert> emitted = suppression == null ? List.copyOf(candidates) : suppression.alerts();
                    suppressedCount.addAndGet(Math.max(0, candidates.size() - emitted.size()));
                    notifyEvaluationCompleted(event, emitted.size());
                    result = new DetectionResult(event, current.inputPosition(), ruleVersions(selected),
                            stateChanges(currentUndo, selected), candidates, emitted,
                            suppressor == null ? DetectionResult.SuppressionDecision.none(candidates, emitted)
                                    : DetectionResult.SuppressionDecision.window(candidates, emitted),
                            DetectionDelivery.isRouted(event) ? DetectionDelivery.deliveryId(event) : event.scopedId());
                }
                for (StateMutation mutation : currentUndo.values()) {
                    undoBytes += mutation.retainedBytes(sharedEvidence);
                    mutation.detach();
                }
                prepared.add(new Prepared(current, result, currentUndo));
                currentUndo = null;
                if (!candidates.isEmpty() || prepared.size() >= COMMIT_BATCH_SIZE
                        || undoBytes >= COMMIT_BATCH_UNDO_BYTES) break;
                WorkItem next = queue.poll(1, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (next == null) break;
                queuedEvents.release(next.weight());
                if (!batchEligible(next) || orderedFailure(next) != null) { carry = next; break; }
                current = next;
            }
            // Admission can fail while the worker prepares an earlier prefix.
            // Reject that still-uncommitted prefix before any durable sink call.
            for (Prepared item : prepared) {
                Throwable cancelled = orderedFailure(item.item());
                if (cancelled != null) throw cancelled;
            }
            RuleProcessingObserver.notifyOperation(observer, RuleProcessingObserver.Operation.BATCH_PREPARATION,
                    prepared.size(), System.nanoTime() - preparationStarted, true);
            preparationRecorded = true;
            BatchEventAlertSink sink = (BatchEventAlertSink) sinks.getFirst();
            WorkItem finalItem = prepared.getLast().item();
            // Only the final event can emit candidates. Preserve its tenant and
            // trace through the transaction and any resulting alert outbox row.
            try (RuleExecutionScope.Scope ignored = finalItem.scope().open(finalItem.event())) {
                long commitStarted = System.nanoTime();
                boolean acknowledged = false;
                try {
                    sink.publishBatch(prepared.stream().map(item ->
                            new BatchEventAlertSink.Entry(item.result(), commitGuard(item.item()),
                                    item.item().scope())).toList());
                    acknowledged = true;
                } finally {
                    RuleProcessingObserver.notifyOperation(observer, RuleProcessingObserver.Operation.BATCH_COMMIT,
                            prepared.size(), System.nanoTime() - commitStarted, acknowledged);
                }
            }
            committed = true;
            if (suppression != null) suppression.commit();
            // Advance every position before completing any future: a checkpoint
            // triggered by the first completion must include the entire batch.
            for (Prepared item : prepared) {
                try (RuleExecutionScope.Scope ignored = item.item().scope().open(item.result().event())) {
                    if (item.item().onDurable() != null) item.item().onDurable().run();
                    alertCount.addAndGet(item.result().alerts().size());
                    notifyDurableSinksCompleted(item.result().event(), item.result().alerts().size());
                }
            }
        } catch (Throwable caught) {
            // Publish every affected barrier before completing even the first
            // future: its caller may immediately begin settling/retrying a group.
            for (Prepared item : prepared) failOrderedBatch(item.item(), caught);
            failOrderedBatch(current, caught);
            if (!preparationRecorded) {
                RuleProcessingObserver.notifyOperation(observer, RuleProcessingObserver.Operation.BATCH_PREPARATION,
                        prepared.size(), System.nanoTime() - preparationStarted, false);
            }
            failure = caught;
            discardPendingAlerts();
            if (committed) {
                // Durable truth won. Keep committed state, but prevent an incomplete
                // position callback from creating a checkpoint ahead of its vector.
                checkpointValid = false;
            } else {
                if (currentUndo != null) {
                    try { restoreMutableStates(currentUndo); }
                    catch (RuntimeException rollbackFailure) { failure.addSuppressed(rollbackFailure); }
                    currentUndo.values().forEach(StateMutation::close);
                    currentUndo = null;
                }
                for (int i = prepared.size() - 1; i >= 0; i--) {
                    try { restoreMutableStates(prepared.get(i).undo()); }
                    catch (RuntimeException rollbackFailure) { failure.addSuppressed(rollbackFailure); }
                }
            }
            if (caught instanceof InterruptedException) Thread.currentThread().interrupt();
        } finally {
            try {
                if (currentUndo != null) currentUndo.values().forEach(StateMutation::close);
                for (Prepared item : prepared) item.undo().values().forEach(StateMutation::close);
                if (suppression != null) suppression.close();
            } finally {
                sharedEvidence.close();
                stateLock.unlock();
            }
        }
        for (Prepared item : prepared) {
            if (failure == null) item.item().completion().complete(null);
            else {
                Throwable reported = failOrderedBatch(item.item(), failure);
                notifyFailure(item.item().event(), reported);
                item.item().completion().completeExceptionally(reported);
            }
        }
        if (failure != null && (prepared.isEmpty() || prepared.getLast().item() != current)) {
            Throwable reported = failOrderedBatch(current, failure);
            notifyFailure(current.event(), reported);
            current.completion().completeExceptionally(reported);
        }
        return carry;
    }

    public boolean supportsAtomicBatch() {
        return sinks.size() == 1 && sinks.getFirst() instanceof BatchEventAlertSink sink
                && sink.supportsAtomicBatch();
    }

    /** Coalesce queued atomic work without splitting any caller's atomic boundary. */
    private void processAtomicBatches(WorkItem first) {
        var batches = new ArrayList<WorkItem>();
        batches.add(first);
        appendQueuedAtomicBatches(batches);
        completeAtomicBatches(batches, true);
    }

    /** Also called between preparations so arrivals can share the pending commit. */
    private void appendQueuedAtomicBatches(List<WorkItem> batches) {
        WorkItem first = batches.getFirst();
        int events = batches.stream().mapToInt(item -> item.batch().size()).sum();
        if (events < MAX_COMMIT_EVENTS && batches.size() < 64 && atomicBatchMergeable(first)) {
            String tenant = first.event().requireTenantId();
            var identities = new java.util.HashSet<String>();
            batches.forEach(item -> item.batch().forEach(input ->
                    identities.add(DetectionDelivery.deliveryId(input.event()))));
            // Each original batch contributes at most one guard. Keep the same
            // 64-guard and 256-event bounds as the durable sink contract.
            while (batches.size() < 64 && events < MAX_COMMIT_EVENTS) {
                WorkItem next = queue.peek();
                if (next == null || !atomicBatchMergeable(next)
                        || !tenant.equals(next.event().requireTenantId())
                        || events + next.batch().size() > MAX_COMMIT_EVENTS
                        || next.batch().stream().anyMatch(input ->
                                identities.contains(DetectionDelivery.deliveryId(input.event())))) break;
                if (!queue.remove(next)) break;
                queuedEvents.release(next.weight());
                batches.add(next);
                events += next.batch().size();
                next.batch().forEach(input -> identities.add(DetectionDelivery.deliveryId(input.event())));
            }
        }
    }

    private boolean atomicBatchMergeable(WorkItem item) {
        return !item.batch().isEmpty()
                && (commitGuard(item) == null || commitGuard(item) instanceof OrderedCommitGuard);
    }

    private void completeAtomicBatches(List<WorkItem> batches, boolean coalesce) {
        try {
            processAtomicBatch(batches, coalesce);
            // All durable position callbacks run before the first completion
            // can checkpoint the engine state shared by the combined commit.
            batches.forEach(item -> item.completion().complete(null));
        } catch (AtomicUndoBudgetExceeded budget) {
            if (batches.size() > 1 && budget.getSuppressed().length == 0) {
                // No sink ran and all state was restored. Individually valid
                // batches must not fail merely because their combined undo grew.
                batches.forEach(item -> completeAtomicBatches(List.of(item), false));
            } else {
                failAtomicBatches(batches, budget);
            }
        } catch (Throwable failure) {
            failAtomicBatches(batches, failure);
        }
    }

    private void failAtomicBatches(List<WorkItem> batches, Throwable failure) {
        for (WorkItem item : batches) {
            Throwable reported = failOrderedBatch(item, failure);
            notifyFailure(item.event(), reported);
            item.completion().completeExceptionally(reported);
        }
    }

    private static final class AtomicUndoBudgetExceeded extends IllegalStateException {
        private AtomicUndoBudgetExceeded() { super("atomic batch exceeds the retained undo budget"); }
    }

    /** Explicit batches retain one atomic boundary, including all suppression decisions. */
    private void processAtomicBatch(List<WorkItem> batchItems, boolean coalesce) {
        WorkItem batchItem = batchItems.getFirst();
        List<Prepared> prepared = new ArrayList<>();
        List<Runnable> guards = new ArrayList<>();
        Map<StatefulRule, StateMutation> currentUndo = null;
        boolean committed = false;
        long undoBytes = 0;
        var sharedEvidence = new com.socp.rule.state.StateUndoBudget();
        stateLock.lock();
        long preparationStarted = System.nanoTime();
        boolean preparationRecorded = false;
        try {
            if (!supportsAtomicBatch()) throw new IllegalStateException("atomic batch sink unavailable");
            for (int batchIndex = 0; batchIndex < batchItems.size(); batchIndex++) {
                WorkItem source = batchItems.get(batchIndex);
                boolean first = true;
                for (BatchEvent input : source.batch()) {
                    guards.add(first ? commitGuard(source) : null);
                    first = false;
                    WorkItem item = new WorkItem(input.event(), null, true, null,
                            source.durableCommitGuard(), input.position(), input.scope(), null);
                    List<Rule> selected = rulesFor(input.event());
                    currentUndo = beginMutations(selected);
                    DetectionResult result;
                    try (RuleExecutionScope.Scope ignored = input.scope().open(input.event())) {
                        List<Alert> candidates = evaluateRules(input.event(), currentUndo, selected);
                        result = new DetectionResult(input.event(), input.position(), ruleVersions(selected),
                                stateChanges(currentUndo, selected), candidates, candidates,
                                suppressor != null && candidates.isEmpty()
                                        ? DetectionResult.SuppressionDecision.window(candidates, candidates)
                                        : DetectionResult.SuppressionDecision.none(candidates, candidates),
                                DetectionDelivery.isRouted(input.event())
                                        ? DetectionDelivery.deliveryId(input.event()) : input.event().scopedId());
                    }
                    for (StateMutation mutation : currentUndo.values()) {
                        undoBytes += mutation.retainedBytes(sharedEvidence);
                        mutation.detach();
                    }
                    prepared.add(new Prepared(item, result, currentUndo));
                    currentUndo = null;
                    if (undoBytes > COMMIT_BATCH_UNDO_BYTES) throw new AtomicUndoBudgetExceeded();
                }
                // Evaluation can outlast journal preclaims on sibling lanes.
                // Drain their ready work before paying another commit round trip.
                // Overflow fallback must keep each original group isolated.
                if (coalesce) appendQueuedAtomicBatches(batchItems);
            }
            // Reserve all touched stripes in a fixed order only after evaluation.
            // A failed durable transaction must not consume a suppression window.
            List<Alert> candidates = prepared.stream().flatMap(item -> item.result().candidates().stream()).toList();
            try (Suppressor.Transaction suppression = suppressor == null
                    ? null : suppressor.beginTransaction(candidates)) {
                List<BatchEventAlertSink.Entry> entries = new ArrayList<>(prepared.size());
                for (Prepared item : prepared) {
                    DetectionResult evaluated = item.result();
                    try (RuleExecutionScope.Scope ignored = item.item().scope().open(evaluated.event());
                         Suppressor.Batch reservation = suppressor == null || evaluated.candidates().isEmpty()
                                 ? null : suppressor.begin(evaluated.candidates())) {
                        List<Alert> emitted = reservation == null ? evaluated.candidates() : reservation.alerts();
                        if (emitted.size() < evaluated.candidates().size()) {
                            suppressedCount.addAndGet(evaluated.candidates().size() - emitted.size());
                        }
                        notifyEvaluationCompleted(evaluated.event(), emitted.size());
                        DetectionResult result = reservation == null ? evaluated : new DetectionResult(evaluated.event(), evaluated.inputPosition(),
                                evaluated.ruleVersions(), evaluated.stateChanges(), evaluated.candidates(), emitted,
                                DetectionResult.SuppressionDecision.window(evaluated.candidates(), emitted),
                                evaluated.idempotencyKey());
                        entries.add(new BatchEventAlertSink.Entry(result,
                                guards.get(entries.size()), item.item().scope()));
                        if (reservation != null) reservation.commit();
                    }
                }
                RuleProcessingObserver.notifyOperation(observer, RuleProcessingObserver.Operation.BATCH_PREPARATION,
                        prepared.size(), System.nanoTime() - preparationStarted, true);
                preparationRecorded = true;
                try (RuleExecutionScope.Scope ignored = batchItem.scope().open(batchItem.event())) {
                    long commitStarted = System.nanoTime();
                    boolean acknowledged = false;
                    try {
                        ((BatchEventAlertSink) sinks.getFirst()).publishBatch(List.copyOf(entries));
                        acknowledged = true;
                    } finally {
                        RuleProcessingObserver.notifyOperation(observer, RuleProcessingObserver.Operation.BATCH_COMMIT,
                                entries.size(), System.nanoTime() - commitStarted, acknowledged);
                    }
                }
                committed = true;
                if (suppression != null) suppression.commit();
                for (BatchEventAlertSink.Entry entry : entries) {
                    try (RuleExecutionScope.Scope ignored = entry.scope().open(entry.result().event())) {
                        alertCount.addAndGet(entry.result().alerts().size());
                        notifyDurableSinksCompleted(entry.result().event(), entry.result().alerts().size());
                    }
                }
                for (WorkItem source : batchItems) {
                    try (RuleExecutionScope.Scope ignored = source.scope().open(source.event())) {
                        if (source.onDurable() != null) source.onDurable().run();
                    }
                }
            }
        } catch (RuntimeException | Error failure) {
            if (!preparationRecorded) {
                RuleProcessingObserver.notifyOperation(observer, RuleProcessingObserver.Operation.BATCH_PREPARATION,
                        prepared.size(), System.nanoTime() - preparationStarted, false);
            }
            discardPendingAlerts();
            if (committed) {
                checkpointValid = false;
            } else {
                if (currentUndo != null) {
                    try { restoreMutableStates(currentUndo); }
                    catch (RuntimeException rollback) { failure.addSuppressed(rollback); }
                }
                for (int i = prepared.size() - 1; i >= 0; i--) {
                    try { restoreMutableStates(prepared.get(i).undo()); }
                    catch (RuntimeException rollback) { failure.addSuppressed(rollback); }
                }
            }
            throw failure;
        } finally {
            try {
                if (currentUndo != null) currentUndo.values().forEach(StateMutation::close);
                for (Prepared item : prepared) item.undo().values().forEach(StateMutation::close);
            } finally {
                sharedEvidence.close();
                stateLock.unlock();
            }
        }
    }

    private void process(WorkItem item) {
        stateLock.lock();
        try {
            SecurityEvent event = item.event();
            List<Rule> selected = rulesFor(event);
            Map<StatefulRule, StateMutation> before = item.durable()
                    ? beginMutations(selected) : Map.of();
            try {
                try (RuleExecutionScope.Scope ignored = item.scope().open(event)) {
                    processInScope(item, event, before, selected);
                }
                // Position bookkeeping is deliberately inside the same
                // critical section as state mutation. A checkpoint can
                // therefore never capture rule bytes ahead of its watermark.
                if (item.onDurable() != null) item.onDurable().run();
            } catch (RuntimeException | Error failure) {
                // Candidate alerts are not covered by the serialized state
                // snapshot. Without this drain, an alert a rule emitted before
                // it failed would be delivered against the next event.
                discardPendingAlerts();
                if (item.durable() && !before.isEmpty()) {
                    try {
                        restoreMutableStates(before);
                    } catch (RuntimeException rollbackFailure) {
                        failure.addSuppressed(rollbackFailure);
                        log.error("Unable to roll back detection state eventId={}: {}",
                                event.id(), rollbackFailure.getMessage(), rollbackFailure);
                    }
                }
                throw failure;
            } finally {
                before.values().forEach(StateMutation::close);
            }
        } finally {
            stateLock.unlock();
        }
    }

    /** Discard every candidate alert accumulated since the last drain. */
    private void discardPendingAlerts() {
        for (Rule rule : rulesRef.get()) {
            try {
                rule.drain();
            } catch (RuntimeException drainFailure) {
                log.warn("Unable to discard candidate alerts ruleId={}: {}",
                        rule.id(), drainFailure.getMessage());
            }
        }
    }

    private void processInScope(WorkItem item, SecurityEvent event,
                                Map<StatefulRule, StateMutation> before,
                                List<Rule> rules) {
        List<Alert> candidates = evaluateRules(event, before, rules);
        try (Suppressor.Batch batch = suppressor == null ? null : suppressor.begin(candidates)) {
            List<Alert> emitted = batch == null ? List.copyOf(candidates) : batch.alerts();
            suppressedCount.addAndGet(Math.max(0, candidates.size() - emitted.size()));
            notifyEvaluationCompleted(event, emitted.size());
            DetectionResult result = new DetectionResult(
                    event,
                    item.inputPosition(),
                    ruleVersions(rules),
                    stateChanges(before, rules),
                    candidates,
                    emitted,
                    batch == null
                            ? DetectionResult.SuppressionDecision.none(candidates, emitted)
                            : DetectionResult.SuppressionDecision.window(candidates, emitted),
                    DetectionDelivery.isRouted(event)
                            ? DetectionDelivery.deliveryId(event) : event.scopedId());
            boolean delivered = true;
            boolean eventAwareBoundary = false;
            // Atomic sinks check and hold the database fence themselves.
            // Legacy sinks still need the surrounding compatibility guards.
            boolean atomicSinks = !sinks.isEmpty() && sinks.stream().allMatch(
                    sink -> sink instanceof EventAlertSink eventSink && eventSink.ownsFencedTransaction());
            requireOrderedBatchActive(item);
            if (!atomicSinks) runCommitGuard(item);
            for (AlertSink sink : sinks) {
                try {
                    if (sink instanceof EventAlertSink eventSink) {
                        eventAwareBoundary = true;
                        eventSink.publish(result, commitGuard(item));
                    } else {
                        for (Alert alert : emitted) sink.publish(alert);
                    }
                } catch (RuntimeException ex) {
                    delivered = false;
                    if (item.durable()) throw ex;
                    log.error("Alert sink failed eventId={} alerts={}: {}",
                            event.id(), emitted.size(), ex.getMessage(), ex);
                }
            }
            if (delivered) {
                // Event-aware sinks own the transaction that contains the
                // second fence check and journal completion. Legacy sinks do
                // not have that boundary, so retain the post-sink check for
                // them before committing suppression state.
                if (!eventAwareBoundary) runCommitGuard(item);
                if (batch != null) batch.commit();
                alertCount.addAndGet(emitted.size());
                notifyDurableSinksCompleted(event, emitted.size());
            }
        }
    }

    private List<Alert> evaluateRules(SecurityEvent event, Map<StatefulRule, StateMutation> before,
                                     List<Rule> rules) {
        eventCount.incrementAndGet();
        if (!DetectionDelivery.isRouted(event)) observeRoutingDimensions(event);
        for (Rule rule : rules) {
            if (ruleCircuitOpen(rule)) {
                log.warn("Skipping isolated detection rule ruleId={} eventId={}", rule.id(), event.id());
                continue;
            }
            acceptRule(rule, event, before);
        }

        List<Alert> candidates = new ArrayList<>();
        for (Rule rule : rules) candidates.addAll(rule.drain());
        return candidates;
    }

    /**
     * Evaluate one rule with its own rollback boundary. A permanently bad
     * rule must not prevent healthy rules from producing a durable result for
     * the same event; transient failures still escape to the caller so the
     * event remains retryable.
     *
     * @param durableBefore event-local undo boundaries shared with whole-event
     *        rollback. Non-durable calls create a boundary for this rule only.
     */
    private void acceptRule(Rule rule, SecurityEvent event, Map<StatefulRule, StateMutation> durableBefore) {
        StateMutation before = null;
        boolean localMutation = false;
        if (rule instanceof StatefulRule stateful) {
            before = durableBefore.get(stateful);
            if (before == null) {
                before = stateful.beginMutation();
                localMutation = true;
            }
        }
        try {
            boolean instrumented = observer != RuleProcessingObserver.NOOP;
            long started = instrumented ? System.nanoTime() : 0L;
            rule.accept(event);
            if (instrumented) {
                notifyRuleEvaluated(rule.id(), System.nanoTime() - started);
            }
            ruleCircuits.computeIfAbsent(rule.id(), ignored -> new RuleCircuitState()).success();
        } catch (RuntimeException failure) {
            if (before != null && rule instanceof StatefulRule stateful) {
                try {
                    before.rollback();
                } catch (RuntimeException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                    throw failure;
                }
            }
            // A failed rule may have emitted a candidate before throwing. It
            // must not leak that candidate into the next event.
            rule.drain();
            RuleCircuitState circuit = ruleCircuits.computeIfAbsent(
                    rule.id(), ignored -> new RuleCircuitState());
            boolean opened = circuit.failure(failure,
                    failure instanceof IllegalArgumentException);
            if (opened) {
                log.error("Detection rule isolated ruleId={} eventId={} failures={} reason={}",
                        rule.id(), event.id(), circuit.failures(), failure.getMessage());
                return;
            }
            throw failure;
        } finally {
            if (localMutation) before.close();
        }
    }

    /**
     * Report a rule whose declared grouping dimension is not the dimension this
     * event routes on, so the state it accumulates is only a fragment of the
     * entity's history. The check costs one routing resolution per event and is
     * reported at most once per rule per rule window, which keeps it usable on
     * the event path without bounding alert volume.
     */
    private void observeRoutingDimensions(SecurityEvent event) {
        if (routingDimensions.isEmpty()) return;
        String eventField = null;
        for (Map.Entry<String, RoutingDimension> declared : routingDimensions.entrySet()) {
            RoutingDimension dimension = declared.getValue();
            if (dimension == null || dimension.declaredField() == null
                    || dimension.declaredField().isBlank()) continue;
            if (DetectionRoutingKey.isPartitionLocal(event, dimension.declaredField())) continue;
            if (eventField == null) {
                eventField = DetectionRoutingKey.field(event.source(), event.host(), event.fields());
            }
            RoutingMismatchState state = routingMismatches.computeIfAbsent(
                    declared.getKey(), ignored -> new RoutingMismatchState());
            if (!state.windowElapsed(dimension.reportIntervalSeconds())) continue;
            routingMismatchWindows.incrementAndGet();
            log.warn("Detection rule state is not partition-local ruleId={} declaredGrouping={} "
                            + "eventRoutingField={} eventId={}",
                    declared.getKey(), dimension.declaredField(), eventField, event.id());
            notifyRoutingMismatch(event, declared.getKey(), dimension.declaredField(), eventField);
        }
    }

    private void notifyRoutingMismatch(SecurityEvent event, String ruleId,
                                       String declaredField, String eventField) {
        try {
            observer.routingMismatched(event, ruleId, declaredField, eventField);
        } catch (RuntimeException metricsFailure) {
            log.debug("Rule processing observer failed at routing diagnostic: {}",
                    metricsFailure.getMessage());
        }
    }

    private static final class RoutingMismatchState {
        private long lastReportNanos;
        private long reports;

        /** True once per reporting interval; a window without this event stays quiet. */
        private synchronized boolean windowElapsed(long reportIntervalSeconds) {
            long now = System.nanoTime();
            long interval = TimeUnit.SECONDS.toNanos(Math.max(1L, reportIntervalSeconds));
            if (lastReportNanos != 0L && now - lastReportNanos < interval) return false;
            lastReportNanos = now;
            reports++;
            return true;
        }

        private synchronized long reports() {
            return reports;
        }
    }

    private boolean ruleCircuitOpen(Rule rule) {
        RuleCircuitState circuit = ruleCircuits.get(rule.id());
        return circuit != null && circuit.open();
    }

    private Map<StatefulRule, StateMutation> beginMutations(List<Rule> rules) {
        Map<StatefulRule, StateMutation> before = new java.util.LinkedHashMap<>();
        try {
            for (Rule rule : rules) {
                if (rule instanceof StatefulRule stateful) before.put(stateful, stateful.beginMutation());
            }
            return before;
        } catch (RuntimeException | Error failure) {
            before.values().forEach(StateMutation::close);
            throw failure;
        }
    }

    /**
     * Routed deliveries deliberately split execution classes. Stateless rules
     * execute only on the singleton STATELESS copy; a STATEFUL copy executes
     * only rules that own its grouping dimension. Legacy/direct events retain
     * the original all-rules behavior for migration and focused tests.
     */
    private List<Rule> rulesFor(SecurityEvent event) {
        List<Rule> rules = rulesRef.get();
        if (!DetectionDelivery.isRouted(event)) return rules;
        DetectionDelivery.Kind kind = DetectionDelivery.kind(event);
        if (kind == DetectionDelivery.Kind.STATELESS) {
            return rules.stream().filter(rule -> !(rule instanceof StatefulRule)).toList();
        }
        if (kind != DetectionDelivery.Kind.STATEFUL) return List.of();
        String dimension = DetectionDelivery.dimension(event);
        if (dimension == null || dimension.isBlank()) return List.of();
        return rules.stream()
                .filter(StatefulRule.class::isInstance)
                .filter(rule -> {
                    RoutingDimension declared = routingDimensions.get(rule.id());
                    return declared != null && dimension.equals(declared.declaredField());
                })
                .toList();
    }

    // Called when a catalog is installed, under the same state lock as evaluation.
    // A routed subset or a plugin supplying a live stateVersion still uses its own rules.
    private void matchConfiguredVersions(List<Rule> catalog) {
        var ids = catalog.stream().map(Rule::id).collect(java.util.stream.Collectors.toSet());
        rulesWithConfiguredVersions = ids.equals(stateCompatibilityVersions.keySet()) ? catalog : null;
    }

    private Map<String, String> ruleVersions(List<Rule> rules) {
        if (rules == rulesWithConfiguredVersions) return stateCompatibilityVersions;
        Map<String, String> versions = new java.util.LinkedHashMap<>();
        for (Rule rule : rules) {
            if (rule == null) continue;
            if (stateCompatibilityVersions.containsKey(rule.id())) {
                versions.put(rule.id(), stateCompatibilityVersions.get(rule.id()));
            } else if (rule instanceof StatefulRule stateful) {
                versions.put(rule.id(), stateful.stateVersion());
            } else {
                versions.put(rule.id(), "stateless-v1");
            }
        }
        return Map.copyOf(versions);
    }

    private List<DetectionResult.StateChange> stateChanges(Map<StatefulRule, StateMutation> before,
                                                            List<Rule> rules) {
        if (before == null || before.isEmpty()) return List.of();
        List<DetectionResult.StateChange> changes = new ArrayList<>();
        for (Rule rule : rules) {
            if (rule instanceof StatefulRule stateful) changes.add(before.get(stateful).change(rule.id()));
        }
        return List.copyOf(changes);
    }

    private void restoreMutableStates(Map<StatefulRule, StateMutation> before) {
        RuntimeException failure = null;
        for (StateMutation mutation : before.values()) {
            try { mutation.rollback(); }
            catch (RuntimeException rollbackFailure) {
                if (failure == null) failure = rollbackFailure;
                else failure.addSuppressed(rollbackFailure);
            }
        }
        if (failure != null) throw failure;
    }

    private Runnable commitGuard(WorkItem item) {
        return item.durableCommitGuard() == null ? durableCommitGuard : item.durableCommitGuard();
    }

    private void runCommitGuard(WorkItem item) {
        Runnable guard = commitGuard(item);
        if (guard != null) guard.run();
    }

    private void notifyEvaluationCompleted(SecurityEvent event, int emittedAlerts) {
        try {
            observer.evaluationCompleted(event, emittedAlerts);
        } catch (RuntimeException metricsFailure) {
            log.debug("Rule processing observer failed at evaluation boundary: {}", metricsFailure.getMessage());
        }
    }

    private void notifyRuleEvaluated(String ruleId, long nanos) {
        try {
            observer.ruleEvaluated(ruleId, nanos);
        } catch (RuntimeException metricsFailure) {
            log.debug("Rule processing observer failed at rule boundary ruleId={}: {}",
                    ruleId, metricsFailure.getMessage());
        }
    }

    private void notifyDurableSinksCompleted(SecurityEvent event, int emittedAlerts) {
        try {
            observer.durableSinksCompleted(event, emittedAlerts);
        } catch (RuntimeException metricsFailure) {
            log.debug("Rule processing observer failed at durable boundary: {}", metricsFailure.getMessage());
        }
    }

    private void notifyFailure(SecurityEvent event, Throwable failure) {
        try {
            observer.processingFailed(event, failure);
        } catch (RuntimeException metricsFailure) {
            log.debug("Rule processing observer failed at failure boundary: {}", metricsFailure.getMessage());
        }
    }

    /** Legacy non-blocking ingestion API. */
    public boolean ingest(SecurityEvent event) {
        return submit(event, false, null).accepted();
    }

    /** Submit an event and complete after durable sinks have finished. */
    public CompletableFuture<Void> ingestAndAwait(SecurityEvent event) {
        return ingestAndAwait(event, null);
    }

    /** Submit an event and run the callback before the completion signal. */
    public CompletableFuture<Void> ingestAndAwait(SecurityEvent event, Runnable onDurable) {
        return ingestAndAwait(event, onDurable, null);
    }

    /** Submit a durable event with an ownership guard specific to its state unit. */
    public CompletableFuture<Void> ingestAndAwait(SecurityEvent event, Runnable onDurable,
                                                  Runnable durableCommitGuard) {
        return ingestAndAwait(event, DetectionResult.InputPosition.unknown(), onDurable,
                durableCommitGuard);
    }

    /** Submit a durable event with its transport position attached to the result. */
    public CompletableFuture<Void> ingestAndAwait(SecurityEvent event,
                                                  DetectionResult.InputPosition inputPosition,
                                                  Runnable onDurable,
                                                  Runnable durableCommitGuard) {
        return submit(event, true, onDurable, durableCommitGuard, inputPosition).completion();
    }

    /** Submit one member of a bounded, single-engine ordered admission group. */
    public CompletableFuture<Void> ingestAndAwait(SecurityEvent event,
                                                  DetectionResult.InputPosition inputPosition,
                                                  Runnable onDurable,
                                                  Runnable durableCommitGuard,
                                                  OrderedBatch orderedBatch) {
        return submit(event, true, onDurable, durableCommitGuard, inputPosition, orderedBatch).completion();
    }

    public Submission submit(SecurityEvent event, boolean durable) {
        return submit(event, durable, null);
    }

    public Submission submit(SecurityEvent event, boolean durable, Runnable onDurable) {
        return submit(event, durable, onDurable, null);
    }

    /** Submit with both a durable-position callback and a per-event fence. */
    public Submission submit(SecurityEvent event, boolean durable, Runnable onDurable,
                             Runnable durableCommitGuard) {
        return submit(event, durable, onDurable, durableCommitGuard,
                DetectionResult.InputPosition.unknown());
    }

    /** Submit with a transport position retained in the calculation result. */
    public Submission submit(SecurityEvent event, boolean durable, Runnable onDurable,
                             Runnable durableCommitGuard,
                             DetectionResult.InputPosition inputPosition) {
        return submit(event, durable, onDurable, durableCommitGuard, inputPosition, null);
    }

    private Submission submit(SecurityEvent event, boolean durable, Runnable onDurable,
                              Runnable durableCommitGuard,
                              DetectionResult.InputPosition inputPosition, OrderedBatch orderedBatch) {
        CompletableFuture<Void> completion = new CompletableFuture<>();
        if (orderedBatch != null && !orderedBatch.register(this)) {
            completion.completeExceptionally(orderedBatch.failure());
            return new Submission(false, completion);
        }
        WorkItem item = new WorkItem(event, completion, durable, onDurable, durableCommitGuard,
                inputPosition == null ? DetectionResult.InputPosition.unknown() : inputPosition,
                executionScope.capture(), orderedBatch);
        return enqueueItem(item);
    }

    /** One explicitly atomic batch; ordered admission groups may commit smaller prefixes. */
    public CompletableFuture<Void> ingestBatchAndAwait(List<BatchEvent> events, Runnable onDurable,
                                                       Runnable ownershipGuard) {
        if (events == null || events.isEmpty() || events.size() > MAX_BATCH_EVENTS) {
            throw new IllegalArgumentException("batch must contain 1.." + MAX_BATCH_EVENTS + " events");
        }
        if (!supportsAtomicBatch()) throw new IllegalStateException("atomic batch sink unavailable");
        List<BatchEvent> batch = List.copyOf(events);
        BatchEvent first = batch.getFirst();
        var ids = new java.util.HashSet<String>();
        for (BatchEvent input : batch) {
            if (!first.event().requireTenantId().equals(input.event().requireTenantId())
                    || !ids.add(DetectionDelivery.deliveryId(input.event()))) {
                throw new IllegalArgumentException("batch requires one tenant and unique delivery identities");
            }
        }
        CompletableFuture<Void> completion = new CompletableFuture<>();
        return enqueueItem(new WorkItem(first.event(), completion, true, onDurable, ownershipGuard,
                first.position(), first.scope(), null, batch)).completion();
    }

    private Submission enqueueItem(WorkItem item) {
        CompletableFuture<Void> completion = item.completion();
        boolean reserved = false;
        lifecycle.readLock().lock();
        try {
            if (!running) {
                completion.completeExceptionally(failOrderedBatch(item,
                        new IllegalStateException("detection engine is closed")));
                return new Submission(false, completion);
            }
            reserved = queuedEvents.tryAcquire(item.weight());
            if (!reserved) {
                try { reserved = queuedEvents.tryAcquire(item.weight(), 50, TimeUnit.MILLISECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
            if (reserved) {
                if (queue.offer(item)) return new Submission(true, completion);
                try {
                    if (queue.offer(item, 50, TimeUnit.MILLISECONDS)) return new Submission(true, completion);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        } finally {
            lifecycle.readLock().unlock();
        }
        if (reserved) queuedEvents.release(item.weight());
        dropCount.addAndGet(item.weight());
        completion.completeExceptionally(failOrderedBatch(item, new IllegalStateException("detection queue full")));
        return new Submission(false, completion);
    }

    private static Throwable orderedFailure(WorkItem item) {
        return item.orderedBatch() == null ? null : item.orderedBatch().failure();
    }

    private static Throwable failOrderedBatch(WorkItem item, Throwable failure) {
        if (item.orderedBatch() == null) return failure;
        item.orderedBatch().fail(failure);
        return item.orderedBatch().failure();
    }

    private static void requireOrderedBatchActive(WorkItem item) {
        Throwable failure = orderedFailure(item);
        if (failure instanceof Error error) throw error;
        if (failure instanceof RuntimeException runtime) throw runtime;
        if (failure != null) throw new java.util.concurrent.CompletionException(failure);
    }

    public double queueLoad() {
        return (double) (QUEUE_CAPACITY - queuedEvents.availablePermits()) / QUEUE_CAPACITY;
    }

    /**
     * Wait until every event accepted before this call has finished, leaving the
     * engine open to new work. A hot reload drains the live engine with this
     * before it reads the durable journal, so the replacement cannot miss a
     * completion that was still in flight - and unlike {@link #close()} the
     * engine survives a failed rebuild instead of taking the tenant down.
     *
     * @return true when the engine reached an idle point within the budget
     */
    public boolean awaitIdle(long timeoutMs) {
        if (!running) return true;
        long budget = Math.max(1L, timeoutMs);
        CompletableFuture<Void> barrier = new CompletableFuture<>();
        lifecycle.readLock().lock();
        try {
            if (!running) return true;
            WorkItem item = new WorkItem(IDLE_BARRIER_EVENT, barrier, false, null, null,
                    DetectionResult.InputPosition.unknown(), RuleExecutionScope.NOOP, null);
            if (!queue.offer(item, budget, TimeUnit.MILLISECONDS)) {
                log.warn("Detection engine is saturated; unable to schedule an idle barrier");
                return false;
            }
        } catch (InterruptedException interruption) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            lifecycle.readLock().unlock();
        }
        try {
            barrier.get(budget, TimeUnit.MILLISECONDS);
            return true;
        } catch (Exception incomplete) {
            log.warn("Detection engine did not drain within {} ms: {}", budget, incomplete.getMessage());
            return false;
        }
    }

    public void close() {
        boolean interrupted = false;
        lifecycle.writeLock().lock();
        try {
            if (!running) return;
            // Admission is now closed. Every item already in the queue is
            // before the poison marker and therefore receives its completion
            // signal before the worker exits.
            running = false;
            for (;;) {
                try {
                    queue.put(new WorkItem(POISON_EVENT, null, false, null, null,
                            DetectionResult.InputPosition.unknown(), RuleExecutionScope.NOOP, null));
                    break;
                } catch (InterruptedException interruption) {
                    // Closing without the marker can strand every accepted
                    // completion forever. Preserve the signal only after the
                    // marker is durably ordered behind accepted work.
                    interrupted = true;
                }
            }
        } finally {
            lifecycle.writeLock().unlock();
        }
        if (worker != null) {
            while (worker.isAlive()) {
                try {
                    worker.join();
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        }
        rulesRef.get().forEach(Rule::close);
        sinks.forEach(AlertSink::close);
        if (interrupted) Thread.currentThread().interrupt();
    }

    public void reload(List<Rule> newRules) {
        if (newRules == null) throw new IllegalArgumentException("rules are required");
        List<Rule> replacement = List.copyOf(newRules);
        stateLock.lock();
        try {
            List<Rule> old = rulesRef.getAndSet(replacement);
            matchConfiguredVersions(replacement);
            ruleCircuits.clear();
            routingMismatches.clear();
            old.forEach(Rule::close);
            log.info("Detection rules reloaded count={}", replacement.size());
        } finally {
            stateLock.unlock();
        }
    }

    /**
     * A drained live engine can retain unchanged state when rules are removed or
     * only stateless definitions change. New/changed stateful rules still require
     * durable recovery. The caller owns the tenant/shard admission write lock.
     */
    public boolean canReloadWithoutStateRecovery(RuleEngine prepared) {
        if (prepared == null || prepared == this || !running || !checkpointValid
                || !prepared.running || prepared.worker != null || !prepared.queue.isEmpty()) return false;
        Map<String, Rule> live = new java.util.HashMap<>();
        rulesRef.get().forEach(rule -> live.put(rule.id(), rule));
        if (live.values().stream().noneMatch(StatefulRule.class::isInstance)) return false;
        for (Rule rule : prepared.rulesRef.get()) {
            if (!(rule instanceof StatefulRule)) continue;
            Rule previous = live.get(rule.id());
            String definition = ruleDefinitions.get(rule.id());
            if (!(previous instanceof StatefulRule) || previous.getClass() != rule.getClass()
                    || definition == null || !definition.equals(prepared.ruleDefinitions.get(rule.id()))
                    || !stateCompatibilityVersion((StatefulRule) previous)
                        .equals(prepared.stateCompatibilityVersion((StatefulRule) rule))) return false;
        }
        return true;
    }

    /** Install a precompiled catalogue without copying unchanged mutable state. */
    public void reloadWithoutStateRecovery(RuleEngine prepared) {
        stateLock.lock();
        try {
            if (!canReloadWithoutStateRecovery(prepared)) {
                throw new IllegalArgumentException("rule update requires durable state recovery");
            }
            List<Rule> previous = rulesRef.get();
            Map<String, Rule> live = new java.util.HashMap<>();
            previous.forEach(rule -> live.put(rule.id(), rule));
            List<Rule> compiled = prepared.rulesRef.get();
            List<Rule> replacement = compiled.stream()
                    .map(rule -> rule instanceof StatefulRule ? live.get(rule.id()) : rule).toList();
            var retained = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Rule, Boolean>());
            retained.addAll(replacement);
            stateCompatibilityVersions = prepared.stateCompatibilityVersions;
            routingDimensions = prepared.routingDimensions;
            ruleDefinitions = prepared.ruleDefinitions;
            rulesRef.set(replacement);
            matchConfiguredVersions(replacement);
            // Transfer the compiled stateless rules; this never-started shell has
            // no worker/resources to close and must not close shared alert sinks.
            prepared.rulesRef.set(List.of());
            prepared.running = false;
            ruleCircuits.clear();
            routingMismatches.clear();
            java.util.stream.Stream.concat(previous.stream(), compiled.stream())
                    .filter(rule -> !retained.contains(rule)).forEach(rule -> {
                        try { rule.close(); }
                        catch (RuntimeException failure) {
                            log.warn("Retired rule cleanup failed ruleId={}: {}", rule.id(), failure.toString());
                        }
                    });
        } finally {
            stateLock.unlock();
        }
    }

    public List<Map<String, Object>> ruleStats() {
        return rulesRef.get().stream().map(rule -> {
            Map<String, Object> stats = new java.util.LinkedHashMap<>(rule.stats());
            RuleCircuitState circuit = ruleCircuits.get(rule.id());
            if (circuit != null) stats.putAll(circuit.stats());
            else {
                stats.put("ruleFailures", 0L);
                stats.put("ruleCircuit", "CLOSED");
            }
            RoutingDimension dimension = routingDimensions.get(rule.id());
            if (dimension != null) {
                stats.put("routingField", dimension.declaredField());
                RoutingMismatchState mismatch = routingMismatches.get(rule.id());
                stats.put("routingMismatchWindows", mismatch == null ? 0L : mismatch.reports());
            }
            return stats;
        }).toList();
    }

    private static final class RuleCircuitState {
        private long failures;
        private int consecutiveFailures;
        private long openUntilNanos;
        private String lastFailure;

        private synchronized void success() {
            if (openUntilNanos == 0L) consecutiveFailures = 0;
        }

        private synchronized boolean failure(Throwable failure, boolean permanent) {
            failures++;
            lastFailure = failure == null ? "unknown" : String.valueOf(failure.getMessage());
            // Dependency outages (including corrupt external state) must never
            // be acknowledged as successful evaluations after enough retries.
            if (RuleDependencyException.causedBy(failure)) return false;
            consecutiveFailures++;
            if (permanent || consecutiveFailures >= RULE_FAILURE_THRESHOLD) {
                openUntilNanos = System.nanoTime() + RULE_FUSE_COOLDOWN_NANOS;
                return true;
            }
            return false;
        }

        private synchronized boolean open() {
            if (openUntilNanos == 0L) return false;
            if (System.nanoTime() < openUntilNanos) return true;
            openUntilNanos = 0L;
            consecutiveFailures = 0;
            return false;
        }

        private synchronized long failures() {
            return failures;
        }

        private synchronized Map<String, Object> stats() {
            boolean isOpen = open();
            Map<String, Object> out = new java.util.LinkedHashMap<>();
            out.put("ruleFailures", failures);
            out.put("ruleConsecutiveFailures", consecutiveFailures);
            out.put("ruleCircuit", isOpen ? "OPEN" : "CLOSED");
            if (lastFailure != null) out.put("ruleLastFailure", lastFailure);
            return out;
        }
    }

    /** Portable state checkpoint payloads keyed by rule id. */
    public Map<String, RuleState> snapshotStates() {
        return captureStateSnapshot(java.util.function.Function.identity());
    }

    /** Capture state and its durable progress in the same critical section. */
    public <T> T captureStateSnapshot(java.util.function.Function<Map<String, RuleState>, T> capture) {
        stateLock.lock();
        try {
            if (!checkpointValid) throw new IllegalStateException("checkpoint requires state recovery after commit callback failure");
            Map<String, RuleState> out = new java.util.LinkedHashMap<>();
            for (Rule rule : rulesRef.get()) {
                if (!(rule instanceof StatefulRule stateful)) continue;
                out.put(rule.id(), new RuleState(rule.id(), stateCompatibilityVersion(stateful),
                        stateful.snapshotState()));
            }
            return capture.apply(Map.copyOf(out));
        } finally {
            stateLock.unlock();
        }
    }

    public List<String> statefulRuleIds() {
        return rulesRef.get().stream()
                .filter(StatefulRule.class::isInstance)
                .map(Rule::id)
                .toList();
    }

    /** Restore compatible rule state before journal replay. Incompatible bytes are ignored. */
    public List<String> restoreStates(Map<String, RuleState> states) {
        if (states == null || states.isEmpty()) return List.of();
        stateLock.lock();
        try {
            // Validate the complete generation before applying any rule. A
            // version mismatch must not leave earlier rules partially restored
            // when recovery falls back to replaying the full durable window.
            for (Rule rule : rulesRef.get()) {
                if (!(rule instanceof StatefulRule stateful)) continue;
                RuleState snapshot = states.get(rule.id());
                if (snapshot == null || !stateCompatibilityVersion(stateful).equals(snapshot.version())) {
                    return List.of();
                }
            }
            Map<StatefulRule, byte[]> before = new java.util.LinkedHashMap<>();
            for (Rule rule : rulesRef.get()) {
                if (rule instanceof StatefulRule stateful) {
                    before.put(stateful, stateful.snapshotState());
                }
            }
            List<String> restored = new ArrayList<>();
            for (Rule rule : rulesRef.get()) {
                if (!(rule instanceof StatefulRule stateful)) continue;
                RuleState snapshot = states.get(rule.id());
                if (snapshot == null || !stateCompatibilityVersion(stateful).equals(snapshot.version())) continue;
                try {
                    stateful.restoreState(snapshot.serializedState());
                    restored.add(rule.id());
                } catch (RuntimeException failure) {
                    // A partially restored engine is more dangerous than a cold
                    // replay: the next tail would double-apply the rules that did
                    // restore successfully. Roll every stateful rule back to the
                    // bytes captured before this attempt and let the caller choose
                    // a complete journal replay instead.
                    before.forEach((candidate, original) -> {
                        try {
                            candidate.restoreState(original);
                        } catch (RuntimeException rollbackFailure) {
                            log.warn("Unable to roll back state snapshot ruleId={}: {}",
                                    candidate.id(), rollbackFailure.getMessage());
                        }
                    });
                    log.warn("Ignoring incomplete state snapshot ruleId={}: {}",
                            rule.id(), failure.getMessage());
                    return List.of();
                }
            }
            return List.copyOf(restored);
        } finally {
            stateLock.unlock();
        }
    }

    private String stateCompatibilityVersion(StatefulRule stateful) {
        return stateCompatibilityVersions.getOrDefault(stateful.id(), stateful.stateVersion());
    }

    public record RuleState(String ruleId, String version, byte[] serializedState) {
        public RuleState {
            if (ruleId == null || ruleId.isBlank()) throw new IllegalArgumentException("ruleId is required");
            if (version == null || version.isBlank()) throw new IllegalArgumentException("version is required");
            serializedState = serializedState == null ? new byte[0] : serializedState.clone();
        }

        @Override
        public byte[] serializedState() {
            return serializedState.clone();
        }

        /** The checkpoint copies owned bytes once; no mutable array escapes either envelope. */
        public com.socp.rule.state.DetectionStateSnapshot checkpoint(String tenantId, int shardId,
                long lastProcessedOffset, java.time.Instant timestamp, Map<Integer, Long> offsets,
                Map<Integer, Long> ownerEpochs, String inputTopic) {
            return new com.socp.rule.state.DetectionStateSnapshot(ruleId, version, tenantId, shardId,
                    lastProcessedOffset, serializedState, timestamp, offsets, ownerEpochs, inputTopic);
        }
    }

    public long eventCount() {
        return eventCount.get();
    }

    public long alertCount() {
        return alertCount.get();
    }

    public long dropCount() {
        return dropCount.get();
    }

    /**
     * Alerts suppressed by this engine's own decisions. Safe to sum across the
     * engines of a tenant because it is instance state, unlike the process-wide
     * total kept inside the shared {@link Suppressor}.
     */
    public long suppressedCount() {
        return suppressedCount.get();
    }

    /** Routing diagnostics this engine reported; at most one per rule window. */
    public long routingMismatchWindows() {
        return routingMismatchWindows.get();
    }
}
