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
import org.junit.Test;

import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class OpenSearchAccessAuditsServiceTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static void assertValidJsonArrayOfObjects(String json) throws Exception {
        JsonNode node = MAPPER.readTree(json);

        assertTrue("normalized tags must be a JSON array", node.isArray());

        for (JsonNode element : node) {
            assertTrue("each tag must be an object with a type field",
                       element.isObject() && element.has("type"));
        }
    }

    @Test
    public void testNormalizeTagsFromListOfJsonStrings() throws Exception {
        List<String> tags = Arrays.asList("{\"type\":\"PII\"}", "{\"type\":\"AUDIT\"}");

        String json = OpenSearchAccessAuditsService.normalizeTags(tags);

        assertValidJsonArrayOfObjects(json);
        assertTrue(json.contains("PII") && json.contains("AUDIT"));
    }

    @Test
    public void testNormalizeTagsFromListOfMaps() throws Exception {
        Map<String, Object> tag = new LinkedHashMap<>();
        tag.put("type", "PII");

        String json = OpenSearchAccessAuditsService.normalizeTags(Arrays.asList(tag));

        assertValidJsonArrayOfObjects(json);
        assertTrue("a map tag must keep its type value instead of its toString()",
                   json.contains("\"PII\"") && !json.contains("{type="));
    }

    @Test
    public void testNormalizeTagsWrapsPlainStrings() throws Exception {
        List<String> tags = Arrays.asList("PII", "AUDIT");

        String json = OpenSearchAccessAuditsService.normalizeTags(tags);

        assertValidJsonArrayOfObjects(json);
    }

    @Test
    public void testNormalizeTagsNull() {
        assertNull(OpenSearchAccessAuditsService.normalizeTags(null));
    }

    @Test
    public void testParseUtcPreservesInstant() {
        Date date = OpenSearchAccessAuditsService.parseUtc("2026-12-07T20:23:33.000Z");

        assertEquals(1796675013000L, date.getTime());
    }

    @Test
    public void testParseUtcNullAndGarbage() {
        assertNull(OpenSearchAccessAuditsService.parseUtc(null));
        assertNull(OpenSearchAccessAuditsService.parseUtc("not-a-date"));
    }

    @Test
    public void testTryUrlDecode() {
        assertEquals("/x/y", OpenSearchAccessAuditsService.tryUrlDecode("%2Fx%2Fy"));
        assertEquals("100% done", OpenSearchAccessAuditsService.tryUrlDecode("100% done"));
        assertNull(OpenSearchAccessAuditsService.tryUrlDecode(null));
    }

    @Test
    public void testApplyEventIdParamMapsOntoIdField() {
        Map<String, Object> paramList = new LinkedHashMap<>();
        paramList.put("eventId", "my-uuid-event");

        OpenSearchAccessAuditsService.applyEventIdParam(paramList);

        assertEquals("my-uuid-event", paramList.get("id"));
    }

    @Test
    public void testApplyEventIdParamNoopWithoutEventId() {
        Map<String, Object> paramList = new LinkedHashMap<>();
        paramList.put("accessType", "select");

        OpenSearchAccessAuditsService.applyEventIdParam(paramList);

        assertFalse(paramList.containsKey("id"));
    }

    @Test
    public void testResultWindowExceededIsRecognized() {
        assertTrue(OpenSearchAccessAuditsService.isResultWindowExceeded(
                "POST /ranger_audits/_search: HTTP/1.1 400 Bad Request\n"
                + "{\"error\":{\"root_cause\":[{\"type\":\"illegal_argument_exception\","
                + "\"reason\":\"Result window is too large, from + size must be less than or equal to: [10000]. This limit can be set by changing the [index.max_result_window] index level setting.\"}]}}"));
        assertFalse(OpenSearchAccessAuditsService.isResultWindowExceeded(
                "POST /ranger_audits/_search: HTTP/1.1 500 Internal Server Error"));
        assertFalse(OpenSearchAccessAuditsService.isResultWindowExceeded(null));
    }
}
