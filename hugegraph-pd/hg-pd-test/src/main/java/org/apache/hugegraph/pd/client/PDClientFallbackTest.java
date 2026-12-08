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

package org.apache.hugegraph.pd.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import org.apache.hugegraph.pd.common.KVPair;
import org.apache.hugegraph.pd.common.PDException;
import org.apache.hugegraph.pd.grpc.Metapb;
import org.apache.hugegraph.pd.grpc.PDGrpc;
import org.apache.hugegraph.pd.grpc.Pdpb;
import org.junit.Test;

import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;

public class PDClientFallbackTest {

    private static final String GRAPH = "fallback-graph";
    private static final Metapb.Partition FIRST = partition(1, 0, 10);
    private static final Metapb.Partition ADJACENT = partition(2, 10, 20);
    private static final Metapb.Shard LEADER = Metapb.Shard.newBuilder()
                                                        .setRole(Metapb.ShardRole.Leader)
                                                        .setStoreId(17)
                                                        .build();

    @Test
    public void testByCodeFallsBackAfterUnavailableFullRefreshAndCachesResult() throws Exception {
        FallbackChannel channel = new FallbackChannel(PDGrpc.getGetPartitionByCodeMethod());
        channel.failRefresh = true;
        PDClient client = newClient(channel);

        assertEquals(FIRST, client.getPartitionByCode(GRAPH, 5).getKey());
        var result = client.getPartitionByCode(GRAPH, 15);
        assertEquals(ADJACENT, result.getKey());
        assertEquals(LEADER, result.getValue());
        assertEquals(2, channel.fullRefreshes.get());

        assertEquals(ADJACENT, client.getPartitionByCode(GRAPH, 15).getKey());
        assertEquals(1, channel.fallbackCalls.get());
        assertEquals(2, channel.fullRefreshes.get());
    }

    @Test
    public void testByCodeDoesNotCacheReplyAfterInvalidation() throws Exception {
        assertStaleFallbackIsNotCached(PDGrpc.getGetPartitionByCodeMethod(),
                                      client -> client.getPartitionByCode(GRAPH, 15),
                                      client -> {
                                          client.invalidPartitionCache(GRAPH, ADJACENT.getId());
                                          return null;
                                      });
    }

    @Test
    public void testByKeyDoesNotOverwriteNewerPartition() throws Exception {
        Metapb.Partition replacement = ADJACENT.toBuilder().setStartKey(12).build();
        // The overload takes an explicit code for the local lookup and uses the by-key RPC.
        assertStaleFallbackIsNotCached(PDGrpc.getGetPartitionMethod(),
                                      client -> client.getPartition(GRAPH, new byte[]{1}, 15),
                                      client -> {
                                          client.updatePartitionCache(replacement, LEADER);
                                          return replacement;
                                      });
    }

    @Test
    public void testByIdDoesNotCacheReplyAfterFullInvalidation() throws Exception {
        assertStaleFallbackIsNotCached(PDGrpc.getGetPartitionByIDMethod(),
                                      client -> client.getPartitionById(GRAPH, ADJACENT.getId()),
                                      client -> {
                                          client.invalidPartitionCache();
                                          assertEquals(FIRST, client.getCache()
                                                                    .getPartitionById(GRAPH,
                                                                                      FIRST.getId())
                                                                    .getKey());
                                          return null;
                                      });
    }

