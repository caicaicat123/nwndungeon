package nwndungeon;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;

/** All mutable state belongs to the main executor. A future callback only posts a completion. */
final class ChunkLoadQueue<T> {
    private record Completed<T>(ChunkPreparation.Request request, T chunk, Throwable error) {}
    private final Iterator<ChunkPreparation.Request> requests;
    private final Function<ChunkPreparation.Request, CompletableFuture<T>> load;
    private final BiConsumer<ChunkPreparation.Request, T> retain;
    private final BooleanSupplier valid;
    private final Consumer<Runnable> later;
    private final Runnable done;
    private final Consumer<Throwable> failed;
    private final LongSupplier clock;
    private final int limit, maxOperations;
    private final long nanos;
    private final ArrayDeque<Completed<T>> completed = new ArrayDeque<>();
    private int inFlight;
    private boolean scheduled, finished;

    ChunkLoadQueue(Iterator<ChunkPreparation.Request> requests,
                   Function<ChunkPreparation.Request, CompletableFuture<T>> load,
                   BiConsumer<ChunkPreparation.Request, T> retain, BooleanSupplier valid,
                   Consumer<Runnable> later, Runnable done, Consumer<Throwable> failed,
                   int limit, int maxOperations, long nanos, LongSupplier clock) {
        this.requests = Objects.requireNonNull(requests); this.load = Objects.requireNonNull(load);
        this.retain = Objects.requireNonNull(retain); this.valid = Objects.requireNonNull(valid);
        this.later = Objects.requireNonNull(later); this.done = Objects.requireNonNull(done);
        this.failed = Objects.requireNonNull(failed); this.clock = Objects.requireNonNull(clock);
        if (limit < 1 || maxOperations < 1 || nanos < 1) throw new IllegalArgumentException("Invalid queue budget");
        this.limit = limit; this.maxOperations = maxOperations; this.nanos = nanos;
    }

    void start() { if (!finished && !scheduled) pump(); }

    private void schedule() {
        if (scheduled || finished) return;
        scheduled = true;
        later.accept(this::pump);
    }

    private void fail(Throwable error) {
        if (finished) return;
        finished = true;
        completed.clear();
        failed.accept(error);
    }

    private void receive(ChunkPreparation.Request request, T chunk, Throwable error) {
        if (finished) return;
        inFlight--;
        completed.add(new Completed<>(request, chunk, error));
        schedule();
    }

    private void pump() {
        scheduled = false;
        if (finished) return;
        long started = clock.getAsLong();
        int operations = 0;
        try {
            while (operations < maxOperations) {
                if (!valid.getAsBoolean()) { finished = true; completed.clear(); return; }
                if (operations > 0 && clock.getAsLong() - started >= nanos) break;
                if (!completed.isEmpty()) {
                    Completed<T> result = completed.remove();
                    if (result.error != null) { fail(result.error); return; }
                    if (result.chunk == null && result.request.generate()) {
                        fail(new IllegalStateException("Required chunk was not loaded")); return;
                    }
                    if (result.chunk != null) retain.accept(result.request, result.chunk);
                } else if (inFlight < limit && requests.hasNext()) {
                    ChunkPreparation.Request request = requests.next();
                    inFlight++;
                    CompletableFuture<T> future = Objects.requireNonNull(load.apply(request));
                    future.whenComplete((chunk, error) -> later.accept(() -> receive(request, chunk, error)));
                } else break;
                operations++;
            }
            if (!valid.getAsBoolean()) { finished = true; completed.clear(); return; }
            if (completed.isEmpty() && inFlight == 0 && !requests.hasNext()) {
                finished = true;
                try { done.run(); } catch (RuntimeException e) { failed.accept(e); }
            } else if (!completed.isEmpty() || (inFlight < limit && requests.hasNext())) schedule();
        } catch (RuntimeException e) { fail(e); }
    }
}
