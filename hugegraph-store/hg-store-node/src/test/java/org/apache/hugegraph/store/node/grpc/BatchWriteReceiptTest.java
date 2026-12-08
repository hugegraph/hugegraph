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

package org.apache.hugegraph.store.node.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyByte;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

import org.apache.hugegraph.pd.grpc.Metapb;
import org.apache.hugegraph.store.HgOwnerKey;
import org.apache.hugegraph.store.HgStoreSession;
import org.apache.hugegraph.store.client.HgNodePartition;
import org.apache.hugegraph.store.client.HgNodePartitionerBuilder;
import org.apache.hugegraph.store.client.HgStoreNodeManager;
import org.apache.hugegraph.store.client.HgStoreNodePartitioner;
import org.apache.hugegraph.store.client.NodeTxSessionProxy;
import org.apache.hugegraph.store.client.grpc.AbstractGrpcClient;
import org.apache.hugegraph.store.client.type.HgStoreClientException;
import org.apache.hugegraph.store.constant.HugeServerTables;
import org.apache.hugegraph.store.grpc.common.Header;
import org.apache.hugegraph.store.grpc.common.Key;
import org.apache.hugegraph.store.grpc.common.OpType;
import org.apache.hugegraph.store.grpc.common.ResCode;
import org.apache.hugegraph.store.grpc.common.ResStatus;
import org.apache.hugegraph.store.grpc.session.BatchEntry;
import org.apache.hugegraph.store.grpc.session.BatchReq;
import org.apache.hugegraph.store.grpc.session.BatchWriteReq;
import org.apache.hugegraph.store.grpc.session.FeedbackRes;
import org.apache.hugegraph.store.grpc.session.HgStoreSessionGrpc;
import org.apache.hugegraph.store.grpc.session.PartitionFaultType;
import org.apache.hugegraph.store.meta.GraphManager;
import org.apache.hugegraph.store.node.AppConfig;
import org.apache.hugegraph.store.node.util.HgGrpc;
import org.apache.hugegraph.store.pd.PdProvider;
import org.apache.hugegraph.store.raft.RaftClosure;
import org.apache.hugegraph.store.util.HgRaftError;
import org.apache.hugegraph.store.util.HgStoreConst;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import com.alipay.sofa.jraft.Status;

import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;

class BatchWriteReceiptTest {

    private static final String GRAPH = "receipt-test";
    private static final int FIRST = 31;
    private static final int SECOND = 64;

    private final Map<Integer, RaftClosure> callbacks = new ConcurrentHashMap<>();
    private final Map<Integer, Integer> submissions = new ConcurrentHashMap<>();
    private HgStoreNodeService store;
    private PdProvider pd;
    private AppConfig.Raft raft;
    private String serverName;
    private HgStoreSessionGrpc.HgStoreSessionBlockingStub client;
    private Server server;
    private ManagedChannel channel;

    @BeforeEach
    void startServer() throws Exception {
        this.store = mock(HgStoreNodeService.class);
        this.pd = mock(PdProvider.class);
        when(this.pd.getGraphManager()).thenReturn(mock(GraphManager.class));
        when(this.pd.getPartitionByCode(eq(GRAPH), anyInt())).thenAnswer(call ->
                Metapb.Partition.newBuilder().setId(call.getArgument(1)).build());
        this.recordRaftCalls((partition, done) -> {});

        AppConfig config = new AppConfig();
        this.raft = config.new Raft();
        this.raft.setRpcTimeOut(0);
        config.setRaft(this.raft);

        HgStoreSessionImpl service = new HgStoreSessionImpl();
        setField(service, "appConfig", config);
        setField(service, "storeService", this.store);
        setField(service, "pdProvider", this.pd);

        this.serverName = InProcessServerBuilder.generateName();
        this.server = InProcessServerBuilder.forName(this.serverName).directExecutor()
                                            .addService(service).build().start();
        this.channel = InProcessChannelBuilder.forName(this.serverName).directExecutor().build();
        this.client = HgStoreSessionGrpc.newBlockingStub(this.channel);
    }

