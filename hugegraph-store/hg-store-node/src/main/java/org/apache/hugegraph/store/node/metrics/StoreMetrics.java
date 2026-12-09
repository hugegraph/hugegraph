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

package org.apache.hugegraph.store.node.metrics;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.function.Supplier;

import org.apache.hugegraph.store.HgStoreEngine;
import org.apache.hugegraph.store.meta.Partition;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * 2021/12/28
 */
public final class StoreMetrics {

    public final static String PREFIX = "hg";
    private final static HgStoreEngine storeEngine = HgStoreEngine.getInstance();
    private final MeterRegistry registry;
    private final Supplier<Map<String, Map<Integer, Partition>>> graphPartitions;
    private final Map<String, Gauge> partitionsByGraph;

    private StoreMetrics(MeterRegistry registry, Supplier<Map<String, Map<Integer, Partition>>> graphPartitions) {
        this.registry = registry;
        this.graphPartitions = graphPartitions;
        this.partitionsByGraph = new HashMap<>();
    }

    public static void init(MeterRegistry registry) {
        init(registry, StoreMetrics::getGraphPartitions);
    }

    static synchronized void init(MeterRegistry registry, Supplier<Map<String, Map<Integer, Partition>>> partitions) {
        if (registry.find(PREFIX + ".graphs").gauge() == null) {
            new StoreMetrics(registry, partitions).registerMeters();
        }
    }

    private void registerMeters() {
        Gauge.builder(PREFIX + ".up", () -> 1).register(this.registry);
        Gauge.builder(PREFIX + ".graphs", this, StoreMetrics::updateGraphs)
             .description("Number of graphs stored in this node")
             .strongReference(true)
             .register(this.registry);
    }

    private synchronized int updateGraphs() {
        Set<String> graphs = this.graphPartitions.get().entrySet().stream()
                                 .filter(entry -> !entry.getValue().isEmpty())
                                 .map(Map.Entry::getKey)
                                 .collect(Collectors.toSet());
        this.partitionsByGraph.entrySet().removeIf(entry -> {
            if (graphs.contains(entry.getKey())) {
                return false;
            }
            this.registry.remove(entry.getValue());
            return true;
        });
        for (String graph : graphs) {
            this.partitionsByGraph.computeIfAbsent(graph, name ->
                    Gauge.builder(PREFIX + ".partitions", () -> this.getPartitions(name))
                         .description("Number of partitions stored in the node")
                         .tag("graph", name)
                         .strongReference(true)
                         .register(this.registry));
        }
        return graphs.size();
    }

    private int getPartitions(String graph) {
        Map<Integer, Partition> map = this.graphPartitions.get().get(graph);
        if (map == null) {
            return 0;
        } else {
            return map.size();
        }
    }

    private static Map<String, Map<Integer, Partition>> getGraphPartitions() {
        Map<String, Map<Integer, Partition>> map =
                storeEngine.getPartitionManager().getPartitions();
        if (map == null) {
            return Collections.emptyMap();
        }
        return map;
    }
}
