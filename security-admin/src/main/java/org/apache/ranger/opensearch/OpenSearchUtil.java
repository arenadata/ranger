/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package org.apache.ranger.opensearch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.http.entity.ContentType;
import org.apache.http.nio.entity.NStringEntity;
import org.apache.http.util.EntityUtils;
import org.apache.ranger.common.PropertiesUtil;
import org.apache.ranger.common.SearchCriteria;
import org.apache.ranger.common.SearchField;
import org.apache.ranger.common.SortField;
import org.apache.ranger.common.StringUtil;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.RestClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Component
public class OpenSearchUtil {
    private static final Logger LOG = LoggerFactory.getLogger(OpenSearchUtil.class);

    private static final ObjectMapper MAPPER               = new ObjectMapper();
    private static final String       LUCENE_SPECIAL_CHARS = "+-=&|><!(){}[]^\"~*?:\\/";
    private static final String       TRACK_TOTAL_HITS_PROPERTY = "ranger.audit.opensearch.track.total.hits";
    @Autowired
    StringUtil stringUtil;

    public OpenSearchUtil() {
    }

    public OpenSearchSearchResult searchResources(SearchCriteria searchCriteria, List<SearchField> searchFields, List<SortField> sortFields, RestClient client, String index) throws IOException {
        String body = buildSearchBody(searchCriteria, searchFields, sortFields);

        LOG.debug("OpenSearch query on index [{}]: {}", index, body);

        Request request = new Request("POST", "/" + index + "/_search");

        request.setEntity(new NStringEntity(body, ContentType.APPLICATION_JSON));

        Response                  response  = client.performRequest(request);
        String                    json      = EntityUtils.toString(response.getEntity());
        JsonNode                  root      = MAPPER.readTree(json);
        long                      totalHits = extractTotalHits(root);
        JsonNode                  hitsArray = root.at("/hits/hits");
        List<Map<String, Object>> sources   = new ArrayList<>();

        if (hitsArray.isArray()) {
            for (JsonNode hit : hitsArray) {
                JsonNode sourceNode = hit.get("_source");

                if (sourceNode != null) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> source = MAPPER.convertValue(sourceNode, Map.class);

                    sources.add(source);
                }
            }
        }

        String relation = root.at("/hits/total/relation").asText("eq");

