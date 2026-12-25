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

import org.apache.ranger.audit.provider.MiscUtil;
import org.apache.ranger.common.MessageEnums;
import org.apache.ranger.common.PropertiesUtil;
import org.apache.ranger.common.RESTErrorUtil;
import org.apache.ranger.common.SearchCriteria;
import org.apache.ranger.db.XXServiceDefDao;
import org.apache.ranger.entity.XXService;
import org.apache.ranger.entity.XXServiceDef;
import org.apache.ranger.opensearch.OpenSearchUtil.OpenSearchSearchResult;
import org.apache.ranger.view.VXAccessAudit;
import org.apache.ranger.view.VXAccessAuditList;
import org.apache.ranger.view.VXLong;
import org.elasticsearch.client.RestClient;
import org.elasticsearch.client.ResponseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Map;

@Service
@Scope("singleton")
public class OpenSearchAccessAuditsService extends org.apache.ranger.AccessAuditsService {
    private static final Logger LOG = LoggerFactory.getLogger(OpenSearchAccessAuditsService.class);

    @Autowired
    OpenSearchMgr openSearchMgr;

    @Autowired
    OpenSearchUtil openSearchUtil;

    public VXAccessAuditList searchXAccessAudits(SearchCriteria searchCriteria) {
        RestClient    client              = openSearchMgr.getClient();
        final boolean hiveQueryVisibility = PropertiesUtil.getBooleanProperty("ranger.audit.hive.query.visibility", true);

        if (client == null) {
            LOG.warn("OpenSearch client is null, so not running the query.");

            throw restErrorUtil.createRESTException("Error connecting to OpenSearch", MessageEnums.ERROR_SYSTEM);
        }

        Map<String, Object> paramList = searchCriteria.getParamList();

        applyEventIdParam(paramList);

        updateUserExclusion(paramList);

        OpenSearchSearchResult result;

        try {
            result = openSearchUtil.searchResources(searchCriteria, searchFields, sortFields, client, openSearchMgr.getIndex());
        } catch (ResponseException e) {
            if (isResultWindowExceeded(e.getMessage())) {
                long requestedUpTo = (long) searchCriteria.getStartIndex() + searchCriteria.getMaxRows();

                LOG.warn("OpenSearch rejected the query, requested records up to {} exceed index.max_result_window: {}", requestedUpTo, e.getMessage());

                throw restErrorUtil.createRESTException("Unable to load audit records up to position " + requestedUpTo + ": it exceeds the OpenSearch index.max_result_window limit. Narrow the search filters, or ask the administrator to increase index.max_result_window on the audit index.");
            }

            LOG.warn("OpenSearch query failed: {}", e.getMessage());

            throw restErrorUtil.createRESTException("Error querying OpenSearch", MessageEnums.ERROR_SYSTEM);
        } catch (IOException e) {
            LOG.warn("OpenSearch query failed: {}", e.getMessage());

            throw restErrorUtil.createRESTException("Error querying OpenSearch", MessageEnums.ERROR_SYSTEM);
        }

        List<VXAccessAudit> xAccessAuditList = new ArrayList<>();

        for (Map<String, Object> source : result.getSources()) {
            VXAccessAudit vXAccessAudit = populateViewBean(source);
            String        serviceType   = vXAccessAudit.getServiceType();
            boolean       isHive        = "hive".equalsIgnoreCase(serviceType);

            if (!hiveQueryVisibility && isHive) {
                vXAccessAudit.setRequestData(null);
            } else if (isHive) {
                String accessType = vXAccessAudit.getAccessType();

                if ("grant".equalsIgnoreCase(accessType) || "revoke".equalsIgnoreCase(accessType)) {
                    String requestData = vXAccessAudit.getRequestData();

                    vXAccessAudit.setRequestData(tryUrlDecode(requestData));
                }
            }

            xAccessAuditList.add(vXAccessAudit);
        }

        VXAccessAuditList returnList = new VXAccessAuditList();

        returnList.setPageSize(searchCriteria.getMaxRows());
        returnList.setResultSize(result.getSources().size());
        returnList.setTotalCount(result.getTotalHits());

        if (!"eq".equals(result.getTotalRelation())) {
            LOG.warn("OpenSearch returned an approximate total count (relation={}, value={}), the audit total shown may be capped. Check that ranger.audit.opensearch.track.total.hits is true.", result.getTotalRelation(), result.getTotalHits());
        }
        returnList.setStartIndex(searchCriteria.getStartIndex());
        returnList.setVXAccessAudits(xAccessAuditList);

        return returnList;
    }

