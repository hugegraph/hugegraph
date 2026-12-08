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

package org.apache.hugegraph.store.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import org.apache.hugegraph.pd.grpc.Metapb;
import org.apache.hugegraph.store.HeartbeatService;
import org.apache.hugegraph.store.HgStoreEngine;
import org.apache.hugegraph.store.PartitionEngine;
import org.apache.hugegraph.store.business.BusinessHandler;
import org.apache.hugegraph.store.meta.Partition;
import org.apache.hugegraph.store.meta.PartitionManager;
import org.apache.hugegraph.store.meta.PartitionRole;
import org.apache.hugegraph.store.meta.Store;
import org.apache.hugegraph.store.metric.HgMetricService;
import org.apache.hugegraph.store.metric.HgStoreMetric;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.rocksdb.MemoryUsageType;

public class MetricServiceTest {

    @Rule
    public final TemporaryFolder directory = new TemporaryFolder();

    @Test
    public void testHeartbeatReportsCurrentGraphsAndRaftProgress() throws Exception {
        HgStoreEngine engine = mock(HgStoreEngine.class);
        HeartbeatService heartbeat = mock(HeartbeatService.class);
        PartitionManager partitions = mock(PartitionManager.class);
        PartitionEngine raft = mock(PartitionEngine.class);
        BusinessHandler business = mock(BusinessHandler.class);
        Store store = new Store();
        store.setId(61L);
        when(engine.getHeartbeatService()).thenReturn(heartbeat);
        when(heartbeat.getStoreInfo()).thenReturn(store);
        when(engine.getBusinessHandler()).thenReturn(business);
        when(engine.getPartitionManager()).thenReturn(partitions);
        when(engine.getPartitionEngines()).thenReturn(Map.of(7, raft));
        when(engine.getDataLocations()).thenReturn(List.of(this.directory.getRoot().toString()));
        when(raft.getCommittedIndex()).thenReturn(37L, 42L);
        when(business.getApproximateMemoryUsageByType(null)).thenReturn(Map.of(MemoryUsageType.kCacheTotal, 128L));

        Partition live = new Partition();
        when(partitions.getPartitions()).thenReturn(Map.of("live", Map.of(7, live),
                                                           "missing", Map.of(7, new Partition())),
                                                    Map.of("missing", Map.of(7, new Partition())));
        when(partitions.getLocalRoleFromShard(live)).thenReturn(PartitionRole.LEADER);
        HgStoreMetric.Graph graph = new HgStoreMetric.Graph();
        graph.setApproxKeyCount(13L);
        graph.setApproxDataSize(256L);
        when(business.getGraphMetric("live", 7)).thenReturn(graph);

        var constructor = HgMetricService.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        HgMetricService service = constructor.newInstance().setHgStoreEngine(engine);
        Metapb.StoreStats first = service.getMetrics().build();
        assertEquals(61L, first.getStoreId());
        assertEquals(1, first.getPartitionCount());
        assertEquals(List.of(Metapb.GraphStats.newBuilder().setGraphName("live").setPartitionId(7)
                                   .setRole(Metapb.ShardRole.Leader).setWorkState(live.getWorkState())
                                   .setApproximateKeys(13L).setApproximateSize(256L).build()),
                     first.getGraphStatsList());
        assertEquals(List.of(raftStats(37L)), first.getRaftStatsList());
        assertTrue(first.getCapacity() > 0L);
        assertTrue(first.getSystemMetricsList().contains(
                Metapb.RecordPair.newBuilder().setKey("rocksdb.cache.total").setValue(128L).build()));

        Metapb.StoreStats second = service.getMetrics().build();
        assertTrue(second.getGraphStatsList().isEmpty());
        assertEquals(List.of(raftStats(42L)), second.getRaftStatsList());
    }

    private static Metapb.RaftStats raftStats(long index) {
        return Metapb.RaftStats.newBuilder().setPartitionId(7).setCommittedIndex(index).build();
    }
}
