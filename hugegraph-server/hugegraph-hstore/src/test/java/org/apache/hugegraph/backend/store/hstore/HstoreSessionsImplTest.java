/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with this
 * work for additional information regarding copyright ownership. The ASF
 * licenses this file to You under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */

package org.apache.hugegraph.backend.store.hstore;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.apache.hugegraph.backend.BackendColumn;
import org.apache.hugegraph.backend.store.BackendEntry.BackendColumnIterator;
import org.apache.hugegraph.config.HugeConfig;
import org.apache.hugegraph.exception.BackendException;
import org.apache.hugegraph.exception.ConnectionException;
import org.apache.hugegraph.pd.client.PDClient;
import org.apache.hugegraph.pd.common.PDException;
import org.apache.hugegraph.pd.grpc.Metapb;
import org.apache.hugegraph.store.HgStoreClient;
import org.apache.hugegraph.store.HgKvEntry;
import org.apache.hugegraph.store.HgStoreSession;
import org.apache.hugegraph.store.HgOwnerKey;
import org.apache.hugegraph.id.IdGenerator;
import org.apache.hugegraph.serializer.OlapKey;
import org.apache.hugegraph.store.HgKvIterator;
import org.junit.Assert;
import org.junit.Test;
import org.mockito.Mockito;

public class HstoreSessionsImplTest {

    @Test
    public void testProductionClassDoesNotReferenceTestAssert() throws IOException {
        String className = HstoreSessionsImpl.class.getSimpleName() + ".class";
        try (InputStream stream = HstoreSessionsImpl.class.getResourceAsStream(className)) {
            Assert.assertNotNull(stream);
            String classFile = new String(stream.readAllBytes(), StandardCharsets.ISO_8859_1);
            Assert.assertFalse(classFile.contains(
                             "org/apache/hugegraph/testutil/Assert"));
        }
    }

    @Test
    public void testInitAfterClearRegistersGraphAgain() throws Exception {
        String namespace = "hstore-clear-test-" + System.nanoTime();
        String graphName = namespace + "/m";
        PDClient pdClient = Mockito.mock(PDClient.class);
        HgStoreClient storeClient = Mockito.mock(HgStoreClient.class);
        Mockito.when(storeClient.openSession(Mockito.anyString()))
               .thenAnswer(invocation -> Mockito.mock(HgStoreSession.class));
        Mockito.when(storeClient.getPdClient()).thenReturn(pdClient);

        Object[] saved = setStoreClients(pdClient, storeClient, Boolean.TRUE);
        try {
            HugeConfig config = new HugeConfig(Map.of());
            HstoreStore store = new HstoreStore.HstoreSchemaStore(null, namespace, "m");

            // initBackend(), then the graph opens the store to serve requests
            store.open(config);
            store.init();
            store.open(config);
            Mockito.verify(pdClient, Mockito.times(1)).setGraph(graph(graphName));

            for (int i = 1; i <= 50; i++) {
                // clearBackend(): the graph still holds the store, so its sessions stay open
                store.open(config);
                store.clear(true);
                store.close();
                // initBackend(): open() returns early on the open sessions, init() must
                // register the graph PD deleted
                store.open(config);
                store.init();
                store.close();

                Mockito.verify(pdClient, Mockito.times(i)).delGraph(graphName);
                Mockito.verify(pdClient, Mockito.times(i + 1)).setGraph(graph(graphName));
            }
        } finally {
            setStoreClients(saved[0], saved[1], saved[2]);
        }
    }

    @Test
    public void testInitAfterFailedDeleteRegistersGraphAgain() throws Exception {
        String namespace = "hstore-clear-test-" + System.nanoTime();
        String graphName = namespace + "/m";
        PDClient pdClient = Mockito.mock(PDClient.class);
        PDException deletionFailure = new PDException(-1, "PD is not the leader");
        Mockito.doThrow(deletionFailure).when(pdClient).delGraph(graphName);
        HgStoreClient storeClient = Mockito.mock(HgStoreClient.class);
        Mockito.when(storeClient.openSession(Mockito.anyString()))
               .thenAnswer(invocation -> Mockito.mock(HgStoreSession.class));
        Mockito.when(storeClient.getPdClient()).thenReturn(pdClient);

        Object[] saved = setStoreClients(pdClient, storeClient, Boolean.TRUE);
        try {
            HugeConfig config = new HugeConfig(Map.of());
            HstoreStore store = new HstoreStore.HstoreSchemaStore(null, namespace, "m");
            store.open(config);
            store.init();

            // The store side may be gone even though PD refused the delete
            BackendException error = Assert.assertThrows(BackendException.class,
                                                        () -> store.clear(true));
            Assert.assertSame(deletionFailure, error.getCause());
            store.init();
            Mockito.verify(pdClient, Mockito.times(2)).setGraph(graph(graphName));
        } finally {
            setStoreClients(saved[0], saved[1], saved[2]);
        }
    }

