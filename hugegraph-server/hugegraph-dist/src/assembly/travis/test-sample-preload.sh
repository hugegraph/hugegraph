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

def state = new Binding()
try {
    new GroovyShell(state).evaluate(new File(args[0]))
    assert state.graph.name() == args[1]
    assert state.g.V().count().next() == 6
    assert state.g.E().count().next() == 6
} finally {
    if (state.hasVariable("graph")) {
        state.graph.tx().rollback()
        state.graph.close()
        HugeFactory.shutdown(10L)
    }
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
import org.apache.hugegraph.backend.store.hstore.HstoreProvider
import org.apache.hugegraph.backend.store.memory.InMemoryDBStoreProvider

def rest = new File(System.getenv("HUGEGRAPH_PRELOAD_CONFIG"))
def ready = new IllegalStateException()
def calls = []
def graph = new Expando()
graph.initBackend = { calls << "backend" }
graph.taskScheduler = { new Expando(init: { calls << "tasks" }) }
graph.serverStarted = { info -> throw ready }
HugeFactory.metaClass.'static'.open = { String path -> graph }

for (def provider : [InMemoryDBStoreProvider.instance("sample"), new HstoreProvider()]) {
    graph.storeProvider = { provider }
    for (def enabled : [true, false]) {
        rest.text = "graphs=other graphs\ninit_store.enabled=$enabled\n"
        calls.clear()
        try {
            new GroovyShell().evaluate(new File(args[0]))
            assert false : "Expected the sample to start the graph"
        } catch (IllegalStateException e) {
            assert e.is(ready)
        }
        assert calls == (enabled && !provider.isHstore() ? ["backend"] : ["tasks"])
    }
}
GROOVY

"${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "$dist/lib/*" groovy.ui.GroovyMain \
    verify-init.groovy "$dist/scripts/example.groovy"
