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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.apache.hugegraph.store.HgStoreEngine;
import org.apache.hugegraph.store.node.util.HgRegexUtil;

import com.alipay.sofa.jraft.core.NodeMetrics;
import com.codahale.metrics.Counter;
import com.codahale.metrics.Meter;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import lombok.extern.slf4j.Slf4j;

/**
 * 2022/1/4
 */
@Slf4j
public class JRaftMetrics {

    public final static String PREFIX = "jraft";
    public static final String LABELS = "quantile";
    public static final String LABEL_50 = "0.5";
    public static final String LABEL_75 = "0.75";
    public static final String LABEL_95 = "0.95";
    public static final String LABEL_98 = "0.98";
    public static final String LABEL_99 = "0.99";
    public static final String LABEL_999 = "0.999";
    private final static HgStoreEngine storeEngine = HgStoreEngine.getInstance();
    private final static Tag handleDataTag = Tag.of("handle", "data");
    // private final static Tag handleTxTag = Tag.of("handle", "tx"); //reservation
    private final static String REGEX_REFINE_REPLICATOR = "(replicator)(.+?:\\d+)(.*)";

    private final MeterRegistry registry;
    private final Supplier<Map<String, NodeMetrics>> groups;
    private final Map<String, GroupMeters> groupMeters;

    private JRaftMetrics(MeterRegistry registry, Supplier<Map<String, NodeMetrics>> groups) {
        this.registry = registry;
        this.groups = groups;
        this.groupMeters = new HashMap<>();
    }

    public static void init(MeterRegistry registry) {
        init(registry, storeEngine::getNodeMetrics);
    }

    static synchronized void init(MeterRegistry registry, Supplier<Map<String, NodeMetrics>> groups) {
        if (registry.find(PREFIX + ".groups").tags(List.of(handleDataTag)).gauge() == null) {
            new JRaftMetrics(registry, groups).registerMeters();
        }
    }

    private void registerMeters() {
        Gauge.builder(PREFIX + ".groups", this, JRaftMetrics::updateGroups)
             .description("Number of raft-groups, which handled the data of graph.")
             .tags(Collections.singleton(handleDataTag))
             .strongReference(true)
             .register(this.registry);
    }

    private synchronized int updateGroups() {
        Map<String, NodeMetrics> current = this.groups.get();
        this.groupMeters.entrySet().removeIf(entry -> {
            if (entry.getValue().source() == current.get(entry.getKey())) {
                return false;
            }
            entry.getValue().gauges().forEach(this.registry::remove);
            return true;
        });
        current.forEach((group, metrics) -> {
            if (metrics != null && metrics.isEnabled()) {
                this.groupMeters.computeIfAbsent(group, name -> this.registerNodeMetrics(name, metrics));
            }
        });
        return current.size();
    }

    private GroupMeters registerNodeMetrics(String group, NodeMetrics source) {
        List<Gauge.Builder<?>> definitions = new ArrayList<>();
        var metrics = source.getMetricRegistry();
        metrics.getGauges().forEach((key, value) -> addGauge(group, key, value, definitions));
        metrics.getMeters().forEach((key, value) -> addMeter(group, key, value, definitions));
        metrics.getCounters().forEach((key, value) -> addCounter(group, key, value, definitions));
        metrics.getTimers().forEach((key, value) -> addTimer(group, key, value, definitions));
        metrics.getHistograms().forEach((key, value) -> addHistogram(group, key, value, definitions));

        List<Gauge> gauges = new ArrayList<>();
        try {
            for (Gauge.Builder<?> definition : definitions) {
                gauges.add(definition.register(this.registry));
            }
        } catch (RuntimeException | Error failure) {
            for (Gauge gauge : gauges) {
                try {
                    this.registry.remove(gauge);
                } catch (RuntimeException | Error removalFailure) {
                    if (removalFailure != failure) {
                        failure.addSuppressed(removalFailure);
                    }
                }
            }
            throw failure;
        }
        return new GroupMeters(source, gauges);
    }