    @Test
    public void testFirstOpenReportsPdFailureAndRetriesTheSameGraph() throws Exception {
        String namespace = "hstore-open-test-" + System.nanoTime();
        String graphName = namespace + "/m";
        PDClient pdClient = Mockito.mock(PDClient.class);
        PDException registrationFailure = new PDException(-1, "PD rejected the first graph registration");
        Mockito.when(pdClient.setGraph(graph(graphName)))
               .thenThrow(registrationFailure)
               .thenAnswer(invocation -> invocation.getArgument(0));
        HgStoreClient storeClient = Mockito.mock(HgStoreClient.class);
        Mockito.when(storeClient.openSession(graphName))
               .thenAnswer(invocation -> Mockito.mock(HgStoreSession.class));

        Object[] saved = setStoreClients(pdClient, storeClient, Boolean.TRUE);
        try {
            HugeConfig config = new HugeConfig(Map.of());
            HstoreStore store = new HstoreStore.HstoreSchemaStore(null, namespace, "m");

            ConnectionException failure = Assert.assertThrows(ConnectionException.class,
                                                               () -> store.open(config));
            Assert.assertTrue(failure.getMessage().contains(graphName));
            Assert.assertSame(registrationFailure, failure.getCause());
            Assert.assertFalse(store.opened());
            Mockito.verify(storeClient).openSession(graphName);

            store.open(config);
            Assert.assertTrue(store.opened());
            store.open(config);
            Mockito.verify(pdClient, Mockito.times(2)).setGraph(graph(graphName));

            store.close();
            Assert.assertTrue(store.opened());
            store.close();
            Assert.assertFalse(store.opened());
        } finally {
            setStoreClients(saved[0], saved[1], saved[2]);
        }
    }

    @Test
    public void testOpenRetriesIfFirstSessionCreationFailsAfterPdRegistration() throws Exception {
        String namespace = "hstore-borrow-test-" + System.nanoTime();
        String graphName = namespace + "/m";
        PDClient pdClient = Mockito.mock(PDClient.class);
        HgStoreClient storeClient = Mockito.mock(HgStoreClient.class);
        HgStoreSession graphSession = Mockito.mock(HgStoreSession.class);
        IllegalStateException acquisitionFailure = new IllegalStateException("Could not acquire Store session");
        Mockito.when(storeClient.openSession(graphName))
               .thenReturn(graphSession)
               .thenThrow(acquisitionFailure)
               .thenReturn(graphSession);

        Object[] saved = setStoreClients(pdClient, storeClient, Boolean.TRUE);
        try {
            HugeConfig config = new HugeConfig(Map.of());
            HstoreStore store = new HstoreStore.HstoreSchemaStore(null, namespace, "m");
            HstoreSessionsImpl failedPool = new HstoreSessionsImpl(config, namespace, "m");
            storeSessionsField().set(store, failedPool);

            ConnectionException failure = Assert.assertThrows(ConnectionException.class,
                                                               () -> store.open(config));
            Assert.assertSame(acquisitionFailure, failure.getCause());
            Assert.assertFalse(store.opened());
            Assert.assertTrue(failedPool.closed());
            Assert.assertFalse(failedPool.opened());

            store.open(config);
            Assert.assertTrue(store.opened());
            Mockito.verify(storeClient, Mockito.times(4)).openSession(graphName);
            Mockito.verify(pdClient).setGraph(graph(graphName));
            store.close();
        } finally {
            setStoreClients(saved[0], saved[1], saved[2]);
        }
    }

    @Test
    public void testOpenKeepsCleanupFailureSuppressed() throws Exception {
        PDException registrationFailure = new PDException(-1, "PD rejected the graph registration");
        IllegalStateException cleanupFailure = new IllegalStateException("Could not close session pool");
        HstoreSessions pool = Mockito.mock(HstoreSessions.class);
        Mockito.when(pool.closed()).thenReturn(true);
        Mockito.doThrow(registrationFailure).when(pool).open();
        Mockito.doThrow(cleanupFailure).when(pool).closeAfterFailedOpen();

        HstoreStore store = new HstoreStore.HstoreSchemaStore(null, "hstore-cleanup-test", "m");
        storeSessionsField().set(store, pool);

        ConnectionException failure = Assert.assertThrows(ConnectionException.class,
                                                           () -> store.open(new HugeConfig(Map.of())));
        Assert.assertSame(registrationFailure, failure.getCause());
        Assert.assertArrayEquals(new Throwable[]{cleanupFailure}, registrationFailure.getSuppressed());
        Assert.assertFalse(store.opened());
        Mockito.verify(pool).closeAfterFailedOpen();
        Mockito.verify(pool, Mockito.never()).session();
    }