        return new OpenSearchSearchResult(totalHits, sources, relation);
    }

    public List<Map<String, Object>> fetchByIds(RestClient client, String index, List<String> ids) throws IOException {
        if (ids == null || ids.isEmpty()) {
            return Collections.emptyList();
        }

        Map<String, Object> mgetBody = new HashMap<>();

        mgetBody.put("ids", ids);

        String   body   = MAPPER.writeValueAsString(mgetBody);
        Request request = new Request("POST", "/" + index + "/_mget");

        request.setEntity(new NStringEntity(body, ContentType.APPLICATION_JSON));

        Response                  response = client.performRequest(request);
        String                    json     = EntityUtils.toString(response.getEntity());
        JsonNode                  root     = MAPPER.readTree(json);
        JsonNode                  docsNode = root.get("docs");
        List<Map<String, Object>> results  = new ArrayList<>();

        if (docsNode != null && docsNode.isArray()) {
            for (JsonNode doc : docsNode) {
                if (doc.has("found") && doc.get("found").asBoolean()) {
                    JsonNode sourceNode = doc.get("_source");

                    if (sourceNode != null) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> source = MAPPER.convertValue(sourceNode, Map.class);

                        results.add(source);
                    }
                }
            }
        }

        return results;
    }

    /**
     * Reads hits.total in both shapes: the object form {value, relation} of
     * OpenSearch/Elasticsearch 7+ and the plain number form of older engines.
     */
    static long extractTotalHits(JsonNode root) {
        JsonNode total = root.at("/hits/total");

        if (total.isObject()) {
            return total.path("value").asLong(0);
        }

        if (total.isNumber()) {
            return total.asLong(0);
        }

        return 0;
    }

    String buildSearchBody(SearchCriteria searchCriteria, List<SearchField> searchFields, List<SortField> sortFields) {
        List<Map<String, Object>> mustClauses  = new ArrayList<>();
        Date                     fromDate      = null;
        Date                     toDate        = null;
        String                   dateFieldName = null;

        if (searchCriteria.getParamList() != null) {
            for (SearchField field : searchFields) {
                String clientFieldName = field.getClientFieldName();
                Object paramValue      = searchCriteria.getParamValue(clientFieldName);

                if (paramValue == null || paramValue.toString().isEmpty()) {
                    continue;
                }

                String                  fieldName  = field.getFieldName();
                SearchField.DATA_TYPE   dataType   = field.getDataType();
                SearchField.SEARCH_TYPE searchType = field.getSearchType();

                if (dataType == SearchField.DATA_TYPE.DATE) {
                    if (paramValue instanceof Date) {
                        if (searchType == SearchField.SEARCH_TYPE.GREATER_EQUAL_THAN || searchType == SearchField.SEARCH_TYPE.GREATER_THAN) {
                            fromDate      = (Date) paramValue;
                            dateFieldName = fieldName;
                        } else if (searchType == SearchField.SEARCH_TYPE.LESS_EQUAL_THAN || searchType == SearchField.SEARCH_TYPE.LESS_THAN) {
                            toDate        = (Date) paramValue;
                            dateFieldName = fieldName;
                        }
                    }

                    continue;
                }

                Map<String, Object> clause = buildClause(fieldName, dataType, searchType, paramValue);

                if (clause != null) {
                    mustClauses.add(clause);
                }
            }

            if (fromDate != null || toDate != null) {
                mustClauses.add(buildDateRange(dateFieldName, fromDate, toDate));
            }
        }

        Map<String, Object> query = new LinkedHashMap<>();
        Map<String, Object> bool  = new HashMap<>();

        Map<String, Object> matchAll = new HashMap<>();

        matchAll.put("match_all", new HashMap<String, Object>());

        bool.put("must", mustClauses.isEmpty() ? Collections.singletonList(matchAll) : mustClauses);

        Map<String, Object> queryClause = new HashMap<>();

        queryClause.put("bool", bool);

        query.put("query", queryClause);
        query.put("from", searchCriteria.getStartIndex());
        query.put("size", searchCriteria.getMaxRows());

        // without this OpenSearch caps the reported total at 10,000
        if (PropertiesUtil.getBooleanProperty(TRACK_TOTAL_HITS_PROPERTY, true)) {
            query.put("track_total_hits", true);
        }

        String[] sortResolved = resolveSortField(searchCriteria, sortFields);

        if (sortResolved != null) {
            List<Object>               sort       = new ArrayList<>();
            Map<String, Object>        primary    = new HashMap<>();
            Map<String, Object>        primaryDef = new HashMap<>();
            Map<String, Object>        tieBreaker = new HashMap<>();
            Map<String, Object>        tieDef     = new HashMap<>();

            primaryDef.put("order", sortResolved[1]);
            primary.put(sortResolved[0], primaryDef);
            sort.add(primary);

            // stable tie-breaker: audits can share evtTime, without a secondary
            // key the page contents is undefined between equal timestamps
            tieDef.put("order", "asc");
            tieBreaker.put("id", tieDef);
            sort.add(tieBreaker);

            query.put("sort", sort);
        }

        try {
            return MAPPER.writeValueAsString(query);
        } catch (IOException e) {
            throw new RuntimeException("Failed to serialize OpenSearch query", e);
        }
    }

    private Map<String, Object> buildClause(String fieldName, SearchField.DATA_TYPE dataType, SearchField.SEARCH_TYPE searchType, Object paramValue) {
        if (fieldName.startsWith("-")) {
            Map<String, Object> inner = buildClause(fieldName.substring(1), dataType, searchType, paramValue);

            if (inner != null) {
                Map<String, Object> mustNot = new HashMap<>();

                mustNot.put("must_not", Collections.singletonList(inner));

                Map<String, Object> negated = new HashMap<>();

                negated.put("bool", mustNot);

                return negated;
            }
        } else if (paramValue instanceof Collection) {
            Collection<?> valueList = (Collection<?>) paramValue;

            if (!valueList.isEmpty()) {
                String queryString = valueList.stream().map(v -> "(" + escapeLucene(v.toString().trim().toLowerCase()) + ")").collect(Collectors.joining(" OR "));

                Map<String, Object> queryStringClause = new HashMap<>();

                queryStringClause.put("query", queryString);
                queryStringClause.put("default_field", fieldName);

                Map<String, Object> clauseMap = new HashMap<>();

                clauseMap.put("query_string", queryStringClause);

                return clauseMap;
            }
        } else if (searchType == SearchField.SEARCH_TYPE.PARTIAL) {
            String value = paramValue.toString().trim();

            if (!value.isEmpty()) {
                // wildcard with case_insensitive mirrors the solr partial search
                // (*value* over a case-folded field); a query_string wildcard is
                // case sensitive and misses keyword values that differ in case
                Map<String, Object> wildcardParams = new HashMap<>();

                wildcardParams.put("value", "*" + escapeWildcard(value) + "*");
                wildcardParams.put("case_insensitive", Boolean.TRUE);

                Map<String, Object> clauseMap = new HashMap<>();

                clauseMap.put("wildcard", Collections.singletonMap(fieldName, wildcardParams));

                return clauseMap;
            }
        } else {
            String value = paramValue.toString().trim();

            if (!value.isEmpty()) {
                if (dataType == SearchField.DATA_TYPE.STRING && searchType != SearchField.SEARCH_TYPE.PHRASE) {
                    // case-insensitive exact match, mirroring the solr
                    // key_lower_case fields: lowercasing the query against a
                    // keyword field would miss values that differ in case
                    Map<String, Object> termParams = new HashMap<>();

                    termParams.put("value", value);
                    termParams.put("case_insensitive", Boolean.TRUE);

                    Map<String, Object> clauseMap = new HashMap<>();

                    clauseMap.put("term", Collections.singletonMap(fieldName, termParams));

                    return clauseMap;
                }

                // match_phrase takes literal text: lucene escaping here would
                // corrupt values containing '-'/'/' etc. (it is only needed for
                // query_string syntax above)
                Map<String, Object> phraseParams = new HashMap<>();

                phraseParams.put(fieldName, value);

                Map<String, Object> phrase = new HashMap<>();

                phrase.put("match_phrase", phraseParams);

                return phrase;
            }
        }

        return null;
    }

    Map<String, Object> buildDateRange(String fieldName, Date fromDate, Date toDate) {
        Map<String, Object> rangeParams = new LinkedHashMap<>();

        // epoch millis are timezone-independent and keep sub-second precision,
        // unlike a formatter with a hardcoded literal zone offset
        rangeParams.put("format", "epoch_millis");

        if (fromDate != null) {
            rangeParams.put("gte", fromDate.getTime());
        }

        if (toDate != null) {
            rangeParams.put("lte", toDate.getTime());
        }

        Map<String, Object> range = new HashMap<>();

        range.put(fieldName, rangeParams);

        Map<String, Object> rangeClause = new HashMap<>();

        rangeClause.put("range", range);

        return rangeClause;
    }

    private String[] resolveSortField(SearchCriteria searchCriteria, List<SortField> sortFields) {
        String sortBy      = searchCriteria.getSortBy();
        String querySortBy = null;

        if (sortBy != null && !sortBy.trim().isEmpty()) {
            sortBy = sortBy.trim();

            for (SortField sortField : sortFields) {
                if (sortBy.equalsIgnoreCase(sortField.getParamName())) {
                    querySortBy = sortField.getFieldName();

                    searchCriteria.setSortBy(sortField.getParamName());

                    break;
                }
            }
        }

        if (querySortBy == null) {
            for (SortField sortField : sortFields) {
                if (sortField.isDefault()) {
                    querySortBy = sortField.getFieldName();

                    searchCriteria.setSortBy(sortField.getParamName());
                    searchCriteria.setSortType(sortField.getDefaultOrder().name());

                    break;
                }
            }
        }

        if (querySortBy == null && sortBy != null && !sortBy.trim().isEmpty()
                && sortBy.trim().matches("[A-Za-z0-9_.]+")) {
            // the caller may request sorting by a known document field without a
            // declared SortField; accept plain identifiers only (no injection)
            querySortBy = sortBy.trim();
        }

        if (querySortBy != null) {
            String order = "desc".equalsIgnoreCase(searchCriteria.getSortType()) ? "desc" : "asc";

            return new String[] {querySortBy, order};
        }

        return null;
    }

    static String escapeLucene(String value) {
        StringBuilder sb = new StringBuilder();

        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);

            if (LUCENE_SPECIAL_CHARS.indexOf(c) >= 0) {
                sb.append('\\');
            }

            sb.append(c);
        }

        return sb.toString();
    }

    /**
     * Escapes the wildcard operators for a wildcard clause value: only backslash,
     * * and ? are operators there, the lucene syntax characters are literal.
     */
    static String escapeWildcard(String value) {
        return value.replace("\\", "\\\\").replace("*", "\\*").replace("?", "\\?");
    }

    public static class OpenSearchSearchResult {
        private final long                      totalHits;
        private final List<Map<String, Object>> sources;
        private final String                    totalRelation;

        public OpenSearchSearchResult(long totalHits, List<Map<String, Object>> sources) {
            this(totalHits, sources, "eq");
        }

        public OpenSearchSearchResult(long totalHits, List<Map<String, Object>> sources, String totalRelation) {
            this.totalHits     = totalHits;
            this.sources       = sources;
            this.totalRelation = totalRelation;
        }

        public String getTotalRelation() {
            return totalRelation;
        }

        public long getTotalHits() {
            return totalHits;
        }

        public List<Map<String, Object>> getSources() {
            return sources;
        }
    }
}
