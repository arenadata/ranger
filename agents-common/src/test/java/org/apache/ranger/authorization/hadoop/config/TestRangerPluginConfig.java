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
import java.net.URL;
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
    public void testNoLegacyLookupsForMissingPluginFiles() throws IOException {
        writeConfig("xasecure-audit.xml", AUDIT_KEY, "true");
        writeConfig("xasecure-hive-security.xml", "ranger.plugin.hive.service.name", "old");

        try (MockedStatic<RangerLegacyConfigBuilder> legacy = Mockito.mockStatic(RangerLegacyConfigBuilder.class, Mockito.CALLS_REAL_METHODS)) {
            RangerPluginConfig config = loadConfig("hive");

            assertNull(config.get(AUDIT_KEY));
            assertNull(config.getServiceName());
            legacy.verify(() -> RangerLegacyConfigBuilder.getSecurityConfig("hive"), Mockito.never());
            legacy.verify(() -> RangerLegacyConfigBuilder.getAuditConfig("hive"), Mockito.never());
        }
    }

    @Test
    public void testUnreadableFilesDoNotBreakSslLoading() throws IOException {
        conf.newFolder("ranger-hdfs-audit.xml");
        conf.newFolder("ranger-hdfs-security.xml");
        writeConfig("ranger-hdfs-policymgr-ssl.xml", "test.ssl", "loaded");

        RangerPluginConfig config = loadConfig("hdfs");

        assertNull(config.get(AUDIT_KEY));
        assertNull(config.getServiceName());
        assertEquals("loaded", config.get("test.ssl"));
    }

    @Test
    public void testSslPathFromSecurityConfigStillWorks() throws IOException {
        writeConfig("custom-ssl.xml", "test.ssl", "custom");
        writeConfig("ranger-hbase-security.xml", "ranger.plugin.hbase.policy.rest.ssl.config.file",
                new File(conf.getRoot(), "custom-ssl.xml").getPath());

        assertEquals("custom", loadConfig("hbase").get("test.ssl"));
    }

    @Test
    public void testServiceAuditTakesPrecedenceOverLegacy() throws IOException {
        writeConfig("ranger-spark-audit.xml", AUDIT_KEY, "false");
        writeConfig("xasecure-audit.xml", AUDIT_KEY, "true");

        assertEquals("false", loadConfig("spark").get(AUDIT_KEY));
    }

    @Test
    public void testMalformedSecurityXmlIsNotTreatedAsMissingUrl() throws IOException {
        String xml = "<configuration><property><name>" + ADMIN_URL_KEY
                + "</name><value>http://admin:6080</value></property><property>";
        Files.write(conf.newFile("ranger-spark-security.xml").toPath(), xml.getBytes(StandardCharsets.UTF_8));

        for (boolean includeSsl : new boolean[] {false, true}) {
            if (includeSsl) {
                writeConfig("ranger-spark-policymgr-ssl.xml", "test.ssl", "loaded");
            }
            RuntimeException error = assertThrows(RuntimeException.class, () -> loadConfig("spark"));
            Throwable cause = error;
            while (cause.getCause() != null) {
                cause = cause.getCause();
            }
            assertTrue(error.toString(), cause instanceof javax.xml.stream.XMLStreamException);
        }
    }

    @Test
    public void testMissingServiceNameNamesPluginProperty() throws IOException {
        writeConfig("ranger-spark-security.xml", ADMIN_URL_KEY, "http://admin:6080");
        RangerPluginConfig config = loadConfig("spark");
        for (String name : new String[] {null, "", "   "}) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                    new RangerAdminRESTClient().init(name, "spark", config.getPropertyPrefix(), config));
            assertTrue(error.getMessage(), error.getMessage().contains("ranger.plugin.spark.service.name"));
        }
    }

    @Test
    public void testMissingAdminUrlNamesPluginProperty() throws IOException {
        RangerPluginConfig config = loadConfig("spark");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                new RangerAdminRESTClient().init("spark_test", "spark", config.getPropertyPrefix(), config));

        assertTrue(error.getMessage(), error.getMessage().contains(ADMIN_URL_KEY));
    }

    private RangerPluginConfig loadConfig(String serviceType) {
        return new RangerPluginConfig(serviceType, null, null, null, null, null) {
            @Override
            URL getFileLocation(String name) {
                return super.getFileLocation(new File(conf.getRoot(), name).getPath());
            }
        };
    }

    private void writeConfig(String name, String key, String value) throws IOException {
        String xml = "<configuration><property><name>" + key
                + "</name><value>" + value + "</value></property></configuration>";
        Files.write(conf.newFile(name).toPath(), xml.getBytes(StandardCharsets.UTF_8));
    }
}
