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

package org.apache.hugegraph.unit.core;

import org.apache.hugegraph.backend.tx.ISchemaTransaction;
import org.apache.hugegraph.id.Id;
import org.apache.hugegraph.id.IdGenerator;
import org.apache.hugegraph.struct.schema.IndexLabel;
import org.apache.hugegraph.struct.schema.PropertyKey;
import org.apache.hugegraph.struct.schema.VertexLabel;
import org.apache.hugegraph.task.HugeTask;
import org.apache.hugegraph.task.TaskTransaction;
import org.apache.hugegraph.testutil.Assert;
import org.apache.hugegraph.type.HugeType;
import org.apache.hugegraph.type.define.Cardinality;
import org.apache.hugegraph.type.define.DataType;
import org.apache.hugegraph.type.define.IndexType;
import org.apache.hugegraph.type.define.SchemaStatus;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mockito;

public class TaskTransactionTest {

    private static final String STATUS_INDEX = "~task-index-by-~task_status";

    private VertexLabel task;
    private PropertyKey status;
    private IndexLabel index;

    @Before
    public void setUp() {
        this.task = new VertexLabel(null, IdGenerator.of(-15L), HugeTask.P.TASK);
        this.status = new PropertyKey(null, IdGenerator.of(-6L), HugeTask.P.STATUS);
        this.status.dataType(DataType.BYTE);
        this.index = this.newIndex(this.status.id());
        this.task.property(this.status.id());
        this.task.indexLabel(this.index.id());
    }

    @Test
    public void testEmptyTaskSchema() {
        TaskTransaction.checkStatusIndex(schema(null, null, null));
    }

    @Test
    public void testCompleteTaskSchema() {
        TaskTransaction.checkStatusIndex(schema(this.task, this.status, this.index));
    }

    @Test
    public void testIncompleteTaskSchema() {
        assertInvalid(this.task, this.status, null);
        assertInvalid(null, this.status, this.index);
        assertInvalid(this.task, null, this.index);
    }

    @Test
    public void testTaskWithoutStatusProperty() {
        VertexLabel task = new VertexLabel(null, this.task.id(), HugeTask.P.TASK);
        task.indexLabel(this.index.id());
        assertInvalid(task, this.status, this.index);
    }

    @Test
    public void testTaskWithoutStatusIndexLink() {
        this.task.removeIndexLabel(this.index.id());
        assertInvalid(this.task, this.status, this.index);
    }

    @Test
    public void testWrongStatusDataType() {
        this.status.dataType(DataType.INT);
        assertInvalid(this.task, this.status, this.index);
    }

    @Test
    public void testMultiValuedStatus() {
        this.status.cardinality(Cardinality.LIST);
        assertInvalid(this.task, this.status, this.index);
    }

    @Test
    public void testUnfinishedStatusIndex() {
        this.index.status(SchemaStatus.CREATING);
        assertInvalid(this.task, this.status, this.index);
    }

    @Test
    public void testWrongIndexType() {
        this.index.indexType(IndexType.UNIQUE);
        assertInvalid(this.task, this.status, this.index);
    }

    @Test
    public void testStatusIndexOnEdgeLabel() {
        this.index.baseType(HugeType.EDGE_LABEL);
        assertInvalid(this.task, this.status, this.index);
    }

    @Test
    public void testStatusIndexOnAnotherVertexLabel() {
        this.index.baseValue(IdGenerator.of(-17L));
        assertInvalid(this.task, this.status, this.index);
    }

    @Test
    public void testStatusIndexRequiresExactlyOneStatusField() {
        Id other = IdGenerator.of(-7L);
        this.task.property(other);
        assertInvalid(this.task, this.status, this.newIndex(other));
        assertInvalid(this.task, this.status, this.newIndex(this.status.id(), other));
    }

    private IndexLabel newIndex(Id... fields) {
        IndexLabel index = new IndexLabel(null, IdGenerator.of(-16L), STATUS_INDEX);
        index.baseType(HugeType.VERTEX_LABEL);
        index.baseValue(this.task.id());
        index.indexFields(fields);
        return index;
    }

    private static ISchemaTransaction schema(VertexLabel task, PropertyKey status, IndexLabel index) {
        ISchemaTransaction schema = Mockito.mock(ISchemaTransaction.class);
        Mockito.when(schema.spaceGraphName()).thenReturn("DEFAULT-sample");
        Mockito.when(schema.getVertexLabel(HugeTask.P.TASK)).thenReturn(task);
        Mockito.when(schema.getPropertyKey(HugeTask.P.STATUS)).thenReturn(status);
        Mockito.when(schema.getIndexLabel(STATUS_INDEX)).thenReturn(index);
        return schema;
    }

    private static void assertInvalid(VertexLabel task, PropertyKey status, IndexLabel index) {
        ISchemaTransaction schema = schema(task, status, index);
        IllegalStateException error = Assert.assertThrows(IllegalStateException.class,
                () -> TaskTransaction.checkStatusIndex(schema));
        Assert.assertTrue(error.getMessage().contains("DEFAULT-sample"));
        Assert.assertTrue(error.getMessage().contains(STATUS_INDEX));
    }
}
