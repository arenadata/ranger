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

package org.apache.ranger.services.hive.client;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.security.alias.CredentialProvider;
import org.apache.hadoop.security.alias.CredentialProviderFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.DriverManager;
import java.sql.SQLFeatureNotSupportedException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verifies how {@link HiveClient} picks the password for its JDBC connection from the
 * password.credential.file / password.alias pair of the service configuration. The password
 * is observed through the connection properties the client actually passes to DriverManager
 * when it opens the connection, against a real JCEKS credential store.
 */
public class HiveClientCredentialPairTest {

    private static final String SERVICE_NAME             = "hive-credpair";
    private static final String SERVICE_NAME_NO_PAIR     = "hive-credpair-none";
    private static final String USERNAME                 = "hive_user";
    private static final String RAW_PASSWORD             = "raw-secret";
    private static final String STORED_SECRET            = "stored-secret";
    private static final String ALIAS                    = "hive.password";
    private static final String CREDENTIAL_FILE_PROPERTY = "password.credential.file";
    private static final String ALIAS_PROPERTY           = "password.alias";

    @TempDir
    static Path tempDir;

    private static String storeUrl;

    private final List<Properties> connectionInfos = new ArrayList<>();

    private CredentialCaptureDriver driver;

    @BeforeAll
    public static void setUpClass() throws Exception {
        storeUrl = "localjceks://file/" + tempDir.resolve("ranger-hive-credpair.jceks").toAbsolutePath();
        createCredentialEntry(storeUrl, ALIAS, STORED_SECRET);
    }

    @BeforeEach
    public void setUp() throws Exception {
        connectionInfos.clear();

        driver = new CredentialCaptureDriver();

        DriverManager.registerDriver(driver);
    }

    @AfterEach
    public void tearDown() throws Exception {
        DriverManager.deregisterDriver(driver);
    }

    @Test
    public void fullPairUsesStoredPasswordForJdbcConnection() throws Exception {
        Map<String, String> configs = baseConfigs();
        configs.put(CREDENTIAL_FILE_PROPERTY, storeUrl);
        configs.put(ALIAS_PROPERTY, ALIAS);

        try (HiveClient client = new HiveClient(SERVICE_NAME, configs)) {
            // the JDBC connection is opened by the constructor
        }

        assertEquals(STORED_SECRET, singleConnectionPassword(),
                "the Hive JDBC connection must receive the credential from the store");
    }

    @Test
    public void noPairKeepsRawPasswordForJdbcConnection() throws Exception {
        Map<String, String> configs = baseConfigs();

        try (HiveClient client = new HiveClient(SERVICE_NAME_NO_PAIR, configs)) {
            // the JDBC connection is opened by the constructor
        }

        assertEquals(RAW_PASSWORD, singleConnectionPassword(),
                "without the credential pair the Hive JDBC connection must receive the raw password");
    }

    private Map<String, String> baseConfigs() {
        Map<String, String> configs = new HashMap<>();

        configs.put("username", USERNAME);
        configs.put("password", RAW_PASSWORD);
        configs.put("jdbc.url", "jdbc:ranger-test:hive");
        configs.put("authtype", "simple");
        configs.put("hadoop.security.authentication", "simple");

        return configs;
    }

    private String singleConnectionPassword() {
        synchronized (connectionInfos) {
            assertEquals(1, connectionInfos.size(), "exactly one JDBC connection must have been opened");

            return connectionInfos.get(0).getProperty("password");
        }
    }

    private static void createCredentialEntry(String url, String alias, String value) throws Exception {
        Configuration hadoopConf = new Configuration();
        hadoopConf.set(CredentialProviderFactory.CREDENTIAL_PROVIDER_PATH, url);

        CredentialProvider provider = CredentialProviderFactory.getProviders(hadoopConf).get(0);
        provider.createCredentialEntry(alias, value.toCharArray());
        provider.flush();
    }

    private final class CredentialCaptureDriver implements Driver {
        @Override
        public Connection connect(String url, Properties info) {
            if (acceptsURL(url)) {
                synchronized (connectionInfos) {
                    connectionInfos.add(info != null ? (Properties) info.clone() : new Properties());
                }

                return Mockito.mock(Connection.class);
            }

            return null;
        }

        @Override
        public boolean acceptsURL(String url) {
            return url != null && url.startsWith("jdbc:ranger-test:");
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
            return new DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion() {
            return 1;
        }

        @Override
        public int getMinorVersion() {
            return 0;
        }

        @Override
        public boolean jdbcCompliant() {
            return false;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }
    }
}
