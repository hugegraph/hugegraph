#!/bin/bash
#
# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements.  See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License.  You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

set -euo pipefail
unset CDPATH

dist=$(cd "${1:?Expected a Server distribution directory}" && pwd -P)
work=$(mktemp -d)
work=$(cd "$work" && pwd -P)
trap 'rm -rf -- "$work"' EXIT
cd "$work"
mkdir -p "other graphs" conf/graphs
printf 'graphs=other graphs\n' > rest-server.properties

graph_config() {
    printf 'store=%s\nbackend=memory\nserializer=text\n' "$2" > "$1/$2.properties"
}

cat > verify.groovy <<'GROOVY'
import org.apache.hugegraph.HugeFactory
import org.apache.hugegraph.event.EventHub

def state = new Binding()
def shutdown = {
    if (!state.hasVariable("graph")) {
        // Graph selection registers the shutdown hook before a graph can initialize EventHub.
        EventHub.init(1)
    }
    HugeFactory.shutdown(10L)
}
try (AutoCloseable factory = shutdown;
     AutoCloseable graph = { state.variables.graph?.close() };
     AutoCloseable transaction = { state.variables.graph?.tx()?.rollback() }) {
    new GroovyShell(state).evaluate(new File(args[0]))
    assert state.graph.name() == args[1]
    assert state.g.V().count().next() == 6
    assert state.g.E().count().next() == 6
}
GROOVY

check_sample() {
    "${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "$dist/lib/*" groovy.ui.GroovyMain \
        verify.groovy "$dist/scripts/example.groovy" "$1"
}

graph_config conf/graphs hugegraph
unset HUGEGRAPH_PRELOAD_CONFIG
check_sample hugegraph

export HUGEGRAPH_PRELOAD_CONFIG="$PWD/rest-server.properties"
graph_config "other graphs" outside
check_sample outside

graph_config "other graphs" second
if check_sample outside > ambiguous.log 2>&1; then
    echo "Expected ambiguous sample target to fail" >&2
    exit 1
fi
grep -Fq "Sample data requires one configured graph" ambiguous.log

mv conf/graphs/hugegraph.properties unused.properties
graph_config "other graphs" hugegraph
check_sample hugegraph

cat > verify-init.groovy <<'GROOVY'
import org.apache.hugegraph.HugeFactory
import org.apache.hugegraph.backend.tx.ISchemaTransaction
import org.apache.hugegraph.event.EventHub
import org.apache.hugegraph.id.IdGenerator
import org.apache.hugegraph.struct.schema.IndexLabel
import org.apache.hugegraph.struct.schema.PropertyKey
import org.apache.hugegraph.struct.schema.VertexLabel
import org.apache.hugegraph.task.HugeTask
import org.apache.hugegraph.type.HugeType
import org.apache.hugegraph.type.define.DataType
import org.apache.hugegraph.type.define.SchemaStatus

def rest = new File(System.getenv("HUGEGRAPH_PRELOAD_CONFIG"))
def ready = new IllegalStateException()
def calls = []
def graph = new Expando()
def label, index, status
graph.schemaTransaction = {
    [getVertexLabel: { name -> label }, getIndexLabel: { name -> index },
     getPropertyKey: { name -> status }, spaceGraphName: { "DEFAULT-hugegraph" }] as ISchemaTransaction
}
graph.initBackend = { calls << "backend" }
graph.taskScheduler = { new Expando(init: { calls << "tasks" }) }
graph.serverStarted = { info -> throw ready }
EventHub.init(1)
HugeFactory.metaClass.'static'.open = { String path -> graph }

def runSample = { boolean valid ->
    calls.clear()
    try {
        new GroovyShell().evaluate(new File(args[0]))
        assert false : "Expected the sample to stop at or before graph startup"
    } catch (IllegalStateException e) {
        if (valid) {
            assert e.is(ready)
        } else {
            assert e.message.contains("DEFAULT-hugegraph")
            assert e.message.contains("~task-index-by-~task_status")
            assert calls.isEmpty()
        }
    }
}
for (def hstore : [false, true]) {
    graph.storeProvider = { new Expando(isHstore: { hstore }) }
    for (def enabled : [true, false]) {
        rest.text = "graphs=other graphs\ninit_store.enabled=$enabled\n"
        runSample(true)
        assert calls == (enabled && !hstore ? ["backend"] : ["tasks"])
    }
}

graph.storeProvider = { new Expando(isHstore: { true }) }
label = new VertexLabel(null, IdGenerator.of(-15L), HugeTask.P.TASK)
status = new PropertyKey(null, IdGenerator.of(-6L), HugeTask.P.STATUS)
status.dataType(DataType.BYTE)
label.property(status.id())
for (def enabled : [true, false]) {
    rest.text = "graphs=other graphs\ninit_store.enabled=$enabled\n"
    runSample(false)
}

index = new IndexLabel(null, IdGenerator.of(-16L), "~task-index-by-~task_status")
index.baseType(HugeType.VERTEX_LABEL)
index.baseValue(label.id())
index.indexField(status.id())
runSample(false)

label.indexLabel(index.id())
runSample(true)
assert calls == ["tasks"]
index.status(SchemaStatus.CREATING)
runSample(false)
index.status(SchemaStatus.CREATED)
index.baseValue(IdGenerator.of(-17L))
runSample(false)
HugeFactory.shutdown(10L)
GROOVY

"${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "$dist/lib/*" groovy.ui.GroovyMain \
    verify-init.groovy "$dist/scripts/example.groovy"