    @AfterEach
    void stopServer() throws InterruptedException {
        AbstractGrpcClient.closeChannel(this.serverName + "-" + FIRST);
        AbstractGrpcClient.closeChannel(this.serverName + "-" + SECOND);
        if (this.channel != null) {
            this.channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
        if (this.server != null) {
            this.server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void reportsAnUnknownOutcomeWhenAPartitionHasNotCompleted() {
        this.recordRaftCalls((partition, done) -> {
            if (partition == FIRST) {
                complete(done, HgGrpc.success());
            }
        });

        assertDeadline(() -> this.batch(FIRST, SECOND));
        assertEquals(2, this.callbacks.size());

        // A late Raft result cannot turn the already returned deadline into an OK response.
        complete(this.callbacks.get(SECOND), HgGrpc.success());
    }

    @Test
    void aRepeatedCallbackCannotStandInForAnotherPartition() {
        this.recordRaftCalls((partition, done) -> {
            if (partition == FIRST) {
                complete(done, HgGrpc.success());
                complete(done, HgGrpc.success());
            }
        });

        assertDeadline(() -> this.batch(FIRST, SECOND));
        assertEquals(2, this.callbacks.size());
    }

    @Test
    void preservesTheLeaderHintFromACompletedFailure() {
        this.recordRaftCalls((partition, done) -> {
            if (partition == FIRST) {
                complete(done, HgGrpc.success());
            } else {
                done.onLeaderChanged(SECOND, 19L);
                done.run(HgRaftError.NOT_LEADER.toStatus());
            }
        });

        FeedbackRes response = this.batch(FIRST, SECOND);
        assertEquals(ResCode.RES_CODE_FAIL, response.getStatus().getCode());
        assertEquals(PartitionFaultType.PARTITION_FAULT_TYPE_NOT_LEADER,
                     response.getPartitionFaultResponse().getFaultType());
        assertEquals(SECOND, response.getPartitionFaultResponse()
                                     .getPartitionLeaders(0).getPartitionId());
        assertEquals(19L, response.getPartitionFaultResponse().getPartitionLeaders(0).getLeaderId());
    }

    @Test
    void preservesAnApplyFailureWhenRaftCompleted() {
        this.recordRaftCalls((partition, done) ->
                complete(done, partition == FIRST ? HgGrpc.success() :
                               HgGrpc.fail("apply failed")));

        FeedbackRes response = this.batch(FIRST, SECOND);
        assertEquals(ResCode.RES_CODE_FAIL, response.getStatus().getCode());
        assertEquals("apply failed", response.getStatus().getMsg());
    }

    @Test
    void returnsSuccessWhenAllPartitionsCompleted() {
        this.recordRaftCalls((partition, done) -> complete(done, HgGrpc.success()));

        assertEquals(ResCode.RES_CODE_OK, this.batch(FIRST, SECOND).getStatus().getCode());
        assertEquals(2, this.callbacks.size());
    }

    @Test
    void waitsForDelayedSuccessfulAndFailedCallbacks() throws Exception {
        this.raft.setRpcTimeOut(4_000);
        this.assertDelayedReceipt(HgGrpc.success());
        this.assertDelayedReceipt(HgGrpc.fail("late apply failure"));
    }

    private void assertDelayedReceipt(ResStatus expected) throws Exception {
        CountDownLatch submitted = new CountDownLatch(1);
        this.recordRaftCalls((partition, done) -> submitted.countDown());
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            var call = worker.submit(() -> this.batch(FIRST));
            await(submitted);
            assertFalse(call.isDone());

            complete(this.callbacks.get(FIRST), expected);

            assertEquals(expected, call.get(5, TimeUnit.SECONDS).getStatus());
        } finally {
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void javaClientReturnsSingleWriteTimeoutWithoutReplay() throws Exception {
        HgStoreSession session = this.storeClient();
        HgOwnerKey key = HgOwnerKey.of(new byte[]{FIRST}, new byte[]{1});

        HgStoreClientException error = assertThrows(HgStoreClientException.class,
                () -> session.put(HugeServerTables.VERTEX_TABLE, key, new byte[]{2}));

        assertEquals(io.grpc.Status.Code.DEADLINE_EXCEEDED,
                     io.grpc.Status.fromThrowable(error).getCode());
        assertEquals(Map.of(FIRST, 1), this.submissions);
        complete(this.callbacks.get(FIRST), HgGrpc.success());
    }

    @Test
    void javaClientKeepsOneAttemptForADistributedCommitWithPartialSuccess() throws Exception {
        this.recordRaftCalls((partition, done) -> {
            if (partition == FIRST) {
                complete(done, HgGrpc.success());
            }
        });
        HgStoreSession session = this.storeClient();
        session.beginTx();
        assertTrue(session.put(HugeServerTables.VERTEX_TABLE,
                               HgOwnerKey.of(new byte[]{FIRST}, new byte[]{1}), new byte[]{2}));
        assertTrue(session.put(HugeServerTables.VERTEX_TABLE,
                               HgOwnerKey.of(new byte[]{SECOND}, new byte[]{3}), new byte[]{4}));

        HgStoreClientException error = assertThrows(HgStoreClientException.class, session::commit);

        assertEquals(io.grpc.Status.Code.DEADLINE_EXCEEDED,
                     io.grpc.Status.fromThrowable(error).getCode());
        assertEquals(Map.of(FIRST, 1, SECOND, 1), this.submissions);
        assertFalse(session.isTx());
    }

    @Test
    void successfulRaftStatusWithoutAnApplyResponseCannotReturnSuccess() {
        this.recordRaftCalls((partition, done) -> done.run(Status.OK()));

        FeedbackRes response = this.batch(FIRST);
        assertEquals(ResCode.RES_CODE_FAIL, response.getStatus().getCode());
        assertTrue(response.getStatus().getMsg().contains("without an operation response"));
    }

    @Test
    void keepsBroadcastsWithoutLocalLeadersAsNoOps() {
        when(this.store.getGraphLeaderPartitionIds(GRAPH)).thenReturn(List.of());
        this.recordRaftCalls((partition, done) -> complete(done, HgGrpc.success()));

        assertEquals(ResCode.RES_CODE_OK,
                     this.batch(HgStoreConst.SCAN_ALL_PARTITIONS_ID).getStatus().getCode());
        assertTrue(this.callbacks.isEmpty());

        assertEquals(ResCode.RES_CODE_OK,
                     this.batch(FIRST, HgStoreConst.SCAN_ALL_PARTITIONS_ID).getStatus().getCode());
        assertEquals(Set.of(FIRST), this.callbacks.keySet());
    }

    @Test
    void acceptsAnEmptyBatchWithoutLookingUpRoutes() {
        assertEquals(ResCode.RES_CODE_OK, this.batch().getStatus().getCode());
        verifyNoInteractions(this.pd, this.store);
    }

    @Test
    void rejectsWritesWithoutAGraph() {
        StatusRuntimeException error = assertThrows(StatusRuntimeException.class, () ->
                this.client.withDeadlineAfter(5, TimeUnit.SECONDS).batch(request("", FIRST)));

        assertEquals(io.grpc.Status.Code.INVALID_ARGUMENT, error.getStatus().getCode());
        verifyNoInteractions(this.pd, this.store);
    }

    @Test
    void aCallbackPublishesItsOutcomeBeforeReleasingTheWaiter() throws Exception {
        BatchGrpcClosure<FeedbackRes> batch = new BatchGrpcClosure<>(1);
        RaftClosure callback = batch.newRaftClosure();
        CountDownLatch readingOutcome = new CountDownLatch(1);
        CountDownLatch releaseOutcome = new CountDownLatch(1);
        Status blockedFailure = new Status(HgRaftError.NOT_LOCAL.getNumber(), "not local") {
            @Override
            public boolean isOk() {
                readingOutcome.countDown();
                await(releaseOutcome);
                return false;
            }
        };
        ExecutorService worker = Executors.newSingleThreadExecutor();
        var completion = worker.submit(() -> callback.run(blockedFailure));
        RecordingObserver observer = new RecordingObserver();
        try {
            await(readingOutcome);
            batch.waitFinish(observer, batch::selectError, 0);

            assertNotNull(observer.error);
            assertEquals(io.grpc.Status.Code.DEADLINE_EXCEEDED,
                         io.grpc.Status.fromThrowable(observer.error).getCode());
            assertEquals(0, observer.completed);
        } finally {
            releaseOutcome.countDown();
            worker.shutdown();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
        completion.get(5, TimeUnit.SECONDS);
        assertEquals(0, observer.completed);
    }

    @Test
    void interruptReturnsCancellationAndPreservesInterruptStatus() {
        BatchGrpcClosure<FeedbackRes> batch = new BatchGrpcClosure<>(1);
        RecordingObserver observer = new RecordingObserver();
        Thread.currentThread().interrupt();
        try {
            batch.waitFinish(observer, batch::selectError, 0);

            assertNotNull(observer.error);
            assertEquals(io.grpc.Status.Code.CANCELLED,
                         io.grpc.Status.fromThrowable(observer.error).getCode());
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(0, observer.completed);
        } finally {
            Thread.interrupted();
        }
    }

    private FeedbackRes batch(int... codes) {
        return this.client.withDeadlineAfter(5, TimeUnit.SECONDS).batch(request(GRAPH, codes));
    }

    private static BatchReq request(String graph, int... codes) {
        List<BatchEntry> entries = Arrays.stream(codes).mapToObj(code -> BatchEntry.newBuilder()
                .setOpType(OpType.OP_TYPE_PUT).setStartKey(Key.newBuilder().setCode(code))
                .build()).toList();
        return BatchReq.newBuilder().setHeader(Header.newBuilder().setGraph(graph))
                       .setWriteReq(BatchWriteReq.newBuilder().addAllEntry(entries)).build();
    }

    private void recordRaftCalls(BiConsumer<Integer, RaftClosure> onSubmit) {
        doAnswer(call -> {
            int partition = call.getArgument(2);
            RaftClosure done = call.getArgument(4);
            this.submissions.merge(partition, 1, Integer::sum);
            this.callbacks.put(partition, done);
            onSubmit.accept(partition, done);
            return null;
        }).when(this.store).addRaftTask(anyByte(), eq(GRAPH), anyInt(), any(BatchReq.class),
                                       any(RaftClosure.class));
    }

    private HgStoreSession storeClient() throws ReflectiveOperationException {
        Constructor<HgStoreNodeManager> constructor =
                HgStoreNodeManager.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        HgStoreNodeManager manager = constructor.newInstance();
        HgStoreNodePartitioner partitioner = mock(HgStoreNodePartitioner.class);
        when(partitioner.partition(any(HgNodePartitionerBuilder.class), eq(GRAPH),
                                   any(byte[].class), any(byte[].class))).thenAnswer(call -> {
            int code = ((byte[]) call.getArgument(2))[0];
            HgNodePartitionerBuilder builder = call.getArgument(0);
            builder.setPartitions(Set.of(HgNodePartition.of((long) code, code, code, code)));
            return 0;
        });
        manager.setNodePartitioner(partitioner);
        for (int code : new int[]{FIRST, SECOND}) {
            String target = this.serverName + "-" + code;
            useInProcessChannel(target, this.channel);
            manager.addNode(GRAPH, manager.getNodeBuilder().setNodeId((long) code)
                                          .setAddress(target).build());
        }
        return new NodeTxSessionProxy(GRAPH, manager);
    }

    @SuppressWarnings("unchecked")
    private static void useInProcessChannel(String target, ManagedChannel channel)
            throws ReflectiveOperationException {
        Field channels = AbstractGrpcClient.class.getDeclaredField("channels");
        Field concurrency = AbstractGrpcClient.class.getDeclaredField("concurrency");
        channels.setAccessible(true);
        concurrency.setAccessible(true);
        ManagedChannel[] pool = new ManagedChannel[concurrency.getInt(null)];
        Arrays.fill(pool, channel);
        ((Map<String, ManagedChannel[]>) channels.get(null)).put(target, pool);
    }

    private static void complete(RaftClosure done, ResStatus status) {
        GrpcClosure.setResult(done, FeedbackRes.newBuilder().setStatus(status).build());
        done.run(Status.OK());
    }

    private static void assertDeadline(Executable call) {
        StatusRuntimeException error = assertThrows(StatusRuntimeException.class, call);
        assertEquals(io.grpc.Status.Code.DEADLINE_EXCEEDED, error.getStatus().getCode());
        assertTrue(error.getStatus().getDescription().contains("outcome is unknown"));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static final class RecordingObserver implements StreamObserver<FeedbackRes> {

        private Throwable error;
        private int completed;

        @Override
        public void onNext(FeedbackRes response) {
        }

        @Override
        public void onError(Throwable failure) {
            this.error = failure;
        }

        @Override
        public void onCompleted() {
            this.completed++;
        }
    }
}
