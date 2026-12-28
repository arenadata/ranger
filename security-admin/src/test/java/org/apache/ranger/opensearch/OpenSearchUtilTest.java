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
import org.apache.ranger.common.SearchCriteria;
import org.apache.ranger.common.SearchField;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class OpenSearchUtilTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long         FIXED  = 1796675013000L;

    private static SearchField eventIdField() {
        return new SearchField("eventId", "id",
                               SearchField.DATA_TYPE.STRING, SearchField.SEARCH_TYPE.FULL);
    }

    @Test
    public void testBuildDateRangeUsesEpochMillis() {
        OpenSearchUtil util   = new OpenSearchUtil();
        Date           from   = new Date(FIXED);
        Map<String, Object> range = util.buildDateRange("evtTime", from, null);

        @SuppressWarnings("unchecked")
        Map<String, Object> params = (Map<String, Object>) ((Map<String, Object>) range.get("range")).get("evtTime");

        assertEquals(String.valueOf(FIXED), String.valueOf(params.get("gte")));
        assertEquals("epoch_millis", params.get("format"));
    }

    @Test
    public void testFullStringSearchMatchesCaseInsensitively() throws Exception {
        OpenSearchUtil util = new OpenSearchUtil();
        SearchCriteria criteria = new SearchCriteria();
        criteria.setStartIndex(0);
        criteria.setMaxRows(5);

        criteria.addParam("repoName", "restRepo");

        List<SearchField> fields = new ArrayList<>();
        fields.add(new SearchField("repoName", "repo",
                                   SearchField.DATA_TYPE.STRING, SearchField.SEARCH_TYPE.FULL));

        String body = util.buildSearchBody(criteria, fields, new ArrayList<>());
        JsonNode term = MAPPER.readTree(body).at("/query/bool/must").get(0).get("term").get("repo");

        assertTrue("full string search must use a term clause", term.isObject());
        assertEquals("restRepo", term.get("value").asText());
        assertTrue("term must be case insensitive", term.get("case_insensitive").asBoolean());
    }

    @Test
    public void testBuildSearchBodyAppliesBothDateBounds() throws Exception {
        OpenSearchUtil util = new OpenSearchUtil();
        SearchCriteria criteria = new SearchCriteria();
        criteria.setStartIndex(0);
        criteria.setMaxRows(5);

        long from = 1796889600000L;
        long to   = 1796976000000L;
        criteria.addParam("startDate", new Date(from));
        criteria.addParam("endDate", new Date(to));

        List<SearchField> fields = new ArrayList<>();
        fields.add(new SearchField("startDate", "evtTime",
                                   SearchField.DATA_TYPE.DATE, SearchField.SEARCH_TYPE.GREATER_EQUAL_THAN));
        fields.add(new SearchField("endDate", "evtTime", SearchField.DATA_TYPE.DATE,
                                   SearchField.SEARCH_TYPE.LESS_EQUAL_THAN));

        String body = util.buildSearchBody(criteria, fields, new ArrayList<>());
        JsonNode range = MAPPER.readTree(body).at("/query/bool/must").get(0).get("range").get("evtTime");

        assertEquals(String.valueOf(from), range.get("gte").asText());
        assertEquals(String.valueOf(to), range.get("lte").asText());
    }

    @Test
    public void testExtractTotalHitsObjectAndNumericForms() {
        JsonNode objectForm = MAPPER.valueToTree(new HashMap<String, Object>() {{
            put("hits", new HashMap<String, Object>() {{
                put("total", new HashMap<String, Object>() {{ put("value", 7); put("relation", "eq"); }});
            }});
        }});
        JsonNode numericForm = MAPPER.valueToTree(new HashMap<String, Object>() {{
            put("hits", new HashMap<String, Object>() {{ put("total", 9); }});
        }});
        JsonNode empty = MAPPER.valueToTree(new HashMap<String, Object>());

        assertEquals(7, OpenSearchUtil.extractTotalHits(objectForm));
        assertEquals(9, OpenSearchUtil.extractTotalHits(numericForm));
        assertEquals(0, OpenSearchUtil.extractTotalHits(empty));
    }

    @Test
    public void testBuildSearchBodyAddsStableTieBreakerSort() throws Exception {
        OpenSearchUtil util = new OpenSearchUtil();
        SearchCriteria criteria = new SearchCriteria();
        criteria.setStartIndex(0);
        criteria.setMaxRows(5);
        criteria.setSortBy("evtTime");
        criteria.setSortType("desc");

        String body = util.buildSearchBody(criteria, new ArrayList<>(), new ArrayList<>());
        JsonNode sort = MAPPER.readTree(body).get("sort");

        assertNotNull("sort must be present", sort);
        assertTrue("primary sort must be evtTime desc",
                   sort.get(0).has("evtTime") && "desc".equals(sort.get(0).get("evtTime").get("order").asText()));
        assertTrue("tie-breaker on the id keyword field must stabilize equal timestamps",
                   sort.size() > 1 && sort.get(1).has("id") && "asc".equals(sort.get(1).get("id").get("order").asText()));
    }

    @Test
    public void testBuildSearchBodyMapsEventIdParamToIdField() throws Exception {
        OpenSearchUtil util = new OpenSearchUtil();
        SearchCriteria criteria = new SearchCriteria();
        criteria.setStartIndex(0);
        criteria.setMaxRows(5);

        criteria.addParam("eventId", "my-uuid-event");

        List<SearchField> fields = new ArrayList<>();
        fields.add(eventIdField());

        String body = util.buildSearchBody(criteria, fields, new ArrayList<>());

        assertTrue("eventId param must translate into a query on the id field",
                   body.contains("\"id\"") && body.contains("my-uuid-event"));
    }

    @Test
    public void testPartialSearchBuildsCaseInsensitiveWildcard() throws Exception {
        OpenSearchUtil util = new OpenSearchUtil();
        SearchCriteria criteria = new SearchCriteria();
        criteria.setStartIndex(0);
        criteria.setMaxRows(5);

        criteria.addParam("resourcePath", "qa path");

        List<SearchField> fields = new ArrayList<>();
        fields.add(new SearchField("resourcePath", "resource",
                                   SearchField.DATA_TYPE.STRING, SearchField.SEARCH_TYPE.PARTIAL));

        String body = util.buildSearchBody(criteria, fields, new ArrayList<>());
        JsonNode wildcard = MAPPER.readTree(body)
                                  .path("query").path("bool").path("must").get(0)
                                  .path("wildcard").path("resource");

        assertTrue("partial search must use a wildcard clause", wildcard.isObject());
        assertEquals("*qa path*", wildcard.get("value").asText());
        assertTrue("wildcard must be case insensitive", wildcard.get("case_insensitive").asBoolean());
    }

    @Test
    public void testPartialSearchEscapesWildcardOperators() throws Exception {
        OpenSearchUtil util = new OpenSearchUtil();
        SearchCriteria criteria = new SearchCriteria();
        criteria.setStartIndex(0);
        criteria.setMaxRows(5);

        criteria.addParam("requestData", "100% a*b?");

        List<SearchField> fields = new ArrayList<>();
        fields.add(new SearchField("requestData", "reqData",
                                   SearchField.DATA_TYPE.STRING, SearchField.SEARCH_TYPE.PARTIAL));

        String body = util.buildSearchBody(criteria, fields, new ArrayList<>());

        assertTrue("user-supplied wildcard operators must stay literal",
                   body.contains("*100% a\\\\*b\\\\?*"));
    }

    @Test
    public void testReasonFullSearchUsesMatchPhrase() throws Exception {
        OpenSearchUtil util = new OpenSearchUtil();
        SearchCriteria criteria = new SearchCriteria();
        criteria.setStartIndex(0);
        criteria.setMaxRows(5);

        criteria.addParam("reason", "Hive grant FAILED: Access Denied");

        List<SearchField> fields = new ArrayList<>();
        // reason is a text field, declared as a phrase search
        fields.add(new SearchField("reason", "reason",
                                   SearchField.DATA_TYPE.STRING, SearchField.SEARCH_TYPE.PHRASE));

        String body = util.buildSearchBody(criteria, fields, new ArrayList<>());
        JsonNode clause = MAPPER.readTree(body).at("/query/bool/must").get(0);

        assertTrue("reason must be searched with a phrase clause", clause.has("match_phrase"));
        assertEquals("Hive grant FAILED: Access Denied", clause.path("match_phrase").path("reason").asText());
    }

    @Test
    public void testBuildSearchBodyTracksExactTotal() throws Exception {
        OpenSearchUtil util = new OpenSearchUtil();
        SearchCriteria criteria = new SearchCriteria();
        criteria.setStartIndex(0);
        criteria.setMaxRows(5);

        String body = util.buildSearchBody(criteria, new ArrayList<>(), new ArrayList<>());

        // without it OpenSearch caps the reported total at 10,000
        assertTrue("total count must be exact", MAPPER.readTree(body).path("track_total_hits").asBoolean());
    }
}
