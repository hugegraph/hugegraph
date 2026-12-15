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

package org.apache.hugegraph.unit.traversal;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.hugegraph.HugeFactory;
import org.apache.hugegraph.HugeGraph;
import org.apache.hugegraph.api.traversers.Vertices;
import org.apache.hugegraph.config.HugeConfig;
import org.apache.hugegraph.id.Id;
import org.apache.hugegraph.id.IdGenerator;
import org.apache.hugegraph.traversal.algorithm.HugeTraverser;
import org.apache.hugegraph.traversal.algorithm.MultiNodeShortestPathTraverser;
import org.apache.hugegraph.traversal.algorithm.NeighborRankTraverser;
import org.apache.hugegraph.traversal.algorithm.steps.EdgeStep;
import org.apache.hugegraph.type.define.Directions;
import org.apache.hugegraph.unit.FakeObjects;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.util.CloseableIterator;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

public class BoundedTraversalsTest {

    private static final String VERTEX_LABEL = "node";
    private static final int CANDIDATE_COUNT = 4;
    private static final int LEAF_ID_OFFSET = 10;

    private HugeGraph graph;

    @Before
    public void setUp() {
        HugeConfig config = FakeObjects.newConfig();
        config.setProperty("backend", "memory");
        config.setProperty("serializer", "text");
        config.setProperty("store", "bounded_traversals");
        this.graph = HugeFactory.open(config);
        this.graph.initBackend();
        this.graph.schema().vertexLabel(VERTEX_LABEL).useCustomizeNumberId().create();
    }

    @After
    public void tearDown() throws Exception {
        if (this.graph != null) {
            try {
                this.graph.clearBackend();
            } finally {
                this.graph.close();
            }
        }
    }

    @Test
    public void testNeighborRankExpandsOnlyRetainedSources() {
        this.createRankGraph();
        List<Map<Id, Double>> ranks = this.rank(CANDIDATE_COUNT, 1);

        Assert.assertEquals(3, ranks.size());
        Map<Id, Double> firstHop = ranks.get(1);
        Map<Id, Double> secondHop = ranks.get(2);
        Assert.assertEquals(1, firstHop.size());
        Id retained = firstHop.keySet().iterator().next();
        Assert.assertEquals(IdGenerator.of(2L), retained);
        Assert.assertEquals(0.25, firstHop.get(retained), 0.0);
        for (long i = 2; i < 2 + CANDIDATE_COUNT; i++) {
            Id candidate = IdGenerator.of(i);
            Id leaf = IdGenerator.of(i + LEAF_ID_OFFSET);
            Assert.assertEquals(candidate.equals(retained), secondHop.containsKey(leaf));
        }
    }

    @Test
    public void testNeighborRankTopDoesNotTrimExpansionOrSameLayerContributions() {
        this.createRankGraph();
        List<Map<Id, Double>> ranks = this.rank(1, CANDIDATE_COUNT);

        Map<Id, Double> firstHop = ranks.get(1);
        Assert.assertEquals(1, firstHop.size());
        Assert.assertEquals(0.4375, firstHop.values().iterator().next(), 0.0);
        Map<Id, Double> secondHop = ranks.get(2);
        Assert.assertEquals(CANDIDATE_COUNT, secondHop.size());
        for (long i = 2; i < 2 + CANDIDATE_COUNT; i++) {
            Id leaf = IdGenerator.of(i + LEAF_ID_OFFSET);
            Assert.assertEquals(0.109375, secondHop.get(leaf), 0.0);
        }
    }

    @Test
    public void testNeighborRankKeepsHighestCombinedScoreAtCapacity() {
        this.edgeLabel("hop");
        this.edgeLabel("next");
        this.edgeLabel("tail");
        Vertex root = this.vertex(1L);
        Vertex first = this.vertex(2L);
        Vertex second = this.vertex(3L);
        Vertex shared = this.vertex(10L);
        Vertex firstOnly = this.vertex(20L);
        Vertex anotherFirstOnly = this.vertex(30L);
        Vertex secondOnly = this.vertex(40L);
        root.addEdge("hop", first);
        root.addEdge("hop", second);
        first.addEdge("next", shared);
        first.addEdge("next", firstOnly);
        first.addEdge("next", anotherFirstOnly);
        second.addEdge("next", shared);
        second.addEdge("next", secondOnly);
        shared.addEdge("tail", this.vertex(50L));
        firstOnly.addEdge("tail", this.vertex(60L));
        anotherFirstOnly.addEdge("tail", this.vertex(70L));
        secondOnly.addEdge("tail", this.vertex(80L));
        this.graph.tx().commit();

        NeighborRankTraverser traverser = new NeighborRankTraverser(this.graph, 1.0, 100L);
        List<NeighborRankTraverser.Step> steps = List.of(
                this.rankStep("hop", 2), this.rankStep("next", 1), this.rankStep("tail", 4));
        List<Map<Id, Double>> ranks = traverser.neighborRank(IdGenerator.of(1L), steps);

        Id sharedId = IdGenerator.of(10L);
        Id sharedLeaf = IdGenerator.of(50L);
        Assert.assertEquals(Set.of(sharedId), ranks.get(2).keySet());
        Assert.assertEquals(0.5 / 3 + 0.5 / 2, ranks.get(2).get(sharedId), 0.0);
        Assert.assertEquals(Set.of(sharedLeaf), ranks.get(3).keySet());
        Assert.assertEquals(ranks.get(2).get(sharedId), ranks.get(3).get(sharedLeaf));
    }

