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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.apache.hugegraph.HugeFactory;
import org.apache.hugegraph.HugeGraph;
import org.apache.hugegraph.backend.store.BackendEntryIterator;
import org.apache.hugegraph.backend.tx.GraphTransaction;
import org.apache.hugegraph.config.HugeConfig;
import org.apache.hugegraph.dist.RegisterUtil;
import org.apache.hugegraph.exception.LimitExceedException;
import org.apache.hugegraph.id.EdgeId;
import org.apache.hugegraph.id.Id;
import org.apache.hugegraph.id.IdGenerator;
import org.apache.hugegraph.query.ConditionQuery;
import org.apache.hugegraph.query.Query;
import org.apache.hugegraph.traversal.algorithm.EdgeExistenceTraverser;
import org.apache.hugegraph.type.HugeType;
import org.apache.hugegraph.type.define.Directions;
import org.apache.hugegraph.type.define.HugeKeys;
import org.apache.hugegraph.unit.FakeObjects;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.util.CloseableIterator;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class EdgeExistenceTraverserTest {

    private static final Id SOURCE = IdGenerator.of(1L);
    private static final Id TARGET = IdGenerator.of(2L);
    private static final Id OTHER = IdGenerator.of(3L);

    @Rule
    public final TemporaryFolder directory = new TemporaryFolder();

    @BeforeClass
    public static void registerBackends() {
        RegisterUtil.registerBackends();
    }

    @Test
    public void testLimitAppliesToMatchingEdgesInMemory() throws Exception {
        this.assertLimitAppliesToMatches("memory");
    }

    @Test
    public void testLimitAppliesToMatchingEdgesInRocksDB() throws Exception {
        this.assertLimitAppliesToMatches("rocksdb");
    }

    @Test
    public void testLabeledMemoryMatchesExactTargetAndSortValue() throws Exception {
        HugeConfig config = FakeObjects.newConfig();
        config.setProperty("store", "edge_label_" + UUID.randomUUID().toString().substring(0, 8));
        HugeGraph graph = HugeFactory.open(config);
        try {
            graph.initBackend();
            var schema = graph.schema();
            schema.vertexLabel("node").useCustomizeNumberId().create();
            schema.propertyKey("ordinal").asInt().create();
            schema.edgeLabel("link").sourceLabel("node").targetLabel("node").create();
            Id rankedLabel = schema.edgeLabel("ranked").sourceLabel("node").targetLabel("node")
                                   .properties("ordinal").multiTimes().sortKeys("ordinal").create()
                                   .id();
            Vertex source = graph.addVertex(T.label, "node", T.id, 1L);
            Vertex target = graph.addVertex(T.label, "node", T.id, 2L);
            Vertex longerId = graph.addVertex(T.label, "node", T.id, 20L);
            Edge plain = source.addEdge("link", target);
            source.addEdge("link", longerId);
            Edge ranked = source.addEdge("ranked", target, "ordinal", 1);
            source.addEdge("ranked", target, "ordinal", 10);
            Edge rankedOther = source.addEdge("ranked", longerId, "ordinal", 1);
            graph.tx().commit();

            var traverser = new EdgeExistenceTraverser(graph);
            List<Edge> plainMatches = drain(traverser.queryEdgeExistence(
                                            SOURCE, TARGET, "link", "", Query.NO_LIMIT));
            assertEquals(List.of(plain.id()), plainMatches.stream().map(Edge::id).toList());
            String sort = ((EdgeId) ranked.id()).sortValues();
            List<Edge> rankedMatches = drain(traverser.queryEdgeExistence(
                                             SOURCE, TARGET, "ranked", sort, Query.NO_LIMIT));
            assertEquals(List.of(ranked.id()), rankedMatches.stream().map(Edge::id).toList());
            assertTrue(drain(traverser.queryEdgeExistence(SOURCE, TARGET, "ranked", sort, 0L))
                       .isEmpty());

            ConditionQuery bySortValue = new ConditionQuery(HugeType.EDGE);
            bySortValue.eq(HugeKeys.OWNER_VERTEX, SOURCE);
            bySortValue.eq(HugeKeys.DIRECTION, Directions.OUT);
            bySortValue.eq(HugeKeys.LABEL, rankedLabel);
            bySortValue.eq(HugeKeys.SUB_LABEL, rankedLabel);
            bySortValue.eq(HugeKeys.SORT_VALUES, sort);
            assertEquals(Set.of(ranked.id(), rankedOther.id()), drain(graph.edges(bySortValue))
                        .stream().map(Edge::id).collect(Collectors.toSet()));
        } finally {
            graph.close();
        }
    }

    @Test
    public void testStopsReadingAtLastMatchAndClosesOnce() {
        TrackingEdges candidates = new TrackingEdges(edgeTo(OTHER), edgeTo(TARGET),
                                                     edgeTo(TARGET));
        var traverser = new EdgeExistenceTraverser(graphWith(candidates));
        Iterator<Edge> result = traverser.queryEdgeExistence(SOURCE, TARGET, null, "", 1L);

        assertTrue(result.hasNext());
        assertTrue(result.hasNext());
        assertEquals(TARGET, result.next().inVertex().id());
        assertFalse(result.hasNext());
        assertFalse(result.hasNext());
        CloseableIterator.closeIterator(result);

        assertEquals(2, candidates.read);
        assertEquals(1, candidates.closed);
    }

    @Test
    public void testCandidateCapacityIsSeparateAndClosesOnFirstProbe() {
        TrackingEdges candidates = new TrackingEdges(edgeTo(OTHER), edgeTo(TARGET));
        var traverser = new EdgeExistenceTraverser(graphWith(candidates));
        long previous = Query.defaultCapacity(1L);
        try {
            Iterator<Edge> result = traverser.queryEdgeExistence(SOURCE, TARGET, null, "", 1L);
            assertThrows(LimitExceedException.class, result::hasNext);
            assertEquals(1, candidates.closed);
        } finally {
            Query.defaultCapacity(previous);
        }
    }

    @Test
    public void testDisabledCapacityAndUnlimitedResult() {
        TrackingEdges candidates = new TrackingEdges(edgeTo(OTHER), edgeTo(TARGET),
                                                     edgeTo(TARGET));
        var traverser = new EdgeExistenceTraverser(graphWith(candidates));
        long previous = Query.defaultCapacity(Query.NO_CAPACITY);
        try {
            assertEquals(2, drain(traverser.queryEdgeExistence(SOURCE, TARGET, "", "", -1L)).size());
            assertEquals(3, candidates.read);
            assertEquals(1, candidates.closed);
        } finally {
            Query.defaultCapacity(previous);
        }
    }

    @Test
    public void testChecksLimitsBeforeOpeningTheScan() {
        HugeGraph graph = new FakeObjects().graph();
        var traverser = new EdgeExistenceTraverser(graph);
        long previous = Query.defaultCapacity(1L);
        try {
            assertFalse(traverser.queryEdgeExistence(SOURCE, TARGET, null, "", 0L).hasNext());
            assertThrows(IllegalArgumentException.class,
                         () -> traverser.queryEdgeExistence(SOURCE, TARGET, null, "", -2L));
            assertThrows(IllegalArgumentException.class,
                         () -> traverser.queryEdgeExistence(SOURCE, TARGET, null, "", 2L));
            verify(graph, never()).edges(any(Query.class));
        } finally {
            Query.defaultCapacity(previous);
        }
    }

    private void assertLimitAppliesToMatches(String backend) throws Exception {
        boolean rocksdb = "rocksdb".equals(backend);
        HugeConfig config = FakeObjects.newConfig();
        config.setProperty("backend", backend);
        config.setProperty("store", "edge_exists_" + UUID.randomUUID().toString().substring(0, 8));
        if (rocksdb) {
            Path path = this.directory.newFolder().toPath();
            config.setProperty("serializer", "binary");
            config.setProperty("rocksdb.data_path", path.toString());
            config.setProperty("rocksdb.wal_path", path.toString());
        }
        HugeGraph graph = HugeFactory.open(config);
        try {
            graph.initBackend();
            var schema = graph.schema();
            schema.vertexLabel("node").useCustomizeNumberId().create();
            if (rocksdb) {
                schema.propertyKey("ordinal").asInt().create();
                schema.edgeLabel("distractor_link").sourceLabel("node").targetLabel("node")
                      .properties("ordinal").multiTimes().sortKeys("ordinal").create();
            }
            List<String> labels = List.of("first_link", "second_link");
            for (String label : labels) {
                schema.edgeLabel(label).sourceLabel("node").targetLabel("node").create();
            }
            Vertex source = graph.addVertex(T.label, "node", T.id, 1L);
            Vertex a = graph.addVertex(T.label, "node", T.id, 2L);
            Vertex b = graph.addVertex(T.label, "node", T.id, 3L);
            if (rocksdb) {
                // Place the target after more than one binary backend batch.
                for (int i = 0; i <= BackendEntryIterator.INLINE_BATCH_SIZE; i++) {
                    source.addEdge("distractor_link", a, "ordinal", i);
                }
            }
            for (String label : labels) {
                source.addEdge(label, a);
                source.addEdge(label, b);
            }
            graph.tx().commit();

            Query firstNeighbor = GraphTransaction.constructEdgesQuery(SOURCE, Directions.OUT,
                                                                       new Id[0]);
            firstNeighbor.limit(1L);
            List<Edge> prefix = drain(graph.edges(firstNeighbor));
            assertEquals(1, prefix.size());
            Id target = TARGET.equals(prefix.get(0).inVertex().id()) ? OTHER : TARGET;
            var traverser = new EdgeExistenceTraverser(graph);

            List<Edge> one = drain(traverser.queryEdgeExistence(SOURCE, target, null, "", 1L));
            assertEquals(1, one.size());
            assertEquals(target, one.get(0).inVertex().id());

            List<Edge> all = drain(traverser.queryEdgeExistence(SOURCE, target, null, "", -1L));
            assertEquals(2, all.size());
            assertTrue(all.stream().allMatch(edge -> target.equals(edge.inVertex().id())));

            if (rocksdb) {
                List<Edge> labeled = drain(traverser.queryEdgeExistence(
                                           SOURCE, target, labels.get(0), "", 1L));
                assertEquals(1, labeled.size());
                assertEquals(labels.get(0), labeled.get(0).label());
            } else {
                all.get(0).remove();
                source.addEdge(labels.get(0), source);
                assertEquals(1, drain(traverser.queryEdgeExistence(
                                     SOURCE, target, null, "", 2L)).size());
                assertEquals(1, drain(traverser.queryEdgeExistence(
                                     SOURCE, SOURCE, null, "", 1L)).size());
                assertTrue(graph.tx().isOpen());
                graph.tx().rollback();
                assertEquals(2, drain(traverser.queryEdgeExistence(
                                     SOURCE, target, null, "", 2L)).size());
                assertTrue(drain(traverser.queryEdgeExistence(
                                 SOURCE, SOURCE, null, "", 1L)).isEmpty());
            }
        } finally {
            graph.close();
        }
    }

    private static List<Edge> drain(Iterator<Edge> iterator) {
        try {
            List<Edge> edges = new ArrayList<>();
            iterator.forEachRemaining(edges::add);
            return edges;
        } finally {
            CloseableIterator.closeIterator(iterator);
        }
    }

    private static HugeGraph graphWith(Iterator<Edge> candidates) {
        HugeGraph graph = new FakeObjects().graph();
        when(graph.edges(any(Query.class))).thenReturn(candidates);
        return graph;
    }

    private static Edge edgeTo(Id id) {
        Edge edge = mock(Edge.class);
        Vertex vertex = mock(Vertex.class);
        when(vertex.id()).thenReturn(id);
        when(edge.inVertex()).thenReturn(vertex);
        return edge;
    }

    private static class TrackingEdges implements Iterator<Edge>, AutoCloseable {

        private final Iterator<Edge> edges;
        private int read;
        private int closed;

        private TrackingEdges(Edge... edges) {
            this.edges = List.of(edges).iterator();
        }

        @Override
        public boolean hasNext() {
            return this.edges.hasNext();
        }

        @Override
        public Edge next() {
            this.read++;
            return this.edges.next();
        }

        @Override
        public void close() {
            this.closed++;
        }
    }
}
