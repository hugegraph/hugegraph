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

package org.apache.hugegraph.store.rocksdb;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;

import org.apache.hugegraph.rocksdb.access.RocksDBFactory;
import org.apache.hugegraph.rocksdb.access.RocksDBSession;
import org.apache.hugegraph.rocksdb.access.ScanIterator;
import org.apache.hugegraph.rocksdb.access.SessionOperator;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.rocksdb.RocksDB;

public class RocksDBFactoryTest extends BaseRocksDbTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void testDestroyWaitsForBorrowedSession() throws Exception {
        Constructor<RocksDBFactory> constructor = RocksDBFactory.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        RocksDBFactory factory = constructor.newInstance();
        factory.setHugeConfig(hConfig);
        Field executor = RocksDBFactory.class.getDeclaredField("scheduledExecutor");
        executor.setAccessible(true);
        ScheduledExecutorService scheduler = (ScheduledExecutorService) executor.get(factory);
        Method reap = RocksDBFactory.class.getDeclaredMethod("reapDestroyedDatabases");
        reap.setAccessible(true);

        String name = "leased";
        byte[] key = {1};
        byte[] value = {42};
        Path directory;
        RocksDB db;
        try {
            ScanIterator tables;
            Lock shutdownBlock;
            RocksDBSession borrowed = factory.createGraphDB(temporaryFolder.getRoot().getPath(),
                                                             name);
            try (borrowed) {
                directory = Path.of(borrowed.getDbPath());
                db = borrowed.getDB();
                shutdownBlock = borrowed.getCfHandleReadLock();
                db.put(key, value);

                factory.destroyGraphDB(name);
                assertNull(factory.queryGraphDB(name));
                reap.invoke(factory);
                assertEquals(1, borrowed.getRefCount());
                reap.invoke(factory);
                assertTrue(Files.isDirectory(directory));
                assertArrayEquals(value, db.get(key));
                tables = borrowed.sessionOp().scanRaw(null, null, 0);
            }

            try (tables) {
                reap.invoke(factory);
                assertTrue(Files.isDirectory(directory));
                assertTrue(db.isOwningHandle());
                try (ScanIterator rows = tables.next()) {
                    assertTrue(rows.hasNext());
                    RocksDBSession.BackendColumn row = rows.next();
                    assertArrayEquals(value, row.value);
                }
                assertReaperWaitsForNativeClose(tables, shutdownBlock, reap, factory, directory);
            }
            tables.close();

            assertEquals(0, borrowed.getRefCount());
            assertFalse(db.isOwningHandle());
            assertFalse(Files.exists(directory));
            assertFalse(factory.findPathInRemovedList(directory.toString()));
        } finally {
            scheduler.shutdownNow();
            factory.releaseAllGraphDB();
        }
    }

    private static void assertReaperWaitsForNativeClose(ScanIterator tables, Lock shutdownBlock,
                                                        Method reap, RocksDBFactory factory,
                                                        Path directory) throws Exception {
        FutureTask<Void> closeTask = new FutureTask<>(tables::close, null);
        FutureTask<Void> duplicateCloseTask = new FutureTask<>(tables::close, null);
        FutureTask<Object> reapTask = new FutureTask<>(() -> reap.invoke(factory));
        Thread closer = new Thread(closeTask, "close-last-rocksdb-reference");
        Thread duplicateCloser = new Thread(duplicateCloseTask, "close-same-raw-scan");
        Thread reaper = new Thread(reapTask, "reap-retired-rocksdb");
        shutdownBlock.lock();
        try {
            closer.start();
            awaitParked(closer, closeTask);
            duplicateCloser.start();
            reaper.start();
            awaitParked(reaper, reapTask);
            assertTrue("the native close is still waiting for the write lock",
                       Files.isDirectory(directory));
        } finally {
            shutdownBlock.unlock();
        }
        closeTask.get(5, TimeUnit.SECONDS);
        duplicateCloseTask.get(5, TimeUnit.SECONDS);
        reapTask.get(5, TimeUnit.SECONDS);
    }

    private static void awaitParked(Thread worker, FutureTask<?> task) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (worker.getState() != Thread.State.WAITING && !task.isDone() &&
               System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertEquals(Thread.State.WAITING, worker.getState());
    }

    @Test
    public void testCreateSession() throws NoSuchMethodException, InvocationTargetException,
                                           InstantiationException, IllegalAccessException {
        Constructor<RocksDBFactory> constructor =
                RocksDBFactory.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        RocksDBFactory factory = constructor.newInstance();
        factory.setHugeConfig(hConfig);

        try (RocksDBSession dbSession = factory.createGraphDB(temporaryFolder.getRoot().getPath(), "test1")) {
            SessionOperator op = dbSession.sessionOp();
            op.prepare();
            try {
                op.put("tbl", "k1".getBytes(), "v1".getBytes());
                op.commit();
            } catch (Exception e) {
                op.rollback();
            }

        }
        factory.destroyGraphDB("test1");
    }

    @Test
    public void testTotalKeys() {
        RocksDBFactory dbFactory = RocksDBFactory.getInstance();
        System.out.println(dbFactory.getTotalSize());

        System.out.println(dbFactory.getTotalKey().entrySet()
                                    .stream().map(e -> e.getValue()).reduce(0L, Long::sum));
    }

    @Test
    public void releaseAllGraphDB() {
        System.out.println(RocksDBFactory.class);

        RocksDBFactory rFactory = RocksDBFactory.getInstance();

        if (rFactory.queryGraphDB("bj01") == null) {
            rFactory.createGraphDB(temporaryFolder.getRoot().getPath(), "bj01");
        }

        if (rFactory.queryGraphDB("bj02") == null) {
            rFactory.createGraphDB(temporaryFolder.getRoot().getPath(), "bj02");
        }

        if (rFactory.queryGraphDB("bj03") == null) {
            rFactory.createGraphDB(temporaryFolder.getRoot().getPath(), "bj03");
        }

        RocksDBSession dbSession = rFactory.queryGraphDB("bj01");

        dbSession.checkTable("test");
        SessionOperator sessionOp = dbSession.sessionOp();
        sessionOp.prepare();

        sessionOp.put("test", "hi".getBytes(), "byebye".getBytes());
        sessionOp.commit();

        rFactory.releaseAllGraphDB();
    }
}
