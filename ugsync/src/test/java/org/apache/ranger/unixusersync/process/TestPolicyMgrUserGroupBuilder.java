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

package org.apache.ranger.unixusersync.process;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.apache.ranger.ugsyncutil.model.LdapSyncSourceInfo;
import org.apache.ranger.ugsyncutil.model.UgsyncAuditInfo;
import org.apache.ranger.ugsyncutil.util.UgsyncCommonConstants;
import org.apache.ranger.unixusersync.config.UserGroupSyncConfig;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TestPolicyMgrUserGroupBuilder {
    private static final String USERS = "/service/xusers/ugsync/users";
    private static final String GROUPS = "/service/xusers/ugsync/groups/";
    private static final String MEMBERS = PolicyMgrUserGroupBuilder.PM_GET_ALL_GROUP_USER_MAP_LIST_URI;
    private static final String LDAP = "LDAP/AD";
    private static final String LDAP_URL = "ldap://directory.example.org";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Map<String, String> reads = new ConcurrentHashMap<>();
    private final Map<String, JsonNode> writes = new ConcurrentHashMap<>();
    private HttpServer admin;
    private PolicyMgrUserGroupBuilder builder;

    @Before
    public void startAdmin() throws IOException {
        admin = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        admin.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String response;
            if ("GET".equals(exchange.getRequestMethod())) {
                response = reads.getOrDefault(path, "{}");
            } else {
                writes.put(path, JSON.readTree(exchange.getRequestBody()));
                response = path.endsWith("/auditinfo/") ? "{}" : "1";
            }
            byte[] body = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        admin.start();
    }

    @After
    public void stopAdmin() {
        admin.stop(0);
    }

    @Test
    public void fullSyncHidesOnlyMissingEntriesWhenDnUpdatesAreDisabled() throws Throwable {
        // Include already-hidden entries deserialized from Ranger Admin.
        cacheEntries(PolicyMgrUserGroupBuilder.PM_USER_LIST_URI, "vXUsers", "Old", LDAP, "0", "hidden-user");
        cacheEntries(PolicyMgrUserGroupBuilder.PM_GROUP_LIST_URI, "vXGroups", "Old", LDAP, "0", "hidden-group");
        init(false, true);
        Map<String, Map<String, String>> groups = entries("Old", LDAP, "team", "removed-group", "remote-group");
        Map<String, Map<String, String>> users = entries("Old", LDAP, "alice", "removed-user", "remote-user");
        groups.get(dn("remote-group", "Old")).put(UgsyncCommonConstants.LDAP_URL, "ldap://other.example.org");
        users.get(dn("remote-user", "Old")).put(UgsyncCommonConstants.LDAP_URL, "ldap://other.example.org");
        groups.putAll(entries("Old", "Unix", "unix-group"));
        users.putAll(entries("Old", "Unix", "unix-user"));
        builder.addOrUpdateUsersGroups(groups, users, Map.of(), true);
        sync("Moved", LDAP);

        assertEquals(Set.of(USERS + "/visibility", GROUPS + "visibility"), writes.keySet());
        assertEquals(JSON.valueToTree(List.of("removed-user")), writes.get(USERS + "/visibility"));
        assertEquals(JSON.valueToTree(List.of("removed-group")), writes.get(GROUPS + "visibility"));

        sync("Moved", LDAP);
        assertTrue(writes.isEmpty());
    }

    @Test
    public void sameSourceMoveUpdatesEntriesAndReleasesTheirOldDns() throws Throwable {
        init(true, true);
        sync("Old", LDAP);
        sync("Moved", LDAP);
        assertUpdates("Moved", LDAP);

        Map<String, Map<String, String>> groups = entries("Old", LDAP, "team");
        Map<String, Map<String, String>> users = entries("Old", LDAP, "alice");
        groups.get(dn("team", "Old")).put(UgsyncCommonConstants.ORIGINAL_NAME, "other-team");
        users.get(dn("alice", "Old")).put(UgsyncCommonConstants.ORIGINAL_NAME, "bob");
        writes.clear();
        builder.addOrUpdateUsersGroups(groups, users, Map.of(), false);
        assertEquals("other-team", writes.get(GROUPS).at("/vXGroups/0/name").asText());
        assertEquals("bob", writes.get(USERS).at("/vXUsers/0/name").asText());
    }

    @Test
    public void sourceValidationRejectsTakeoverAndPreservesOldMembershipMapping() throws Throwable {
        init(true, true);
        sync("Old", "Unix");
        sync("Moved", LDAP);
        assertTrue(writes.isEmpty());

        builder.addOrUpdateUsersGroups(Map.of(), Map.of(), membership("Old"), false);
        assertMembership();
    }

    @Test
    public void permittedTakeoverKeepsMembershipWorkingAfterAnAttributeOnlyUpdate() throws Throwable {
        init(true, false);
        sync("Old", "Unix");
        sync("Moved", LDAP);
        assertUpdates("Moved", LDAP);
        writes.clear();
        builder.addOrUpdateUsersGroups(Map.of(), Map.of(), membership("Old"), false);
        assertTrue(writes.isEmpty());

        Map<String, Map<String, String>> groups = entries("Moved", LDAP, "team");
        Map<String, Map<String, String>> users = entries("Moved", LDAP, "alice");
        groups.get(dn("team", "Moved")).put("description", "updated");
        users.get(dn("alice", "Moved")).put("description", "updated");
        builder.addOrUpdateUsersGroups(groups, users, membership("Moved"), true);
        assertMembership();
    }

    @Test
    public void firstSyncAfterRestartMovesExistingUserAndReplacesMemberships() throws Throwable {
        cacheEntries(PolicyMgrUserGroupBuilder.PM_USER_LIST_URI, "vXUsers", "SUPPORT", LDAP, "1", "alice");
        cacheEntries(PolicyMgrUserGroupBuilder.PM_GROUP_LIST_URI, "vXGroups", "Groups", LDAP, "1", "support", "hr1", "hr2");
        reads.put(MEMBERS, JSON.writeValueAsString(Map.of("support", List.of("alice"))));
        init(true, true);

        String newDn = dn("alice", "HR");
        builder.addOrUpdateUsersGroups(entries("Groups", LDAP, "support", "hr1", "hr2"), entries("HR", LDAP, "alice"),
                Map.of(dn("support", "Groups"), Set.of(), dn("hr1", "Groups"), Set.of(newDn),
                        dn("hr2", "Groups"), Set.of(newDn)), true);

        JsonNode users = writes.get(USERS).path("vXUsers");
        assertEquals(1, users.size());
        assertEquals("1", users.get(0).path("id").asText());
        assertEquals("alice", users.get(0).path("name").asText());
        assertEquals(newDn, users.get(0).path("otherAttrsMap").path(UgsyncCommonConstants.FULL_NAME).asText());
        assertFalse(writes.containsKey(USERS + "/visibility"));
        assertFalse(writes.containsKey(GROUPS + "visibility"));

        Map<String, JsonNode> additions = new HashMap<>();
        Map<String, JsonNode> removals = new HashMap<>();
        for (JsonNode change : writes.get(MEMBERS)) {
            String group = change.path("groupName").asText();
            if (change.path("addUsers").isArray()) {
                additions.put(group, change.get("addUsers"));
            }
            if (change.path("delUsers").isArray()) {
                removals.put(group, change.get("delUsers"));
            }
        }
        JsonNode alice = JSON.valueToTree(List.of("alice"));
        assertEquals(Map.of("support", alice), removals);
        assertEquals(Map.of("hr1", alice, "hr2", alice), additions);
    }

    @Test
    public void startupSourceMigrationStillWorksWhenDnUpdatesAreDisabled() throws Throwable {
        cacheEntries(PolicyMgrUserGroupBuilder.PM_USER_LIST_URI, "vXUsers", "Old", "Unix", "1", "alice");
        cacheEntries(PolicyMgrUserGroupBuilder.PM_GROUP_LIST_URI, "vXGroups", "Old", "Unix", "1", "team");
        init(false, false);
        sync("Moved", LDAP);
        assertUpdates("Moved", LDAP);

        UgsyncAuditInfo audit = new UgsyncAuditInfo();
        audit.setSyncSource(LDAP);
        audit.setLdapSyncSourceInfo(new LdapSyncSourceInfo());
        builder.postUserGroupAuditInfo(audit);
        assertEquals(Long.valueOf(1), audit.getNoOfModifiedUsers());
        assertEquals(Long.valueOf(1), audit.getNoOfModifiedGroups());

        sync("Moved", "Unix");
        assertTrue(writes.isEmpty());
    }

    private void init(boolean allowDnChange, boolean validateSource) throws Throwable {
        // Use a fresh configuration so these tests do not mutate the shared UserSync singleton.
        Constructor<UserGroupSyncConfig> constructor = UserGroupSyncConfig.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        UserGroupSyncConfig settings = constructor.newInstance();
        settings.setProperty(UserGroupSyncConfig.UGSYNC_PM_URL_PROP, "http://127.0.0.1:" + admin.getAddress().getPort());
        settings.setProperty(UserGroupSyncConfig.UGSYNC_MAX_RECORDS_PER_API_CALL_PROP, "10");
        settings.setProperty("ranger.usersync.cookie.enabled", "false");
        settings.setProperty("ranger.usersync.ldap.url", LDAP_URL);
        settings.setProperty(UserGroupSyncConfig.UGSYNC_DN_VALIDATION_ENABLED, String.valueOf(allowDnChange));
        settings.setProperty(UserGroupSyncConfig.UGSYNC_SYNC_SOURCE_VALIDATION_ENABLED, String.valueOf(validateSource));
        builder = new PolicyMgrUserGroupBuilder() {
            @Override
            public void init() throws Throwable {
                config = settings;
                super.init();
            }
        };
        builder.init();
    }

    private void cacheEntries(String path, String listKey, String ou, String source, String visibility,
                              String... names) throws IOException {
        List<Map<String, String>> rows = new ArrayList<>();
        for (String name : names) {
            Map<String, String> attrs = entries(ou, source, name).get(dn(name, ou));
            rows.add(Map.of("id", String.valueOf(rows.size() + 1), "name", name, "syncSource", source,
                    "isVisible", visibility, "otherAttributes", JSON.writeValueAsString(attrs)));
        }
        reads.put(path, JSON.writeValueAsString(Map.of("totalCount", rows.size(), listKey, rows)));
    }

    private void sync(String ou, String source) throws Throwable {
        writes.clear();
        builder.addOrUpdateUsersGroups(entries(ou, source, "team"), entries(ou, source, "alice"), Map.of(), true);
    }

    private static Map<String, Map<String, String>> entries(String ou, String source, String... names) {
        Map<String, Map<String, String>> entries = new HashMap<>();
        for (String name : names) {
            String dn = dn(name, ou);
            Map<String, String> attrs = new HashMap<>();
            attrs.put(UgsyncCommonConstants.ORIGINAL_NAME, " " + name + " ");
            attrs.put(UgsyncCommonConstants.FULL_NAME, dn);
            attrs.put(UgsyncCommonConstants.SYNC_SOURCE, source);
            attrs.put(UgsyncCommonConstants.LDAP_URL, LDAP_URL);
            entries.put(dn, attrs);
        }
        return entries;
    }

    private static String dn(String name, String ou) {
        return "cn=" + name + ",ou=" + ou + ",dc=example,dc=org";
    }

    private static Map<String, Set<String>> membership(String ou) {
        return Map.of(dn("team", ou), Set.of(dn("alice", ou)));
    }

    private void assertUpdates(String ou, String source) {
        JsonNode user = writes.get(USERS).at("/vXUsers/0");
        JsonNode group = writes.get(GROUPS).at("/vXGroups/0");
        assertEquals(dn("alice", ou), user.path("otherAttrsMap").path(UgsyncCommonConstants.FULL_NAME).asText());
        assertEquals(dn("team", ou), group.path("otherAttrsMap").path(UgsyncCommonConstants.FULL_NAME).asText());
        assertEquals(source, user.path("syncSource").asText());
        assertEquals(source, group.path("syncSource").asText());
        assertFalse(writes.containsKey(USERS + "/visibility"));
        assertFalse(writes.containsKey(GROUPS + "visibility"));
    }

    private void assertMembership() {
        JsonNode change = writes.get(MEMBERS).get(0);
        assertEquals("team", change.path("groupName").asText());
        assertEquals(JSON.valueToTree(List.of("alice")), change.path("addUsers"));
    }
}
