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

package org.apache.hugegraph.backend.page;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.function.ToLongFunction;

import org.apache.hugegraph.id.Id;
import org.apache.hugegraph.backend.page.IdHolder.BatchIdHolder;
import org.apache.hugegraph.backend.page.IdHolder.FixedIdHolder;
import org.apache.hugegraph.query.ConditionQuery;
import org.apache.hugegraph.query.ConditionQuery.OptimizedType;
import org.apache.hugegraph.query.IdQuery;
import org.apache.hugegraph.query.Query;
import org.apache.hugegraph.backend.query.QueryBatch;
import org.apache.hugegraph.backend.query.QueryBatch.BatchIterator;
import org.apache.hugegraph.backend.query.QueryResults;
import org.apache.hugegraph.util.Bytes;
import org.apache.hugegraph.util.E;
import org.apache.hugegraph.util.InsertionOrderUtil;

public final class QueryList<R> implements AutoCloseable {

    private final Query parent;
    // The size of each page fetched by the inner page
    private final QueryResults.Fetcher<R> fetcher;
    private final List<FlattenQuery<R>> queries;

    public QueryList(Query parent, QueryResults.Fetcher<R> fetcher) {
        this.parent = parent;
        this.fetcher = fetcher;
        this.queries = new ArrayList<>();
    }

    Query parent() {
        return this.parent;
    }

    private QueryResults.Fetcher<R> fetcher() {
        return this.fetcher;
    }

    public void add(IdHolderList holders, long indexBatchSize) {
        // IdHolderList is results of one index query, the query is flattened
        this.queries.add(new IndexQuery(holders, indexBatchSize));
    }

    public void add(Query query) {
        // TODO: maybe need do dedup(for -> flatten)
        this.queries.add(new OptimizedQuery(query));
    }

    public int total() {
        int total = 0;
        for (FlattenQuery<R> q : this.queries) {
            total += q.total();
        }
        return total;
    }

    public boolean empty() {
        return this.queries.isEmpty();
    }

    @Override
    public String toString() {
        return String.format("Query{root:%s,queries:%s}",
                             this.parent, this.queries);
    }

    public QueryResults<R> fetch(int pageSize) {
        return this.fetch(pageSize, null);
    }

    public QueryResults<R> fetchRaw(int pageSize, ToLongFunction<R> sizeOf) {
        if (this.parent.noLimitAndOffset() || this.parent.paging()) {
            return this.fetch(pageSize);
        }
        return this.fetch(pageSize, new RawWindow<>(this.parent, sizeOf));
    }

    private QueryResults<R> fetch(int pageSize, RawWindow<R> raw) {
        assert !this.queries.isEmpty();
        if (this.parent.paging()) {
            @SuppressWarnings("resource") // closed by QueryResults
            PageEntryIterator<R> iter = new PageEntryIterator<>(this, pageSize);
            return QueryResults.fromBatches(iter);
        }

        Iterator<FlattenQuery<R>> source = this.queries.iterator();
        return QueryResults.flatMap(new BatchIterator<FlattenQuery<R>>() {
            @Override
            protected FlattenQuery<R> fetch() {
                if (raw != null && raw.done()) {
                    return null;
                }
                return source.hasNext() ? source.next() : null;
            }

            @Override
            protected void closeResources() throws Exception {
                QueryList.this.close();
            }
        }, query -> query.iterator(raw));
    }

    @Override
    public void close() throws Exception {
        List<Object> resources = new ArrayList<>();
        for (FlattenQuery<R> query : this.queries) {
            if (query instanceof IndexQuery indexQuery) {
                resources.addAll(indexQuery.holders);
            }
        }
        QueryBatch.closeAll(resources.toArray());
    }

    PageResults<R> fetchNext(PageInfo pageInfo, long pageSize) {
        FlattenQuery<R> query = null;
        int offset = pageInfo.offset();
        int visited = 0;
        // Find the first FlattenQuery not visited
        for (FlattenQuery<R> q : this.queries) {
            if (visited + q.total() > offset) {
                /*
                 * The first FlattenQuery not visited is found
                 * q.total() return holders size if it's IndexQuery else 1
                 */
                query = q;
                break;
            }
            visited += q.total();
        }
        E.checkNotNull(query, "query");
        assert offset >= visited;
        return query.iterator(offset - visited, pageInfo.page(), pageSize);
    }

    /**
     * A container that can generate queries
     */
    private interface FlattenQuery<R> {

        /**
         * For non-paging situation
         *
         * @return BackendEntry iterator
         */
        QueryResults<R> iterator(RawWindow<R> raw);

