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

package org.apache.ranger.plugin.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.security.auth.Subject;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.security.SecureClientLogin;
import org.apache.hadoop.security.alias.CredentialProvider;
import org.apache.hadoop.security.alias.CredentialProviderFactory;
import org.apache.ranger.authorization.hadoop.utils.RangerPasswordResolver;
import org.apache.ranger.plugin.util.PasswordUtils;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Verifies how {@link BaseClient} reads the password.credential.file / password.alias pair of the
 * service configuration for lookup clients and how the resolved value reaches the actual login;
 * the resolver contract itself is pinned in agents-cred.
 */
public class BaseClientCredentialPairTest {

    private static final String USERNAME                 = "unit_user";
    private static final String RAW                      = "raw-secret";
    private static final String STORED                   = "stored-secret";
    private static final String ALIAS                    = "lookup.password";
    private static final String PASSWORD_PREFIX          = "password";
    private static final String CREDENTIAL_FILE_PROPERTY = "password.credential.file";
    private static final String ALIAS_PROPERTY           = "password.alias";
    private static final String UNKNOWN_ALIAS            = "no.such.alias";
    private static final Logger BASE_CLIENT_LOG          = LoggerFactory.getLogger(BaseClient.class);

    @ClassRule
    public static final TemporaryFolder TEMP_FOLDER = new TemporaryFolder();

    private static String storeUrl;

    @Test
    public void fullPairResolvesToStoredSecret() throws Exception {
        assertEquals(STORED, BaseClient.resolveLookupPassword(fullPairConfigs(), RAW));
    }

    @Test
    public void noPairReturnsRawPassword() throws Exception {
        assertEquals(RAW, BaseClient.resolveLookupPassword(baseConfigs(), RAW));
    }

    @Test
    public void nullConfigsReturnRawPassword() {
        assertEquals(RAW, BaseClient.resolveLookupPassword(null, RAW));
    }

    @Test
    public void configsMapIsNotMutated() throws Exception {
        Map<String, String> configs    = fullPairConfigs();
        Map<String, String> beforeCall = new HashMap<>(configs);

        assertEquals(STORED, BaseClient.resolveLookupPassword(configs, RAW));

        assertEquals("resolveLookupPassword must not modify the connection properties map", beforeCall, configs);
        assertFalse("the credential from the store must not be written into the map", configs.containsValue(STORED));
    }

    @Test
    public void loginWithFullPairUsesStoredPasswordWithoutDecryption() throws Exception {
        Map<String, String> configs = fullPairConfigs();
        configs.put("authtype", "kerberos");
        configs.put("hadoop.security.authentication", "kerberos");

        List<String> loginPasswords = new ArrayList<>();

        try (MockedStatic<SecureClientLogin> login = mockStatic(SecureClientLogin.class);
             MockedStatic<PasswordUtils> passwords = mockStatic(PasswordUtils.class, Mockito.CALLS_REAL_METHODS)) {

            captureLoginPassword(login, loginPasswords);

            TestClient client = new TestClient("cred-pair-full", configs);

            assertNotNull("the login must go through loginUserWithPassword and store its subject", client.loginSubject());
            assertEquals("the login must happen exactly once", 1, loginPasswords.size());
            assertEquals("the password passed to the login must be the credential from the store", STORED, loginPasswords.get(0));
            passwords.verifyNoInteractions();
        }
    }

    @Test
    public void loginWithoutPairKeepsDecryptFallbackPath() throws Exception {
        Map<String, String> configs = baseConfigs();
        configs.put("authtype", "kerberos");
        configs.put("hadoop.security.authentication", "kerberos");

        List<String> loginPasswords = new ArrayList<>();

        try (MockedStatic<SecureClientLogin> login = mockStatic(SecureClientLogin.class);
             MockedStatic<PasswordUtils> passwords = mockStatic(PasswordUtils.class, Mockito.CALLS_REAL_METHODS)) {

            captureLoginPassword(login, loginPasswords);

            TestClient client = new TestClient("cred-pair-none", configs);

            assertNotNull(client.loginSubject());
            assertEquals("without the credential pair the raw password must reach the login through the legacy decrypt fallback",
                    RAW, loginPasswords.get(0));
            assertEquals(1, loginPasswords.size());
            passwords.verify(() -> PasswordUtils.decryptPassword(RAW), times(1));
        }
    }

