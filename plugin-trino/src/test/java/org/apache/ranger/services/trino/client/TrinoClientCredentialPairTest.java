/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.ranger.services.trino.client;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.security.alias.CredentialProvider;
import org.apache.hadoop.security.alias.CredentialProviderFactory;
import org.apache.ranger.plugin.client.BaseClient;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;

import javax.security.auth.Subject;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;

/**
 * Verifies how {@link TrinoClient} picks the password for its JDBC connection from the
 * password.credential.file / password.alias pair of the service configuration. The password
 * is observed through the connection properties the client actually passes to
 * DriverManager.getConnection, against a real JCEKS credential store.
 */
public class TrinoClientCredentialPairTest {

    private static final String SERVICE_NAME             = "trino-credpair";
    private static final String SERVICE_NAME_NO_PAIR     = "trino-credpair-none";
    private static final String SERVICE_NAME_NO_PASSWORD = "trino-credpair-nopassword";
    private static final String RAW_PASSWORD             = "raw-secret";
    private static final String STORED_SECRET            = "stored-secret";
    private static final String ALIAS                    = "trino.password";
    private static final String CREDENTIAL_FILE_PROPERTY = "password.credential.file";
    private static final String ALIAS_PROPERTY           = "password.alias";

    @TempDir
    static Path tempDir;

    private static String storeUrl;

    @BeforeAll
    public static void setUpClass() throws Exception {
        storeUrl = "localjceks://file/" + tempDir.resolve("ranger-trino-credpair.jceks").toAbsolutePath();
        createCredentialEntry(storeUrl, ALIAS, STORED_SECRET);
    }

    @Test
    public void testFullPairUsesStoredPasswordForJdbcConnection() throws Exception {
        Map<String, String> configs = baseConfigs();
        configs.put(CREDENTIAL_FILE_PROPERTY, storeUrl);
        configs.put(ALIAS_PROPERTY, ALIAS);

        assertEquals(STORED_SECRET, singleConnectionPassword(connect(SERVICE_NAME, configs)),
                "the Trino JDBC connection must receive the credential from the store");
    }

    @Test
    public void testNoPairKeepsRawPasswordForJdbcConnection() throws Exception {
        assertEquals(RAW_PASSWORD, singleConnectionPassword(connect(SERVICE_NAME_NO_PAIR, baseConfigs())),
                "without the credential pair the Trino JDBC connection must receive the raw password");
    }

    @Test
    public void testPasswordKeyAbsentKeepsConnectionWithoutPassword() throws Exception {
        Map<String, String> configs = baseConfigs();
        configs.remove("password");

        List<Properties> connectionInfos = connect(SERVICE_NAME_NO_PASSWORD, configs);

        assertEquals(1, connectionInfos.size(), "exactly one JDBC connection must have been opened");
        assertFalse(connectionInfos.get(0).containsKey("password"),
                "without a password key no password must be passed to the Trino JDBC connection");
    }

    @Test
    public void testNoPairWithEmptyPasswordPassesEmptyPasswordForJdbcConnection() throws Exception {
        Map<String, String> configs = baseConfigs();
        configs.put("password", "");

        assertEquals("", singleConnectionPassword(connect(SERVICE_NAME_NO_PAIR, configs)),
                "an empty password must keep being passed to the Trino JDBC connection as is");
    }

    @Test
    public void testStoredPasswordUsedWhenPasswordKeyAbsent() throws Exception {
        Map<String, String> configs = baseConfigs();
        configs.remove("password");
        configs.put(CREDENTIAL_FILE_PROPERTY, storeUrl);
        configs.put(ALIAS_PROPERTY, ALIAS);

        assertEquals(STORED_SECRET, singleConnectionPassword(connect(SERVICE_NAME_NO_PASSWORD, configs)),
                "the stored credential must reach the Trino JDBC connection even when the password key is absent");
    }

    @Test
    public void testStoredPasswordUsedWhenPasswordKeyIsEmpty() throws Exception {
        Map<String, String> configs = baseConfigs();
        configs.put("password", "");
        configs.put(CREDENTIAL_FILE_PROPERTY, storeUrl);
        configs.put(ALIAS_PROPERTY, ALIAS);

        assertEquals(STORED_SECRET, singleConnectionPassword(connect(SERVICE_NAME, configs)),
                "the stored credential must be passed to the Trino JDBC connection when the password key is empty");
    }

    @Test
    public void testIncompletePairWithoutPasswordKeyLogsSingleWarningAndNoPassword() throws Exception {
        Map<String, String> configs = baseConfigs();
        configs.remove("password");
        configs.put(ALIAS_PROPERTY, ALIAS); // incomplete pair: the alias without the credential file

        Logger                resolverLog = (Logger) LoggerFactory.getLogger(BaseClient.class);
        ListAppender<ILoggingEvent> appender    = new ListAppender<>();
        appender.start();
        resolverLog.addAppender(appender);

        List<Properties> connectionInfos;

        try {
            connectionInfos = connect(SERVICE_NAME_NO_PASSWORD, configs);
        } finally {
            resolverLog.detachAppender(appender);
            appender.stop();
        }

        List<String> warnings = appender.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .collect(Collectors.toList());

        assertEquals(1, warnings.size(), "exactly one warning must be logged for the incomplete pair");

        assertEquals(1, connectionInfos.size(), "exactly one JDBC connection must have been opened");
        assertFalse(connectionInfos.get(0).containsKey("password"),
                "with an incomplete pair and no password key no password must be passed to the Trino JDBC connection");
    }

    // opens the connection of a TrinoClient construction and returns the properties of that connection
    private static List<Properties> connect(String serviceName, Map<String, String> configs) {
        List<Properties> connectionInfos = new ArrayList<>();

        try (MockedStatic<DriverManager> dmStatic = Mockito.mockStatic(DriverManager.class)) {
            Connection mockCon = mock(Connection.class);

            dmStatic.when(() -> DriverManager.getConnection(anyString(), any())).thenAnswer(invocation -> {
                synchronized (connectionInfos) {
                    connectionInfos.add((Properties) invocation.getArgument(1));
                }

                return mockCon;
            });

            new NoLoginTrinoClient(serviceName, configs);
        }

        return connectionInfos;
    }

    private Map<String, String> baseConfigs() {
        Map<String, String> configs = new HashMap<>();

        configs.put("username", "trino_user");
        configs.put("password", RAW_PASSWORD);
        configs.put("jdbc.url", "jdbc:trino://localhost:8080");

        return configs;
    }

    private String singleConnectionPassword(List<Properties> connectionInfos) {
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

    private static class NoLoginTrinoClient extends TrinoClient {
        public NoLoginTrinoClient(String serviceName, Map<String, String> connectionProperties) {
            super(serviceName, connectionProperties);
        }

        @Override
        protected Subject getLoginSubject() {
            return new Subject();
        }

        @Override
        protected void login() {
            /* no-op to avoid real Hadoop auth */
        }
    }
}