        /**
         * For paging situation
         *
         * @param index    position IdHolder(Query)
         * @param page     set query page
         * @param pageSize set query page size
         * @return BackendEntry iterator with page
         */
        PageResults<R> iterator(int index, String page, long pageSize);

        int total();
    }

    /**
     * Generate queries from tx.optimizeQuery()
     */
    private class OptimizedQuery implements FlattenQuery<R> {

        private final Query query;

        public OptimizedQuery(Query query) {
            this.query = query;
        }

        @Override
        public QueryResults<R> iterator(RawWindow<R> raw) {
            if (raw == null) {
                return fetcher().apply(this.query);
            }
            Query query = this.query.copy();
            query.resetActualOffset();
            query.offset(raw.offset());
            query.capacity(raw.parent.capacity());
            query.limit(raw.remaining);
            return fetcher().apply(query).filter((context, entry) -> raw.accept(entry));
        }

        @Override
        public PageResults<R> iterator(int index, String page, long pageSize) {
            // Iterate by paging
            assert index == 0;
            Query query = this.query.copy();
            query.page(page);
            // Not set limit to pageSize due to PageEntryIterator.remaining
            if (this.query.noLimit()) {
                query.limit(pageSize);
            }

            QueryResults<R> results = fetcher().apply(query);

            // Must iterate all entries before get the next page state
            QueryResults<R> fetched = results.toList();
            PageState pageState = PageInfo.pageState(results.iterator());

            return new PageResults<>(fetched, pageState);
        }

        @Override
        public int total() {
            return 1;
        }

        @Override
        public String toString() {
            return String.format("OptimizedQuery{%s}", this.query);
        }
    }

    /**
     * Generate queries from tx.indexQuery()
     */
    private class IndexQuery implements FlattenQuery<R> {

        // One IdHolder each sub-query
        private final IdHolderList holders;
        // Fetching ids size each time, default 100
        private final long batchSize;

        public IndexQuery(IdHolderList holders, long batchSize) {
            this.holders = holders;
            this.batchSize = batchSize;
        }

        @Override
        public QueryResults<R> iterator(RawWindow<R> raw) {
            // Iterate all
            if (this.holders.size() == 1) {
                return this.each(this.holders.get(0), raw);
            }
            return QueryResults.flatMap(this.holders.iterator(), holder -> this.each(holder, raw));
        }

        private QueryResults<R> each(IdHolder holder, RawWindow<R> raw) {
            assert !holder.paging();
            Query bindQuery = holder.query();
            if (raw != null) {
                return this.rawEntries(holder, raw);
            }
            this.updateOffsetIfNeeded(bindQuery);

            // Iterate by all
            if (holder instanceof FixedIdHolder) {
                // The search or joint index query may come here.
                Set<Id> ids = holder.all();
                ids = bindQuery.skipOffsetIfNeeded(ids);
                if (ids.isEmpty()) {
                    return null;
                }

                /*
                 * Sort by input ids because search index results need to keep
                 * in order by ids weight. In addition all the ids (IdQuery)
                 * can be collected by upper layer.
                 */
                return this.queryByIndexIds(bindQuery, ids, holder.keepOrder());
            }

            // Iterate by batch
            assert holder instanceof BatchIdHolder;
            return QueryResults.flatMap((BatchIdHolder) holder, h -> {
                assert ((BatchIdHolder) holder).hasNext();
                long remaining = bindQuery.remaining();
                assert remaining >= 0L || remaining == Query.NO_LIMIT;
                if (remaining > this.batchSize || remaining == Query.NO_LIMIT) {
                    /*
                     * Avoid too many ids in one time query,
                     * Assume it will get one result by each id
                     */
                    remaining = this.batchSize;
                }
                Set<Id> ids = h.fetchNext(null, remaining).ids();
                ids = bindQuery.skipOffsetIfNeeded(ids);
                if (ids.isEmpty()) {
                    return null;
                }

                return this.queryByIndexIds(bindQuery, ids, holder.keepOrder());
            });
        }

        @Override
        public PageResults<R> iterator(int index, String page, long pageSize) {
            // Iterate by paging
            E.checkArgument(0 <= index && index <= this.holders.size(),
                            "Invalid page index %s", index);
            IdHolder holder = this.holders.get(index);
            Query bindQuery = holder.query();
            PageIds pageIds = holder.fetchNext(page, pageSize);
            if (pageIds.empty()) {
                return PageResults.emptyIterator();
            }

            IdQuery query = this.indexIdQuery(bindQuery, pageIds.ids(), holder.keepOrder());
            QueryResults<R> results = fetcher().apply(query);
            return new PageResults<>(results, pageIds.pageState());
        }