    @Test
    public void testReopenAfterLastSessionCloses() throws Exception {
        String namespace = "hstore-reopen-test-" + System.nanoTime();
        String graphName = namespace + "/m";
        PDClient pdClient = Mockito.mock(PDClient.class);
        HgStoreClient storeClient = Mockito.mock(HgStoreClient.class);
        Mockito.when(storeClient.openSession(graphName))
               .thenReturn(Mockito.mock(HgStoreSession.class));

        Object[] saved = setStoreClients(pdClient, storeClient, Boolean.TRUE);
        try {
            HugeConfig config = new HugeConfig(Map.of());
            HstoreStore store = new HstoreStore.HstoreSchemaStore(null, namespace, "m");

            store.open(config);
            Field sessions = storeSessionsField();
            HstoreSessionsImpl pool = (HstoreSessionsImpl) sessions.get(store);
            store.close();
            Assert.assertFalse(store.opened());
            Assert.assertFalse(pool.opened());

            store.open(config);
            Assert.assertTrue(store.opened());
            Assert.assertSame(pool, sessions.get(store));
            Mockito.verify(pdClient).setGraph(graph(graphName));
            Mockito.verify(storeClient, Mockito.times(3)).openSession(graphName);
            store.close();
            Assert.assertFalse(store.opened());
            Assert.assertFalse(pool.opened());
        } finally {
            setStoreClients(saved[0], saved[1], saved[2]);
        }
    }

    @Test(timeout = 15000)
    public void testConcurrentOpenSharesThePoolAndBalancesBorrows() throws Exception {
        String namespace = "hstore-concurrent-open-test-" + System.nanoTime();
        String graphName = namespace + "/m";
        CountDownLatch registering = new CountDownLatch(1);
        CountDownLatch releaseRegistration = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);
        CountDownLatch bothOpened = new CountDownLatch(2);
        CountDownLatch firstClosed = new CountDownLatch(1);

        PDClient pdClient = Mockito.mock(PDClient.class);
        Mockito.when(pdClient.setGraph(graph(graphName))).thenAnswer(invocation -> {
            registering.countDown();
            Assert.assertTrue(releaseRegistration.await(5, TimeUnit.SECONDS));
            return invocation.getArgument(0);
        });
        HgStoreClient storeClient = Mockito.mock(HgStoreClient.class);
        Mockito.when(storeClient.openSession(graphName))
               .thenReturn(Mockito.mock(HgStoreSession.class));

