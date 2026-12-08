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

package org.apache.hugegraph.store.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;

import org.apache.hugegraph.rocksdb.access.RocksDBSession;
import org.apache.hugegraph.rocksdb.access.ScanIterator;
import org.apache.hugegraph.rocksdb.access.SessionOperator;
import org.apache.hugegraph.store.HgStoreEngine;
import org.apache.hugegraph.store.business.BusinessHandlerImpl;
import org.apache.hugegraph.store.node.controller.FixGraphIdController;
import org.apache.hugegraph.store.node.grpc.HgStoreNodeService;
import org.junit.Before;
import org.junit.Test;

import com.google.protobuf.Int64Value;
import com.google.protobuf.InvalidProtocolBufferException;

public class FixGraphIdControllerTest {

    private static final int PARTITION = 7;

    private final FixGraphIdController controller = new FixGraphIdController();
    private final RocksDBSession session = mock(RocksDBSession.class);
    private final SessionOperator operator = mock(SessionOperator.class);

    @Before
    public void attachStore() throws Exception {
        HgStoreNodeService service = mock(HgStoreNodeService.class);
        HgStoreEngine engine = mock(HgStoreEngine.class);
        BusinessHandlerImpl handler = mock(BusinessHandlerImpl.class);
        when(service.getStoreEngine()).thenReturn(engine);
        when(engine.getBusinessHandler()).thenReturn(handler);
        when(handler.getSession(PARTITION)).thenReturn(session);
        when(session.sessionOp()).thenReturn(operator);
        Field serviceField = FixGraphIdController.class.getDeclaredField("nodeService");
        serviceField.setAccessible(true);
        serviceField.set(controller, service);
    }

    @Test
    public void successfulIdReadReturnsSession() throws Exception {
        when(operator.get(anyString(), any(byte[].class)))
                .thenReturn(Int64Value.of(42).toByteArray());

        assertEquals("42", controller.getNextId(PARTITION));
        verify(session).close();
    }

    @Test
    public void malformedIdReturnsSession() {
        when(operator.get(anyString(), any(byte[].class))).thenReturn(new byte[]{8});

        assertThrows(InvalidProtocolBufferException.class, () -> controller.getNextId(PARTITION));
        verify(session).close();
    }

    @Test
    public void countFailureReturnsDiagnosticSessionAfterMetadataScans() {
        ScanIterator graphs = mock(ScanIterator.class);
        ScanIterator slots = mock(ScanIterator.class);
        when(operator.scan(anyString(), any(byte[].class))).thenReturn(graphs, slots);
        when(session.getApproximateDataSize(any(byte[].class), any(byte[].class))).thenReturn(1L);
        IllegalStateException failure = new IllegalStateException("count failed");
        when(operator.keyCount(any(byte[].class), any(byte[].class), anyString())).thenThrow(failure);

        assertSame(failure,
                   assertThrows(IllegalStateException.class,
                                () -> controller.allGraphIds(PARTITION)));
        var order = inOrder(graphs, slots, session);
        order.verify(graphs).close();
        order.verify(slots).close();
        order.verify(session).close();
    }

    @Test
    public void failedGraphRangeDeletionReturnsSession() {
        IllegalStateException failure = new IllegalStateException("delete range failed");
        doThrow(failure).when(operator).deleteRange(anyString(),
                                                  any(byte[].class), any(byte[].class));

        assertSame(failure, assertThrows(IllegalStateException.class,
                                        () -> controller.deleteGraphId(PARTITION, 42)));
        verify(session).close();
    }
}
