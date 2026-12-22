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


package org.apache.ranger.authorization.hadoop.config;

import org.apache.ranger.admin.client.RangerAdminRESTClient;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class TestRangerPluginConfig {
    private static final String AUDIT_KEY = "xasecure.audit.destination.solr";
    private static final String ADMIN_URL_KEY = "ranger.plugin.spark.policy.rest.url";

    @Rule
    public final TemporaryFolder conf = new TemporaryFolder();

    @Test
    public void testMissingAuditDoesNotPreventLoadingSecurityAndSsl() throws IOException {
        writeConfig("ranger-spark-security.xml", ADMIN_URL_KEY, "http://admin:6080");
        writeConfig("ranger-spark-policymgr-ssl.xml", "test.ssl", "loaded");

        RangerPluginConfig config = loadConfig("spark");

        assertNull(config.get(AUDIT_KEY));
        assertEquals("http://admin:6080", config.get(ADMIN_URL_KEY));
        assertEquals("loaded", config.get("test.ssl"));
    }

    @Test
    public void testLegacyAuditNextToSiteFile() throws IOException {
        writeConfig("xasecure-audit.xml", AUDIT_KEY, "true");

        assertEquals("true", loadConfig("hive").get(AUDIT_KEY));
    }

    @Test
    public void testSkipDirectoryAndFindNextLegacyAuditFile() throws IOException {
        conf.newFolder("xasecure-audit.xml");
        conf.newFolder("hbase");
        conf.newFile("hbase/hbase-site.xml");
        writeConfig("hbase/xasecure-audit.xml", AUDIT_KEY, "true");

        assertEquals("true", loadConfig("spark").get(AUDIT_KEY));
    }

    @Test
    public void testServiceAuditTakesPrecedenceOverLegacy() throws IOException {
        writeConfig("ranger-spark-audit.xml", AUDIT_KEY, "false");
        writeConfig("xasecure-audit.xml", AUDIT_KEY, "true");

        assertEquals("false", loadConfig("spark").get(AUDIT_KEY));
    }

    @Test
    public void testMissingAdminUrlNamesPluginProperty() throws IOException {
        RangerPluginConfig config = loadConfig("spark");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                new RangerAdminRESTClient().init("spark_test", "spark", config.getPropertyPrefix(), config));

        assertTrue(error.getMessage(), error.getMessage().contains(ADMIN_URL_KEY));
    }

    private RangerPluginConfig loadConfig(String serviceType) throws IOException {
        File hiveSite = conf.newFile("hive-site.xml");
        File hbaseSite = new File(conf.getRoot(), "hbase/hbase-site.xml");

        // Redirect only resource discovery; Hadoop still loads the XML from disk.
        try (MockedStatic<RangerLegacyConfigBuilder> legacy = Mockito.mockStatic(RangerLegacyConfigBuilder.class, Mockito.CALLS_REAL_METHODS)) {
            legacy.when(() -> RangerLegacyConfigBuilder.getFileLocation("hive-site.xml")).thenReturn(hiveSite.getPath());
            legacy.when(() -> RangerLegacyConfigBuilder.getFileLocation("hbase-site.xml")).thenReturn(hbaseSite.getPath());
            legacy.when(() -> RangerLegacyConfigBuilder.getFileLocation("hdfs-site.xml")).thenReturn(null);

            return new RangerPluginConfig(serviceType, null, null, null, null, null) {
                @Override
                public boolean addResourceIfReadable(String name) {
                    return super.addResourceIfReadable(new File(conf.getRoot(), name).getPath());
                }
            };
        }
    }

    private void writeConfig(String name, String key, String value) throws IOException {
        String xml = "<configuration><property><name>" + key
                + "</name><value>" + value + "</value></property></configuration>";
        Files.write(conf.newFile(name).toPath(), xml.getBytes(StandardCharsets.UTF_8));
    }
}