        Object[] saved = setStoreClients(pdClient, storeClient, Boolean.TRUE);
        ExecutorService callers = Executors.newFixedThreadPool(2);
        try {
            HugeConfig config = new HugeConfig(Map.of());
            HstoreStore store = new HstoreStore.HstoreSchemaStore(null, namespace, "m");
            Future<?> first = callers.submit(() -> {
                store.open(config);
                try {
                    bothOpened.countDown();
                    Assert.assertTrue(bothOpened.await(5, TimeUnit.SECONDS));
                } finally {
                    store.close();
                }
                firstClosed.countDown();
                return null;
            });
            Assert.assertTrue(registering.await(5, TimeUnit.SECONDS));

            Future<?> second = callers.submit(() -> {
                secondStarted.countDown();
                store.open(config);
                try {
                    bothOpened.countDown();
                    Assert.assertTrue(firstClosed.await(5, TimeUnit.SECONDS));
                    Assert.assertTrue(store.opened());
                } finally {
                    store.close();
                }
                return null;
            });
            Assert.assertTrue(secondStarted.await(5, TimeUnit.SECONDS));
            Assert.assertFalse(store.opened());
            releaseRegistration.countDown();

            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
            Assert.assertFalse(store.opened());
            Mockito.verify(pdClient).setGraph(graph(graphName));
            // One pool session and one borrowed session for each caller.
            Mockito.verify(storeClient, Mockito.times(3)).openSession(graphName);
        } finally {
            releaseRegistration.countDown();
            callers.shutdownNow();
            try {
                Assert.assertTrue(callers.awaitTermination(5, TimeUnit.SECONDS));
            } finally {
                setStoreClients(saved[0], saved[1], saved[2]);
            }
        }
    }

    private static Metapb.Graph graph(String graphName) {
        return Mockito.argThat(graph -> graph != null &&
                                        graph.getGraphName().equals(graphName));
    }

    private static Field storeSessionsField() throws NoSuchFieldException {
        Field sessions = HstoreStore.class.getDeclaredField("sessions");
        sessions.setAccessible(true);
        return sessions;
    }

    /**
     * Swaps the PD and Store clients HstoreSessionsImpl keeps in static fields, so no real
     * client is created, and returns the previous values
     */
    private static Object[] setStoreClients(Object pdClient, Object storeClient,
                                            Object initialized) throws Exception {
        String[] names = {"defaultPdClient", "hgStoreClient", "initializedNode"};
        Object[] values = {pdClient, storeClient, initialized};
        Object[] previous = new Object[names.length];
        for (int i = 0; i < names.length; i++) {
            Field field = HstoreSessionsImpl.class.getDeclaredField(names[i]);
            field.setAccessible(true);
            previous[i] = field.get(null);
            field.set(null, values[i]);
        }
        return previous;
    }

    @Test
    public void testColumnIteratorPositionTracksNextUnreadKey()
            throws Exception {
        BackendColumnIterator iterator = newColumnIterator(
                new TestIterator(1, 2));

        Assert.assertTrue(iterator.hasNext());
        BackendColumn first = iterator.next();
        Assert.assertArrayEquals(keyBytes(1), first.name);

        Assert.assertTrue(iterator.hasNext());
        Assert.assertArrayEquals(keyBytes(2), iterator.position());
    }

    @Test
    public void testColumnIteratorClearsPositionWhenFullyExhausted()
            throws Exception {
        BackendColumnIterator iterator = newColumnIterator(
                new TestIterator(1));

        Assert.assertTrue(iterator.hasNext());
        iterator.next();
        Assert.assertFalse(iterator.hasNext());
        Assert.assertNull(iterator.position());
    }

    @Test
    public void testExactOlapBatchUsesNativePointKeysAndOwnerRouting() {
        byte[] vertexOwner = IdGenerator.of(9).asBytes();
        byte[] namespaced = OlapKey.format(IdGenerator.of(9), IdGenerator.of(9));
        List<HgOwnerKey> keys = List.of(HgOwnerKey.of(vertexOwner, namespaced));
        int[] calls = {0};
        HgStoreSession graph = (HgStoreSession) Proxy.newProxyInstance(HgStoreSession.class.getClassLoader(),
                new Class<?>[]{HgStoreSession.class}, (proxy, method, args) -> {
                    Assert.assertEquals("batchGetOwner", method.getName());
                    Assert.assertEquals("g+olap", args[0]);
                    Assert.assertSame(keys, args[1]);
                    Assert.assertArrayEquals(vertexOwner, keys.get(0).getOwner());
                    Assert.assertArrayEquals(namespaced, keys.get(0).getKey());
                    calls[0]++;
                    return List.of(new TestEntry(namespaced));
                });
        try (BackendColumnIterator result = HstoreSessionsImpl.getWithBatchExact(graph, "g+olap", keys)) {
            Assert.assertTrue(result.hasNext());
            Assert.assertArrayEquals(namespaced, result.next().name);
            Assert.assertFalse(result.hasNext());
        }
        Assert.assertEquals(1, calls[0]);
    }

    private static BackendColumnIterator newColumnIterator(
            HgKvIterator<HgKvEntry> iterator) throws Exception {
        Class<?> clazz = Class.forName(HstoreSessionsImpl.class.getName() +
                                       "$ColumnIterator");
        Constructor<?> constructor = clazz.getDeclaredConstructor(
                String.class, HgKvIterator.class, byte[].class, byte[].class,
                int.class);
        constructor.setAccessible(true);
        return (BackendColumnIterator) constructor.newInstance(
                "test", iterator, null, null, 0);
    }

    private static byte[] keyBytes(int key) {
        return new byte[]{(byte) key};
    }

    private static final class TestIterator implements HgKvIterator<HgKvEntry> {

        private final List<Integer> keys;
        private int offset;
        private HgKvEntry current;

        private TestIterator(Integer... keys) {
            this.keys = Arrays.asList(keys);
            this.offset = 0;
            this.current = null;
        }

        @Override
        public boolean hasNext() {
            return this.offset < this.keys.size();
        }

        @Override
        public HgKvEntry next() {
            if (!this.hasNext()) {
                throw new NoSuchElementException();
            }
            this.current = new TestEntry(keyBytes(this.keys.get(this.offset++)));
            return this.current;
        }

        @Override
        public byte[] key() {
            return this.current == null ? null : this.current.key();
        }

        @Override
        public byte[] value() {
            return this.current == null ? null : this.current.value();
        }

        @Override
        public byte[] position() {
            return this.key();
        }
    }

    private static final class TestEntry implements HgKvEntry {

        private final byte[] key;

        private TestEntry(byte[] key) {
            this.key = key;
        }

        @Override
        public byte[] key() {
            return this.key;
        }

        @Override
        public byte[] value() {
            return this.key;
        }
    }
}