    private record GroupMeters(NodeMetrics source, List<Gauge> gauges) {
    }

    private static String refineMetrics(String name, List<Tag> tags) {
        if (name == null || name.isEmpty()) {
            return name;
        }

        List<String> buf = HgRegexUtil.toGroupValues(REGEX_REFINE_REPLICATOR, name);
        String res = null;

        /*Extracted name of replicator into a tag.*/

        if (buf != null && buf.size() == 4) {
            res = buf.get(1) + buf.get(3);

            String value = buf.get(2);

            if (value != null && value.startsWith("-")) {
                value = value.substring(1);
            }

            tags.add(Tag.of("replicator", value));
        } else {
            res = name;
        }

        return res;
    }

    private static void addHistogram(String group, String name,
                                   com.codahale.metrics.Histogram histogram, List<Gauge.Builder<?>> definitions) {
        if (histogram == null) {
            return;
        }

        List<Tag> tags = new LinkedList<>();
        tags.add(handleDataTag);
        tags.add(Tag.of("group", group));

        name = refineMetrics(name, tags);

        String baseName = PREFIX + "." + name.toLowerCase();

        definitions.add(Gauge.builder(baseName + ".median", histogram, h -> h.getSnapshot().getMedian())
             .tags(tags));
        definitions.add(Gauge.builder(baseName + ".min", histogram, h -> h.getSnapshot().getMin())
             .tags(tags));
        definitions.add(Gauge.builder(baseName + ".max", histogram, h -> h.getSnapshot().getMax())
             .tags(tags));
        definitions.add(Gauge.builder(baseName + ".mean", histogram, h -> h.getSnapshot().getMean())
             .tags(tags));

        baseName = baseName + ".summary";
        definitions.add(Gauge.builder(baseName, histogram, h -> h.getSnapshot().getMedian())
             .tags(tags).tag(LABELS, LABEL_50));
        definitions.add(Gauge.builder(baseName, histogram, h -> h.getSnapshot().get75thPercentile())
             .tags(tags).tag(LABELS, LABEL_75));
        definitions.add(Gauge.builder(baseName, histogram, h -> h.getSnapshot().get95thPercentile())
             .tags(tags).tag(LABELS, LABEL_95));
        definitions.add(Gauge.builder(baseName, histogram, h -> h.getSnapshot().get98thPercentile())
             .tags(tags).tag(LABELS, LABEL_98));
        definitions.add(Gauge.builder(baseName, histogram, h -> h.getSnapshot().get99thPercentile())
             .tags(tags).tag(LABELS, LABEL_99));
        definitions.add(Gauge.builder(baseName, histogram, h -> h.getSnapshot().get999thPercentile())
             .tags(tags).tag(LABELS, LABEL_999));

        definitions.add(Gauge.builder(baseName + ".sum", histogram,
                      h -> Arrays.stream(h.getSnapshot().getValues()).sum())
             .tags(tags));
        definitions.add(Gauge.builder(baseName + ".count", histogram, h -> h.getSnapshot().size())
             .tags(tags));

    }