    @Test
    public void loginWithStoreMissStillDecryptsRawPassword() throws Exception {
        Map<String, String> configs = fullPairConfigs();
        configs.put(ALIAS_PROPERTY, UNKNOWN_ALIAS);
        configs.put("authtype", "kerberos");
        configs.put("hadoop.security.authentication", "kerberos");

        List<String> loginPasswords = new ArrayList<>();

        try (MockedStatic<SecureClientLogin> login = mockStatic(SecureClientLogin.class);
             MockedStatic<PasswordUtils> passwords = mockStatic(PasswordUtils.class, Mockito.CALLS_REAL_METHODS)) {

            captureLoginPassword(login, loginPasswords);

            TestClient client = new TestClient("cred-pair-miss", configs);

            assertNotNull(client.loginSubject());
            assertEquals(1, loginPasswords.size());
            assertEquals("on a store miss the raw password must reach the login through the legacy decrypt fallback",
                    RAW, loginPasswords.get(0));
            passwords.verify(() -> PasswordUtils.decryptPassword(RAW), times(1));
        }
    }

    @Test
    public void loginResolvesPairExactlyOnce() throws Exception {
        Map<String, String> configs = fullPairConfigs();
        configs.put("authtype", "kerberos");
        configs.put("hadoop.security.authentication", "kerberos");

        try (MockedStatic<SecureClientLogin> login = mockStatic(SecureClientLogin.class);
             MockedStatic<RangerPasswordResolver> resolver = mockStatic(RangerPasswordResolver.class)) {

            List<String> loginPasswords = new ArrayList<>();
            captureLoginPassword(login, loginPasswords);
            resolver.when(() -> RangerPasswordResolver.resolve(any(), any(), any(), any(), any()))
                    .thenAnswer(invocation -> invocation.getArgument(0));

            TestClient client = new TestClient("cred-pair-once", configs);

            assertNotNull(client.loginSubject());
            // one resolution per login: the KylinClient flow, which resolves once here and once in its own
            // constructor (pinned in plugin-kylin), therefore consults the pair and warns twice on a half pair
            resolver.verify(() -> RangerPasswordResolver.resolve(RAW, storeUrl, ALIAS, PASSWORD_PREFIX, BASE_CLIENT_LOG), times(1));
        }
    }

    private static void captureLoginPassword(MockedStatic<SecureClientLogin> login, List<String> loginPasswords) {
        login.when(() -> SecureClientLogin.loginUserWithPassword(anyString(), anyString())).thenAnswer(invocation -> {
            loginPasswords.add(invocation.getArgument(1));

            return new Subject();
        });
    }

    private static Map<String, String> baseConfigs() throws Exception {
        createPairStore();

        Map<String, String> configs = new HashMap<>();

        configs.put("username", USERNAME);
        configs.put("password", RAW);

        return configs;
    }

    private static Map<String, String> fullPairConfigs() throws Exception {
        Map<String, String> configs = baseConfigs();

        configs.put(CREDENTIAL_FILE_PROPERTY, storeUrl);
        configs.put(ALIAS_PROPERTY, ALIAS);

        return configs;
    }

    private static void createPairStore() throws Exception {
        if (storeUrl != null) {
            return;
        }

        storeUrl = "localjceks://file/" + TEMP_FOLDER.newFile("ranger-baseclient-test.jceks").getAbsolutePath();

        Configuration hadoopConf = new Configuration();
        hadoopConf.set(CredentialProviderFactory.CREDENTIAL_PROVIDER_PATH, storeUrl);

        CredentialProvider provider = CredentialProviderFactory.getProviders(hadoopConf).get(0);
        provider.createCredentialEntry(ALIAS, STORED.toCharArray());
        provider.flush();
    }

    public static class TestClient extends BaseClient {
        TestClient(String svcName, Map<String, String> connectionProperties) {
            super(svcName, connectionProperties, "core-site.xml");
        }

        Subject loginSubject() {
            return getLoginSubject();
        }
    }
}