    private static void assertStaleFallbackIsNotCached(
            MethodDescriptor<?, Pdpb.GetPartitionResponse> method, Lookup lookup,
            Function<PDClient, Metapb.Partition> update) throws Exception {
        FallbackChannel channel = new FallbackChannel(method);
        channel.fallbackStarted = new CountDownLatch(1);
        channel.releaseFallback = new CountDownLatch(1);
        PDClient client = newClient(channel);
        assertEquals(FIRST, client.getPartitionById(GRAPH, FIRST.getId()).getKey());

        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            var pending = worker.submit(() -> lookup.get(client));
            assertTrue(channel.fallbackStarted.await(5, TimeUnit.SECONDS));
            Metapb.Partition expected = update.apply(client);
            channel.releaseFallback.countDown();

            // The caller still gets the completed RPC response.
            var result = pending.get(5, TimeUnit.SECONDS);
            assertEquals(ADJACENT, result.getKey());
            assertEquals(LEADER, result.getValue());
            var cached = client.getCache().getPartitionById(GRAPH, ADJACENT.getId());
            assertEquals(expected, cached == null ? null : cached.getKey());
        } finally {
            channel.releaseFallback.countDown();
            worker.shutdownNow();
        }
    }

    private static PDClient newClient(Channel channel) throws ReflectiveOperationException {
        PDClient client = PDClient.create(PDConfig.of("test:8686").setEnableCache(true));
        Field field = PDClient.class.getDeclaredField("proxy");
        field.setAccessible(true);
        ((StubProxy) field.get(client)).set(PDGrpc.newBlockingStub(channel));
        return client;
    }

    private static Metapb.Partition partition(int id, long start, long end) {
        return Metapb.Partition.newBuilder().setGraphName(GRAPH).setId(id)
                               .setStartKey(start).setEndKey(end).build();
    }

    @FunctionalInterface
    private interface Lookup {

        KVPair<Metapb.Partition, Metapb.Shard> get(PDClient client) throws PDException;
    }

    private static final class FallbackChannel extends Channel {

        private final String fallbackMethod;
        private final AtomicInteger fullRefreshes = new AtomicInteger();
        private final AtomicInteger fallbackCalls = new AtomicInteger();
        private CountDownLatch fallbackStarted;
        private CountDownLatch releaseFallback;
        private boolean failRefresh;

        private FallbackChannel(MethodDescriptor<?, Pdpb.GetPartitionResponse> fallbackMethod) {
            this.fallbackMethod = fallbackMethod.getFullMethodName();
        }

        @Override
        public String authority() {
            return "test";
        }

        @Override
        public <ReqT, RespT> ClientCall<ReqT, RespT> newCall(
                MethodDescriptor<ReqT, RespT> method, CallOptions options) {
            return new ClientCall<>() {

                private Listener<RespT> listener;

                @Override
                public void start(Listener<RespT> listener, Metadata headers) {
                    this.listener = listener;
                }

                @Override
                public void request(int numMessages) {
                }

                @Override
                public void cancel(String message, Throwable cause) {
                }

                @Override
                public void sendMessage(ReqT message) {
                    if (message instanceof Pdpb.GetPartitionByCodeRequest request) {
                        assertEquals(GRAPH, request.getGraphName());
                        assertEquals(15, request.getCode());
                    }
                }

                @Override
                @SuppressWarnings("unchecked")
                public void halfClose() {
                    Object response;
                    String name = method.getFullMethodName();
                    if (name.equals(PDGrpc.getGetCacheMethod().getFullMethodName())) {
                        response = Pdpb.CacheResponse.newBuilder()
                                .addShards(group(FIRST.getId())).addShards(group(ADJACENT.getId()))
                                .build();
                    } else if (name.equals(PDGrpc.getGetPartitionsMethod().getFullMethodName())) {
                        int count = fullRefreshes.incrementAndGet();
                        if (failRefresh && count > 1) {
                            this.listener.onClose(Status.UNAVAILABLE, new Metadata());
                            return;
                        }
                        response = Pdpb.CachePartitionResponse.newBuilder().addPartitions(FIRST)
                                                             .build();
                    } else {
                        assertEquals(fallbackMethod, name);
                        fallbackCalls.incrementAndGet();
                        if (fallbackStarted != null) {
                            fallbackStarted.countDown();
                            try {
                                assertTrue(releaseFallback.await(5, TimeUnit.SECONDS));
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new AssertionError(e);
                            }
                        }
                        response = Pdpb.GetPartitionResponse.newBuilder()
                                                           .setPartition(ADJACENT).setLeader(LEADER)
                                                           .build();
                    }
                    this.listener.onMessage((RespT) response);
                    this.listener.onClose(Status.OK, new Metadata());
                }
            };
        }

        private static Metapb.ShardGroup group(int id) {
            return Metapb.ShardGroup.newBuilder().setId(id).addShards(LEADER).build();
        }
    }
}