    @Test
    public void testMultiNodeShortestPathStopsAfterEleventhResolvedVertex() {
        for (long i = 1; i <= 18; i++) {
            this.vertex(i);
        }
        this.graph.tx().commit();
        Vertices input = new Vertices();
        input.label = VERTEX_LABEL;
        TrackingVertices source = new TrackingVertices(input.vertices(this.graph));
        try {
            IllegalArgumentException failure = Assert.assertThrows(IllegalArgumentException.class,
                                                                  () -> this.shortestPaths(source));
            Assert.assertEquals(11, source.delivered);
            Assert.assertTrue(source.closed);
            Assert.assertTrue(failure.getMessage().contains("must in [2, 10]"));
        } finally {
            source.close();
        }
    }

    @Test
    public void testMultiNodeShortestPathKeepsPairsInInputOrderAtTheLimit() {
        this.edgeLabel("next");
        List<Vertex> vertices = new ArrayList<>();
        for (long i = 10; i >= 1; i--) {
            vertices.add(this.vertex(i));
        }
        List<List<Object>> expected = new ArrayList<>();
        for (int i = 0; i < vertices.size(); i++) {
            for (int j = i + 1; j < vertices.size(); j++) {
                Vertex first = vertices.get(i);
                Vertex second = vertices.get(j);
                first.addEdge("next", second);
                expected.add(List.of(first.id(), second.id()));
            }
        }
        this.graph.tx().commit();

        TrackingVertices source = new TrackingVertices(vertices.iterator());
        Assert.assertEquals(expected, this.shortestPaths(source));
        Assert.assertEquals(10, source.delivered);
        Assert.assertTrue(source.closed);
    }

    @Test
    public void testMultiNodeShortestPathCountsExistingVerticesInsteadOfRequestedIds() {
        this.edgeLabel("next");
        this.vertex(3L).addEdge("next", this.vertex(1L));
        this.graph.tx().commit();
        Vertices input = new Vertices();
        Set<Object> ids = new LinkedHashSet<>();
        for (long id = 20; id < 30; id++) {
            ids.add(id);
        }
        ids.add(3L);
        ids.add(1L);
        input.ids = ids;

        TrackingVertices source = new TrackingVertices(input.vertices(this.graph));
        List<Id> pair = List.of(IdGenerator.of(3L), IdGenerator.of(1L));
        Assert.assertEquals(List.of(pair), this.shortestPaths(source));
        Assert.assertEquals(2, source.delivered);
        Assert.assertTrue(source.closed);
    }

    @Test
    public void testMultiNodeShortestPathClosesInputWhenTooFewVerticesExist() {
        TrackingVertices source = new TrackingVertices(List.of(this.vertex(1L)).iterator());
        IllegalArgumentException failure = Assert.assertThrows(IllegalArgumentException.class,
                                                              () -> this.shortestPaths(source));
        Assert.assertTrue(failure.getMessage().contains("got: 1"));
        Assert.assertTrue(source.closed);
    }

    @Test
    public void testMultiNodeShortestPathKeepsOversizeErrorWhenClosingFails() {
        this.assertShortestPathCountFailureWithCloseFailure(11);
    }

    @Test
    public void testMultiNodeShortestPathKeepsUndersizeErrorWhenClosingFails() {
        this.assertShortestPathCountFailureWithCloseFailure(0);
        this.assertShortestPathCountFailureWithCloseFailure(1);
    }

