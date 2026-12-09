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
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.hugegraph.store.HgStoreEngine;
import org.apache.hugegraph.store.PartitionEngine;
import org.apache.hugegraph.store.meta.Partition;
import org.apache.hugegraph.store.meta.PartitionManager;
import org.apache.hugegraph.testutil.Whitebox;
import org.junit.Test;
import org.springframework.boot.actuate.autoconfigure.metrics.CompositeMeterRegistryAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.export.prometheus.PrometheusMetricsExportAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import com.alipay.sofa.jraft.core.NodeMetrics;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.prometheus.PrometheusMeterRegistry;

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
    public void testSpringBindsStoreGaugesThroughCompositeRegistry() {
        HgStoreEngine engine = HgStoreEngine.getInstance();
        PartitionManager originalManager = engine.getPartitionManager();
        Map<Integer, PartitionEngine> engines = engine.getPartitionEngines();
        Map<Integer, PartitionEngine> originalEngines = Map.copyOf(engines);
        Class<?>[] siblingMetrics = {RocksDBMetrics.class, ProcfsMetrics.class, GRpcExMetrics.class};
        MeterRegistry[] originalRegistries = new MeterRegistry[siblingMetrics.length];
        for (int i = 0; i < siblingMetrics.length; i++) {
            originalRegistries[i] = Whitebox.getInternalState(siblingMetrics[i], "registry");
        }

        PartitionManager partitions = mock(PartitionManager.class);
        when(partitions.getPartitions()).thenReturn(Map.of("graph-a", Map.of(1, mock(Partition.class))));
        PartitionEngine firstGroup = groupEngine(2);
        try {
            engine.setPartitionManager(partitions);
            engines.clear();
            engines.put(1, firstGroup);
            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(MetricsAutoConfiguration.class,
                                                             CompositeMeterRegistryAutoConfiguration.class,
                                                             PrometheusMetricsExportAutoConfiguration.class))
                    .withPropertyValues("management.metrics.use-global-registry=false")
                    .withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new)
                    .withUserConfiguration(MetricsConfig.class)
                    .run(context -> {
                        MeterRegistry root = context.getBean(MeterRegistry.class);
                        MeterRegistry exporter = context.getBean(PrometheusMeterRegistry.class);
                        assertTrue(root instanceof CompositeMeterRegistry);
                        assertGraphAndGroup(root, "graph-a", "1", 2.0);
                        assertGraphAndGroup(exporter, "graph-a", "1", 2.0);

                        when(partitions.getPartitions())
                                .thenReturn(Map.of("graph-a", Map.of(), "graph-b", Map.of(2, mock(Partition.class))));
                        engines.remove(1);
                        engines.put(2, groupEngine(6));

                        assertGraphAndGroup(exporter, "graph-b", "2", 6.0);
                        assertGraphAndGroup(root, "graph-b", "2", 6.0);
                        for (MeterRegistry registry : new MeterRegistry[]{root, exporter}) {
                            assertNull(registry.find("hg.partitions").tag("graph", "graph-a").gauge());
                            assertNull(registry.find("jraft.refreshed.count").tag("group", "1").gauge());
                        }
                    });
        } finally {
            engine.setPartitionManager(originalManager);
            engines.clear();
            engines.putAll(originalEngines);
            for (int i = 0; i < siblingMetrics.length; i++) {
                Whitebox.setInternalState(siblingMetrics[i], "registry", originalRegistries[i]);
            }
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

    @Test
    public void testRaftRegistrationRollsBackAndRetriesTheSameSource() {
        AtomicBoolean rejectSecond = new AtomicBoolean(true);
        AtomicBoolean firstRegisteredBeforeFailure = new AtomicBoolean();
        NodeMetrics source = groupMetrics(2);
        source.getMetricRegistry().counter("second").inc(6);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try {
            registry.config().meterFilter(new MeterFilter() {
                @Override
                public Meter.Id map(Meter.Id id) {
                    if (rejectSecond.get() && "jraft.second.count".equals(id.getName())) {
                        firstRegisteredBeforeFailure.set(
                                registry.find("jraft.refreshed.count").tag("group", "1").gauge() != null);
                        throw new IllegalStateException("injected second gauge registration failure");
                    }
                    return id;
                }
            });
            JRaftMetrics.init(registry, () -> Map.of("1", source));

            var groups = registry.get("jraft.groups").gauge();
            assertTrue(Double.isNaN(groups.value()));
            assertTrue(firstRegisteredBeforeFailure.get());
            assertNull(registry.find("jraft.refreshed.count").tag("group", "1").gauge());
            assertNull(registry.find("jraft.second.count").tag("group", "1").gauge());

            rejectSecond.set(false);
            assertEquals(1.0, groups.value(), 0.0);
            assertEquals(2.0, count(registry, "1"), 0.0);
            assertEquals(6.0, registry.get("jraft.second.count").tag("group", "1").gauge().value(), 0.0);
        } finally {
            registry.close();
        }
    }

    private static void assertGraphAndGroup(MeterRegistry registry, String graph, String group, double value) {
        assertEquals(1.0, registry.get("hg.graphs").gauge().value(), 0.0);
        assertEquals(1.0, registry.get("jraft.groups").gauge().value(), 0.0);
        assertEquals(1.0, registry.get("hg.partitions").tag("graph", graph).gauge().value(), 0.0);
        assertEquals(value, count(registry, group), 0.0);
    }

    private static double count(MeterRegistry registry, String group) {
        return registry.get("jraft.refreshed.count").tag("group", group).gauge().value();
    }

    private static PartitionEngine groupEngine(long value) {
        PartitionEngine engine = mock(PartitionEngine.class);
        when(engine.getNodeMetrics()).thenReturn(groupMetrics(value));
        return engine;
    }

    private static NodeMetrics groupMetrics(long value) {
        NodeMetrics metrics = new NodeMetrics(true);
        metrics.getMetricRegistry().counter("refreshed").inc(value);
        return metrics;
    }
}