        @Override
        public int total() {
            return this.holders.size();
        }

        @Override
        public String toString() {
            return String.format("IndexQuery{%s}", this.holders);
        }

        private QueryResults<R> rawEntries(IdHolder holder, RawWindow<R> window) {
            BatchIterator<Set<Id>> chunks = new BatchIterator<>() {

                private Iterator<Id> pending = holder instanceof FixedIdHolder ?
                                               holder.all().iterator() : Collections.emptyIterator();

                @Override
                protected Set<Id> fetch() {
                    long size = window.nextSize(IndexQuery.this.batchSize);
                    if (size == 0L) {
                        return null;
                    }
                    while (!this.pending.hasNext()) {
                        if (!(holder instanceof BatchIdHolder batch) || !batch.hasNext()) {
                            return null;
                        }
                        Set<Id> fetched = batch.fetchNext(null, size).ids();
                        if (!fetched.isEmpty() && fetched.size() <= size) {
                            return fetched;
                        }
                        this.pending = fetched.iterator();
                    }
                    Set<Id> ids = InsertionOrderUtil.newSet();
                    while (ids.size() < size && this.pending.hasNext()) {
                        ids.add(this.pending.next());
                    }
                    return ids;
                }

                @Override
                protected void closeResources() throws Exception {
                    QueryBatch.closeAll(holder);
                }
            };
            return QueryResults.flatMap(chunks, ids -> {
                QueryResults<R> entries = this.queryByIndexIds(holder.query(), ids, holder.keepOrder());
                return entries.filter((context, entry) -> window.accept(entry));
            });
        }

        private void updateOffsetIfNeeded(Query query) {
            Query parent = parent();
            assert parent instanceof ConditionQuery;
            ConditionQuery condition = (ConditionQuery) parent;
            // Stale range entries cannot count toward the offset, even after an intersection.
            boolean filterVertices = parent.offset() > 0L && parent.resultType().isVertex() &&
                                     parent.aggregate() == null &&
                                     (query.resultType().isRangeIndex() || condition.hasRangeCondition());
            if (condition.optimized() == OptimizedType.INDEX_FILTER || filterVertices) {
                return;
            }
            query.copyOffset(parent);
        }

        private QueryResults<R> queryByIndexIds(Query bindQuery, Set<Id> ids,
                                                boolean inOrder) {
            return fetcher().apply(this.indexIdQuery(bindQuery, ids, inOrder));
        }

        private IdQuery indexIdQuery(Query bindQuery, Set<Id> ids, boolean inOrder) {
            // The holder can query an index table; fetch graph elements by ID.
            IdQuery query = new IdQuery(parent().resultType(), bindQuery);
            query.query(ids);
            query.mustSortByInput(inOrder);
            return query;
        }
    }

    private static final class RawWindow<R> {

        private final Query parent;
        private final ToLongFunction<R> sizeOf;
        private long remaining;

        private RawWindow(Query parent, ToLongFunction<R> sizeOf) {
            this.parent = parent;
            this.sizeOf = sizeOf;
            this.remaining = parent.limit();
        }

        private boolean done() {
            return this.remaining <= 0L;
        }

        private long offset() {
            return Math.max(0L, this.parent.offset() - this.parent.actualOffset());
        }

        private long nextSize(long batchSize) {
            if (this.done()) {
                return 0L;
            }
            // An entry can group several edges, so never fetch across the offset boundary.
            long skip = this.offset();
            return Math.min(batchSize, skip > 0L ? skip : this.remaining);
        }

        private boolean accept(R entry) {
            long count = this.sizeOf.applyAsLong(entry);
            if (this.offset() > 0L) {
                this.parent.goOffset(count);
                return false;
            }
            if (this.remaining != Query.NO_LIMIT) {
                this.remaining -= count;
            }
            return true;
        }
    }

    public static class PageResults<R> {

        private final QueryResults<R> results;
        private final PageState pageState;

        public PageResults(QueryResults<R> results, PageState pageState) {
            this.results = results;
            this.pageState = pageState;
        }

        public boolean hasNextPage() {
            return !Bytes.equals(this.pageState.position(),
                                 PageState.EMPTY_BYTES);
        }

        public QueryResults<R> results() {
            return this.results;
        }

        public String page() {
            return this.pageState.toString();
        }

        public long total() {
            return this.pageState.total();
        }

        public static <R> PageResults<R> emptyIterator() {
            // Batch cursors are single-use, including those for empty pages.
            return new PageResults<>(QueryResults.empty(), PageState.EMPTY);
        }
    }
}
