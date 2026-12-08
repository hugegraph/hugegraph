/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.hugegraph.pd.common;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock.WriteLock;

import org.apache.hugegraph.pd.grpc.Metapb.Graph;
import org.apache.hugegraph.pd.grpc.Metapb.Partition;

import com.google.common.collect.ImmutableRangeMap;
import com.google.common.collect.Range;
import com.google.common.collect.RangeMap;
import com.google.common.collect.TreeRangeMap;

import lombok.AccessLevel;
import lombok.Data;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

@Data
@Slf4j
public class GraphCache {

    private Graph graph;
    private AtomicBoolean initialized = new AtomicBoolean(false);
    private AtomicBoolean writing = new AtomicBoolean(false);
    private ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private Map<Integer, AtomicBoolean> state = new ConcurrentHashMap<>();
    private volatile Map<Integer, Partition> partitions = new ConcurrentHashMap<>();
    private volatile RangeMap<Long, Integer> range = TreeRangeMap.create();
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    private volatile long routingRevision;
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    private volatile ImmutableRangeMap<Long, Partition> routes = ImmutableRangeMap.of();

    public GraphCache(Graph graph) {
        this.graph = graph;
    }

    public void init(List<Partition> ps) {
        Map<Integer, Partition> gps = new ConcurrentHashMap<>(ps.size(), 1);
        WriteLock writeLock = lock.writeLock();
        writeLock.lock();
        try {
            for (Partition p : ps) {
                gps.put(p.getId(), p);
                range.put(Range.closedOpen(p.getStartKey(), p.getEndKey()), p.getId());
            }
        } catch (Exception e) {
            log.warn("init graph with error:", e);
        } finally {
            partitions = gps;
            try {
                publishRoutes();
            } finally {
                routingRevision++;
                writeLock.unlock();
            }
        }
    }

    public Partition getPartitionByCode(long code) {
        return routes.get(code);
    }

    public long routingRevision() {
        return routingRevision;
    }

    /**
     * Apply a refresh only if no cached route was written while its RPC was in flight.
     */
    public void refreshIfUnchanged(long revision, List<Partition> refreshedPartitions) {
        WriteLock writeLock = lock.writeLock();
        writeLock.lock();
        try {
            if (routingRevision == revision) {
                range.clear();
                init(refreshedPartitions);
                initialized.set(true);
            }
        } finally {
            writeLock.unlock();
        }
    }

    public void updatePartitionIfUnchanged(long revision, Partition partition) {
        WriteLock writeLock = lock.writeLock();
        writeLock.lock();
        try {
            // Publishing a direct fallback before initialization would invalidate the next load.
            if (initialized.get() && routingRevision == revision) {
                updatePartition(partition);
            }
        } finally {
            writeLock.unlock();
        }
    }

    public Partition getPartition(Integer id) {
        return partitions.get(id);
    }

    public Partition addPartition(Integer id, Partition p) {
        return partitions.put(id, p);
    }

    public Partition removePartition(Integer id) {
        WriteLock writeLock = lock.writeLock();
        writeLock.lock();
        try {
            Partition p = partitions.remove(id);
            if (p == null) {
                return null;
            }
            removeOwnedRanges(p);
            publishRoutes();
            return p;
        } finally {
            // Logically invalidates even a route present only in an in-flight PD response.
            routingRevision++;
            writeLock.unlock();
        }
    }

    public void removePartitions() {
        WriteLock writeLock = lock.writeLock();
        writeLock.lock();
        try {
            state.clear();
            reset();
            initialized.set(false);
        } finally {
            writeLock.unlock();
        }
    }

    /*
     * Requires external write lock
     * */
    public void reset() {
        partitions.clear();
        range.clear();
        routes = ImmutableRangeMap.of();
        routingRevision++;
    }

    public boolean updatePartition(Partition partition) {
        int partId = partition.getId();
        WriteLock writeLock = lock.writeLock();
        writeLock.lock();
        try {
            Partition previous = getPartition(partId);
            if (partition.equals(previous)) {
                return false;
            }
            addPartition(partId, partition);
            try {
                if (previous == null || previous.getStartKey() != partition.getStartKey() ||
                    previous.getEndKey() != partition.getEndKey()) {
                    Range<Long> next = Range.closedOpen(partition.getStartKey(),
                                                        partition.getEndKey());
                    if (previous != null) {
                        removeOwnedRanges(previous);
                    }
                    range.put(next, partId);
                }
            } catch (Exception e) {
                log.warn("update partition with error:", e);
            }
            publishRoutes();
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            // Publish the route view before advancing the revision for pending refreshes.
            // Even an identical notification invalidates an earlier pending refresh.
            routingRevision++;
            writeLock.unlock();
        }
        return true;
    }

    private void removeOwnedRanges(Partition partition) {
        Range<Long> bounds = Range.closedOpen(partition.getStartKey(), partition.getEndKey());
        // Overlapping splits can have replaced part of this partition's former range.
        List<Range<Long>> owned = range.subRangeMap(bounds).asMapOfRanges().entrySet().stream()
                                      .filter(entry -> entry.getValue() == partition.getId())
                                      .map(Map.Entry::getKey)
                                      .toList();
        owned.forEach(range::remove);
    }

    private void publishRoutes() {
        ImmutableRangeMap.Builder<Long, Partition> snapshot = ImmutableRangeMap.builder();
        range.asMapOfRanges().forEach((bounds, id) -> {
            Partition partition = partitions.get(id);
            if (partition != null) {
                snapshot.put(bounds, partition);
            }
        });
        routes = snapshot.build();
    }

}