    static boolean isResultWindowExceeded(String message) {
        return message != null && message.contains("max_result_window");
    }

    public void setRestErrorUtil(RESTErrorUtil restErrorUtil) {
        this.restErrorUtil = restErrorUtil;
    }

    public VXLong getXAccessAuditSearchCount(SearchCriteria searchCriteria) {
        RestClient client = openSearchMgr.getClient();

        if (client == null) {
            LOG.warn("OpenSearch client is null, so not running the count query.");

            throw restErrorUtil.createRESTException("Error connecting to OpenSearch", MessageEnums.ERROR_SYSTEM);
        }

        SearchCriteria countCriteria = new SearchCriteria();

        countCriteria.setStartIndex(0);
        countCriteria.setMaxRows(0);

        if (searchCriteria.getParamList() != null) {
            for (Map.Entry<String, Object> param : searchCriteria.getParamList().entrySet()) {
                countCriteria.addParam(param.getKey(), param.getValue());
            }

            // the count must run under the same filters the list applies
            // (eventId deep-link, user exclusion) or it drifts from searchXAccessAudits
            applyEventIdParam(countCriteria.getParamList());

            updateUserExclusion(countCriteria.getParamList());
        }

        OpenSearchSearchResult result;

        try {
            result = openSearchUtil.searchResources(countCriteria, searchFields, sortFields, client, openSearchMgr.getIndex());
        } catch (IOException e) {
            LOG.warn("OpenSearch count query failed: {}", e.getMessage());

            throw restErrorUtil.createRESTException("Error querying OpenSearch", MessageEnums.ERROR_SYSTEM);
        }

        VXLong vXLong = new VXLong();

        vXLong.setValue(result.getTotalHits());

        return vXLong;
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper TAG_MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /**
     * Renders audit tags as a JSON array of objects with a "type" field, which is
     * the shape the UI expects from JSON.parse. Handles the historical form where
     * each tag is stored as a JSON string, already-deserialized maps, and plain
     * strings (wrapped as {"type": <string>}).
     */
    static String normalizeTags(Object tags) {
        if (tags == null) {
            return null;
        }

        try {
            if (tags instanceof Collection) {
                List<Object> normalized = new ArrayList<>();

                for (Object tag : (Collection<?>) tags) {
                    if (tag == null) {
                        continue;
                    }

                    if (tag instanceof Map) {
                        // an already-deserialized tag must not go through
                        // toString(): that yields {k=v}, not JSON
                        normalized.add(TAG_MAPPER.readTree(TAG_MAPPER.writeValueAsString(tag)));

                        continue;
                    }

                    try {
                        normalized.add(TAG_MAPPER.readTree(tag.toString()));
                    } catch (Exception parseError) {
                        normalized.add(TAG_MAPPER.createObjectNode().put("type", tag.toString()));
                    }
                }

                return TAG_MAPPER.writeValueAsString(normalized);
            }

            String value = tags.toString();

            try {
                TAG_MAPPER.readTree(value);

                return value;
            } catch (Exception parseError) {
                return TAG_MAPPER.writeValueAsString(TAG_MAPPER.createObjectNode().put("type", value));
            }
        } catch (Exception e) {
            LOG.warn("Failed to normalize audit tags: {}", e.getMessage());

            return tags.toString();
        }
    }

    /**
     * Maps the eventId search parameter onto the id field, mirroring the solr
     * audit service: without the remap the UI deep-link by Audit ID silently
     * drops the filter, because the search field list has no eventId entry.
     */
    static void applyEventIdParam(Map<String, Object> paramList) {
        Object eventId = paramList.get("eventId");

        if (eventId != null) {
            paramList.put("id", eventId.toString());
        }
    }

    /**
     * Parses the ISO-8601 UTC instant written by the audit writers preserving the
     * exact instant (unlike LocalDateTime-based parsing, which re-interprets the
     * wall-clock time in the JVM timezone). Returns null on null or unparseable input.
     */
    static Date parseUtc(Object value) {
        if (value == null) {
            return null;
        }

        try {
            return Date.from(java.time.Instant.parse(value.toString()));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * URL-decodes hive grant/revoke request data, returning the raw value when the
     * input is not validly encoded (e.g. a literal '%' inside grant statements).
     */
    static String tryUrlDecode(String value) {
        if (value == null) {
            return null;
        }

        try {
            return java.net.URLDecoder.decode(value, "UTF-8");
        } catch (UnsupportedEncodingException | IllegalArgumentException e) {
            return value;
        }
    }

    private VXAccessAudit populateViewBean(Map<String, Object> source) {
        VXAccessAudit accessAudit = new VXAccessAudit();
        Object        value;

        value = source.get("id");
        if (value != null) {
            accessAudit.setId((long) value.hashCode());
            accessAudit.setEventId(value.toString());
        }

        value = source.get("cluster");
        if (value != null) {
            accessAudit.setClusterName(value.toString());
        }

        value = source.get("zoneName");
        if (value != null) {
            accessAudit.setZoneName(value.toString());
        }

        value = source.get("agentHost");
        if (value != null) {
            accessAudit.setAgentHost(value.toString());
        }

        value = source.get("policyVersion");
        if (value != null) {
            accessAudit.setPolicyVersion(MiscUtil.toLong(value));
        }

        value = source.get("access");
        if (value != null) {
            accessAudit.setAccessType(value.toString());
        }

        value = source.get("enforcer");
        if (value != null) {
            accessAudit.setAclEnforcer(value.toString());
        }

        value = source.get("agent");
        if (value != null) {
            accessAudit.setAgentId(value.toString());
        }

        value = source.get("repo");
        if (value != null) {
            accessAudit.setRepoName(value.toString());

            XXService xxService = daoManager.getXXService().findByName(accessAudit.getRepoName());

            if (xxService != null) {
                accessAudit.setRepoDisplayName(xxService.getDisplayName());
            }
        }

        value = source.get("sess");
        if (value != null) {
            accessAudit.setSessionId(value.toString());
        }

        value = source.get("reqUser");
        if (value != null) {
            accessAudit.setRequestUser(value.toString());
        }

        value = source.get("reqData");
        if (value != null) {
            accessAudit.setRequestData(value.toString());
        }

        value = source.get("resource");
        if (value != null) {
            accessAudit.setResourcePath(value.toString());
        }

        value = source.get("cliIP");
        if (value != null) {
            accessAudit.setClientIP(value.toString());
        }

        value = source.get("result");
        if (value != null) {
            accessAudit.setAccessResult(MiscUtil.toInt(value));
        }

        value = source.get("policy");
        if (value != null) {
            accessAudit.setPolicyId(MiscUtil.toLong(value));
        }

        value = source.get("repoType");
        if (value != null) {
            accessAudit.setRepoType(MiscUtil.toInt(value));

            if (null != daoManager) {
                XXServiceDefDao xxServiceDef = daoManager.getXXServiceDef();

                if (xxServiceDef != null) {
                    XXServiceDef xServiceDef = xxServiceDef.getById((long) accessAudit.getRepoType());

                    if (xServiceDef != null) {
                        accessAudit.setServiceType(xServiceDef.getName());
                        accessAudit.setServiceTypeDisplayName(xServiceDef.getDisplayName());
                    }
                }
            }
        }

        value = source.get("resType");
        if (value != null) {
            accessAudit.setResourceType(value.toString());
        }

        value = source.get("reason");
        if (value != null) {
            accessAudit.setResultReason(value.toString());
        }

        value = source.get("action");
        if (value != null) {
            accessAudit.setAction(value.toString());
        }

        value = source.get("evtTime");
        if (value != null) {
            accessAudit.setEventTime(parseUtc(value));
        }

        value = source.get("seq_num");
        if (value != null) {
            accessAudit.setSequenceNumber(MiscUtil.toLong(value));
        }

        value = source.get("event_count");
        if (value != null) {
            accessAudit.setEventCount(MiscUtil.toLong(value));
        }

        value = source.get("event_dur_ms");
        if (value != null) {
            accessAudit.setEventDuration(MiscUtil.toLong(value));
        }

        value = source.get("tags");
        if (value != null) {
            accessAudit.setTags(normalizeTags(value));
        }

        return accessAudit;
    }
}