    private static void addTimer(String group, String name, com.codahale.metrics.Timer timer,
                               List<Gauge.Builder<?>> definitions) {
        List<Tag> tags = new LinkedList<>();
        tags.add(handleDataTag);
        tags.add(Tag.of("group", group));

        name = refineMetrics(name, tags);

        String baseName = PREFIX + "." + name.toLowerCase();

        definitions.add(Gauge.builder(baseName + ".count", timer, t -> t.getCount())
             .tags(tags));
        definitions.add(Gauge.builder(baseName + ".min", timer, t -> t.getSnapshot().getMin())
             .tags(tags));
        definitions.add(Gauge.builder(baseName + ".max", timer, t -> t.getSnapshot().getMax())
             .tags(tags));
        definitions.add(Gauge.builder(baseName + ".mean", timer, t -> t.getSnapshot().getMean())
             .tags(tags));
        definitions.add(Gauge.builder(baseName + ".stddev", timer, t -> t.getSnapshot().getStdDev())
             .tags(tags));
        definitions.add(Gauge.builder(baseName + ".p50", timer, t -> t.getSnapshot().getMedian())
             .tags(tags));
        definitions.add(Gauge.builder(baseName + ".p75", timer, t -> t.getSnapshot().get75thPercentile())
             .tags(tags));
        definitions.add(Gauge.builder(baseName + ".p95", timer, t -> t.getSnapshot().get95thPercentile())
             .tags(tags));
        definitions.add(Gauge.builder(baseName + ".p98", timer, t -> t.getSnapshot().get98thPercentile())
             .tags(tags));
        definitions.add(Gauge.builder(baseName + ".p99", timer, t -> t.getSnapshot().get99thPercentile())
             .tags(tags));
        definitions.add(Gauge.builder(baseName + ".p999", timer, t -> t.getSnapshot().get999thPercentile())
             .tags(tags));
        definitions.add(Gauge.builder(baseName + ".m1_rate", timer, t -> t.getOneMinuteRate())
             .tags(tags));
        definitions.add(Gauge.builder(baseName + ".m5_rate", timer, t -> t.getFiveMinuteRate())
             .tags(tags));
        definitions.add(Gauge.builder(baseName + ".m15_rate", timer, t -> t.getFifteenMinuteRate())
             .tags(tags));
        definitions.add(Gauge.builder(baseName + ".mean_rate", timer, t -> t.getMeanRate())
             .tags(tags));
    }

    private static void addMeter(String group, String name, Meter meter, List<Gauge.Builder<?>> definitions) {
        List<Tag> tags = new LinkedList<>();
        tags.add(handleDataTag);
        tags.add(Tag.of("group", group));

        name = refineMetrics(name, tags);

        String baseName = PREFIX + "." + name.toLowerCase();

        definitions.add(Gauge.builder(baseName + ".count", meter, Meter::getCount)
             .tags(tags));

        definitions.add(Gauge.builder(baseName + ".rate", meter, Meter::getOneMinuteRate)
             .tags(tags).tag("rate", "1m"));
        definitions.add(Gauge.builder(baseName + ".rate", meter, Meter::getFiveMinuteRate)
             .tags(tags).tag("rate", "5m"));
        definitions.add(Gauge.builder(baseName + ".rate", meter, Meter::getFifteenMinuteRate)
             .tags(tags).tag("rate", "15m"));
        definitions.add(Gauge.builder(baseName + ".rate", meter, Meter::getMeanRate)
             .tags(tags).tag("rate", "mean"));

    }

    private static void addCounter(String group, String name, Counter counter, List<Gauge.Builder<?>> definitions) {
        List<Tag> tags = new LinkedList<>();
        tags.add(handleDataTag);
        tags.add(Tag.of("group", group));

        name = refineMetrics(name, tags);

        name = name.toLowerCase();

        // Adapted a counter to be a gauge.
        definitions.add(Gauge.builder(PREFIX + "." + name + ".count", counter, Counter::getCount)
             .tags(tags));
    }

    private static void addGauge(String group, String name, com.codahale.metrics.Gauge<?> gauge,
                               List<Gauge.Builder<?>> definitions) {
        List<Tag> tags = new LinkedList<>();
        tags.add(handleDataTag);
        tags.add(Tag.of("group", group));

        name = refineMetrics(name, tags);

        name = name.toLowerCase();

        if (gauge.getValue() instanceof Number) {
            definitions.add(Gauge.builder(PREFIX + "." + name, gauge, (g) -> ((Number) g.getValue()).doubleValue())
                 .tags(tags));
        } else {
            definitions.add(Gauge.builder(PREFIX + "." + name, () -> 1.0)
                 .tags(tags)
                 .tag("str.gauge", String.valueOf(gauge.getValue())));
        }

    }
}
