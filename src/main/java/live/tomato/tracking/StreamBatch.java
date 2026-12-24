package live.tomato.tracking;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;

/** Coalesce concurrent readers for one query. No results survive into the next batch. */
final class StreamBatch<K,V> {
    private final Function<Set<K>,Map<K,V>> load;
    private Map<K,CompletableFuture<V>> pending=new HashMap<>();

    StreamBatch(Function<Set<K>,Map<K,V>> load) { this.load=load; }

    V read(K key) {
        Map<K,CompletableFuture<V>> batch;
        CompletableFuture<V> result;
        boolean leader;
        synchronized(this) {
            batch=pending;
            leader=batch.isEmpty();
            result=batch.computeIfAbsent(key,k->new CompletableFuture<>());
            if(batch.size()==128) pending=new HashMap<>();
        }
        if(leader) {
            LockSupport.parkNanos(8_000_000);
            synchronized(this) {
                if(batch==pending) pending=new HashMap<>();
            }
            try {
                var rows=load.apply(batch.keySet());
                batch.forEach((k,f)->f.complete(rows.get(k)));
            } catch(RuntimeException failure) {
                batch.values().forEach(f->f.completeExceptionally(failure));
            }
        }
        return result.join();
    }
}
