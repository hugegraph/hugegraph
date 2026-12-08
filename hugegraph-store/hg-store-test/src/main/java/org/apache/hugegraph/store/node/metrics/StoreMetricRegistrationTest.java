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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.mockito.Mockito.mock;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.hugegraph.store.meta.Partition;
import org.junit.Test;

import com.alipay.sofa.jraft.core.NodeMetrics;

import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

public class StoreMetricRegistrationTest {

    @Test
    public void testGraphsAndRaftGroupsRefreshWithoutCountChanges() {
        AtomicReference<Map<String, Map<Integer, Partition>>> partitions = new AtomicReference<>(
                Map.of("graph-a", Map.of(1, mock(Partition.class))));
        AtomicReference<Map<String, NodeMetrics>> groups = new AtomicReference<>(
                Map.of("1", groupMetrics(2)));

        SimpleMeterRegistry left = new SimpleMeterRegistry();
        SimpleMeterRegistry right = new SimpleMeterRegistry();
        try {
            StoreMetrics.init(left, partitions::get);
            JRaftMetrics.init(left, groups::get);
            assertEquals(1.0, left.get("hg.graphs").gauge().value(), 0.0);
            assertEquals(1.0, left.get("jraft.groups").gauge().value(), 0.0);
            assertEquals(1.0, left.get("hg.partitions").tag("graph", "graph-a").gauge().value(), 0.0);
            assertEquals(2.0, count(left, "1"), 0.0);

            groups.set(Map.of("1", groupMetrics(7)));
            assertEquals(1.0, left.get("jraft.groups").gauge().value(), 0.0);
            assertEquals(7.0, count(left, "1"), 0.0);

            groups.set(Map.of("2", groupMetrics(13)));
            partitions.set(Map.of("graph-a", Map.of(), "graph-b", Map.of(2, mock(Partition.class))));
            assertEquals(1.0, left.get("hg.graphs").gauge().value(), 0.0);
            assertEquals(1.0, left.get("jraft.groups").gauge().value(), 0.0);
            assertNull(left.find("hg.partitions").tag("graph", "graph-a").gauge());
            assertNull(left.find("jraft.refreshed.count").tag("group", "1").gauge());
            assertEquals(1.0, left.get("hg.partitions").tag("graph", "graph-b").gauge().value(), 0.0);
            assertEquals(13.0, count(left, "2"), 0.0);

            StoreMetrics.init(right, partitions::get);
            JRaftMetrics.init(right, groups::get);
            assertEquals(1.0, right.get("hg.graphs").gauge().value(), 0.0);
            assertEquals(1.0, right.get("jraft.groups").gauge().value(), 0.0);
            assertEquals(13.0, count(right, "2"), 0.0);

            StoreMetrics.init(right, partitions::get);
            JRaftMetrics.init(right, groups::get);
            assertEquals(1, right.find("hg.graphs").gauges().size());
            assertEquals(1, right.find("jraft.groups").gauges().size());

            groups.set(Map.of("2", new NodeMetrics(false)));
            assertEquals(1.0, left.get("jraft.groups").gauge().value(), 0.0);
            assertNull(left.find("jraft.refreshed.count").tag("group", "2").gauge());
            assertEquals(13.0, count(right, "2"), 0.0);
            assertEquals(1.0, right.get("jraft.groups").gauge().value(), 0.0);
            assertNull(right.find("jraft.refreshed.count").tag("group", "2").gauge());
        } finally {
            left.close();
            right.close();
        }
    }

    @Test
    public void testCompositeOwnsGaugesForChildrenAddedBeforeAndAfterBinding() {
        SimpleMeterRegistry first = new SimpleMeterRegistry();
        SimpleMeterRegistry later = new SimpleMeterRegistry();
        CompositeMeterRegistry composite = new CompositeMeterRegistry();
        try {
            AtomicReference<Map<String, Map<Integer, Partition>>> graphs = new AtomicReference<>(
                    Map.of("graph-a", Map.of(1, mock(Partition.class))));
            AtomicReference<Map<String, NodeMetrics>> groups = new AtomicReference<>(Map.of("1", groupMetrics(2)));
            composite.add(first);
            StoreMetrics.init(composite, graphs::get);
            JRaftMetrics.init(composite, groups::get);

            assertEquals(1.0, first.get("hg.graphs").gauge().value(), 0.0);
            assertEquals(1.0, composite.get("jraft.groups").gauge().value(), 0.0);
            assertEquals(2.0, count(first, "1"), 0.0);
            composite.add(later);
            assertEquals(2.0, count(later, "1"), 0.0);

            graphs.set(Map.of("graph-b", Map.of(2, mock(Partition.class))));
            groups.set(Map.of("2", groupMetrics(6)));
            assertEquals(1.0, later.get("hg.graphs").gauge().value(), 0.0);
            assertEquals(1.0, later.get("jraft.groups").gauge().value(), 0.0);
            assertNull(first.find("hg.partitions").tag("graph", "graph-a").gauge());
            assertNull(later.find("jraft.refreshed.count").tag("group", "1").gauge());
            assertEquals(1.0, composite.get("hg.partitions").tag("graph", "graph-b").gauge().value(), 0.0);
            assertEquals(6.0, count(first, "2"), 0.0);
            assertEquals(6.0, count(later, "2"), 0.0);
        } finally {
            composite.close();
            first.close();
            later.close();
        }
    }

    @Test
    public void testUnusableRaftSourceLeavesNoPartialSeries() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try {
            NodeMetrics broken = groupMetrics(2);
            broken.getMetricRegistry().register("a-good", (com.codahale.metrics.Gauge<Integer>) () -> 1);
            broken.getMetricRegistry().register("z-throws", (com.codahale.metrics.Gauge<Integer>) () -> {
                throw new IllegalStateException("injected gauge read failure");
            });
            AtomicReference<Map<String, NodeMetrics>> groups = new AtomicReference<>(Map.of("1", broken));
            JRaftMetrics.init(registry, groups::get);
            registry.get("jraft.groups").gauge().value();
            assertNull(registry.find("jraft.a-good").tag("group", "1").gauge());
            assertNull(registry.find("jraft.refreshed.count").tag("group", "1").gauge());

            groups.set(Map.of("1", groupMetrics(6)));
            assertEquals(1.0, registry.get("jraft.groups").gauge().value(), 0.0);
            assertEquals(6.0, count(registry, "1"), 0.0);
        } finally {
            registry.close();
        }
    }

    private static double count(SimpleMeterRegistry registry, String group) {
        return registry.get("jraft.refreshed.count").tag("group", group).gauge().value();
    }

    private static NodeMetrics groupMetrics(long value) {
        NodeMetrics metrics = new NodeMetrics(true);
        metrics.getMetricRegistry().counter("refreshed").inc(value);
        return metrics;
    }
}