    @Test
    public void testMultiNodeShortestPathPreservesReadFailureWhenClosingFails() {
        IllegalArgumentException readFailure = new IllegalArgumentException("read failed");
        IllegalStateException closeFailure = new IllegalStateException("close failed");
        TrackingVertices source = new TrackingVertices(new Iterator<>() {
            @Override
            public boolean hasNext() {
                return true;
            }

            @Override
            public Vertex next() {
                throw readFailure;
            }
        }, closeFailure);
        IllegalArgumentException failure = Assert.assertThrows(IllegalArgumentException.class,
                                                                 () -> this.shortestPaths(source));
        Assert.assertSame(readFailure, failure);
        Assert.assertTrue(source.closed);
        Assert.assertEquals(1, failure.getSuppressed().length);
        Assert.assertSame(closeFailure, failure.getSuppressed()[0].getCause());
    }

    private void assertShortestPathCountFailureWithCloseFailure(int count) {
        List<Vertex> vertices = new ArrayList<>();
        for (long id = 1; id <= count; id++) {
            vertices.add(this.vertex(id));
        }
        IllegalStateException closeFailure = new IllegalStateException("close failed");
        TrackingVertices source = new TrackingVertices(vertices.iterator(), closeFailure);
        IllegalArgumentException failure = Assert.assertThrows(IllegalArgumentException.class,
                                                              () -> this.shortestPaths(source));
        Assert.assertTrue(failure.getMessage().contains("got: " + count));
        Assert.assertTrue(source.closed);
        Assert.assertEquals(1, failure.getSuppressed().length);
        Assert.assertSame(closeFailure, failure.getSuppressed()[0].getCause());
    }

    private NeighborRankTraverser.Step rankStep(String label, int capacity) {
        return new NeighborRankTraverser.Step(this.graph, Directions.OUT, List.of(label),
                                              100L, 0L, 10, capacity);
    }

    private Vertex vertex(long id) {
        return this.graph.addVertex(T.label, VERTEX_LABEL, T.id, id);
    }

    private void edgeLabel(String label) {
        this.graph.schema().edgeLabel(label).link(VERTEX_LABEL, VERTEX_LABEL).create();
    }

    private void createRankGraph() {
        this.edgeLabel("hop");
        this.edgeLabel("same");
        this.edgeLabel("next");
        Vertex source = this.vertex(1L);
        List<Vertex> candidates = new ArrayList<>();
        for (long i = 2; i < 2 + CANDIDATE_COUNT; i++) {
            Vertex candidate = this.vertex(i);
            source.addEdge("hop", candidate);
            candidate.addEdge("next", this.vertex(i + LEAF_ID_OFFSET));
            candidates.add(candidate);
        }
        for (Vertex candidate : candidates) {
            for (Vertex sibling : candidates) {
                if (candidate != sibling) {
                    candidate.addEdge("same", sibling);
                }
            }
        }
        this.graph.tx().commit();
    }

    private List<Map<Id, Double>> rank(int firstTop, int firstCapacity) {
        NeighborRankTraverser traverser = new NeighborRankTraverser(this.graph, 1.0, 100L);
        List<NeighborRankTraverser.Step> steps = List.of(
                new NeighborRankTraverser.Step(this.graph, Directions.OUT, List.of("hop"),
                                               100L, 0L, firstTop, firstCapacity),
                new NeighborRankTraverser.Step(this.graph, Directions.OUT, List.of("same", "next"),
                                               100L, 0L, 10, 10));
        return traverser.neighborRank(IdGenerator.of(1L), steps);
    }

    private List<List<Id>> shortestPaths(Iterator<Vertex> vertices) {
        try (MultiNodeShortestPathTraverser traverser = new MultiNodeShortestPathTraverser(this.graph)) {
            EdgeStep step = new EdgeStep(this.graph, Directions.BOTH, List.of(), Map.of(), 100L, 0L);
            return traverser.multiNodeShortestPath(vertices, step, 1, 1000L)
                            .paths().stream().map(HugeTraverser.Path::vertices).toList();
        }
    }

    private static final class TrackingVertices implements CloseableIterator<Vertex> {

        private final Iterator<Vertex> source;
        private final RuntimeException closeFailure;
        private int delivered;
        private boolean closed;

        private TrackingVertices(Iterator<Vertex> source) {
            this(source, null);
        }

        private TrackingVertices(Iterator<Vertex> source, RuntimeException closeFailure) {
            this.source = source;
            this.closeFailure = closeFailure;
        }

        @Override
        public boolean hasNext() {
            return this.source.hasNext();
        }

        @Override
        public Vertex next() {
            Vertex vertex = this.source.next();
            this.delivered++;
            return vertex;
        }

        @Override
        public void close() {
            if (!this.closed) {
                this.closed = true;
                CloseableIterator.closeIterator(this.source);
                if (this.closeFailure != null) {
                    throw this.closeFailure;
                }
            }
        }
    }
}
