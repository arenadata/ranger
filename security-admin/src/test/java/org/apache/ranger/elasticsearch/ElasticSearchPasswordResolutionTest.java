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

package org.apache.ranger.elasticsearch;

import static org.apache.ranger.audit.destination.ElasticSearchAuditDestination.CONFIG_INDEX;
import static org.apache.ranger.audit.destination.ElasticSearchAuditDestination.CONFIG_PASSWORD_ALIAS;
import static org.apache.ranger.audit.destination.ElasticSearchAuditDestination.CONFIG_PASSWORD_CREDENTIAL_FILE;
import static org.apache.ranger.audit.destination.ElasticSearchAuditDestination.CONFIG_PORT;
import static org.apache.ranger.audit.destination.ElasticSearchAuditDestination.CONFIG_PREFIX;
import static org.apache.ranger.audit.destination.ElasticSearchAuditDestination.CONFIG_PROTOCOL;
import static org.apache.ranger.audit.destination.ElasticSearchAuditDestination.CONFIG_PWRD;
import static org.apache.ranger.audit.destination.ElasticSearchAuditDestination.CONFIG_URLS;
import static org.apache.ranger.audit.destination.ElasticSearchAuditDestination.CONFIG_USER;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mockStatic;

import java.util.HashMap;
import java.util.Map;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.security.alias.CredentialProvider;
import org.apache.hadoop.security.alias.CredentialProviderFactory;
import org.apache.ranger.common.PropertiesUtil;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.MockedStatic;

/**
 * Verifies that {@link ElasticSearchMgr#connect()} takes the admin password from the
 * password.credential.file / password.alias pair when present and keeps the raw password
 * property otherwise; the resolver contract is pinned in agents-cred.
 */
public class ElasticSearchPasswordResolutionTest {

    private static final String ALIAS  = "es.admin.password";
    private static final String STORED = "stored-admin-secret";
    private static final String RAW    = "raw-admin-secret";

    @ClassRule
    public static final TemporaryFolder TEMP_FOLDER = new TemporaryFolder();

    @Test
    public void pairResolvesPasswordFromStore() throws Exception {
        String storeUrl = "localjceks://file/" + TEMP_FOLDER.newFile("ranger-es-admin-test.jceks").getAbsolutePath();
        createCredentialEntry(storeUrl, ALIAS, STORED);

        Map<String, String> properties = elasticSearchProperties(RAW);
        properties.put(CONFIG_PREFIX + "." + CONFIG_PASSWORD_CREDENTIAL_FILE, storeUrl);
        properties.put(CONFIG_PREFIX + "." + CONFIG_PASSWORD_ALIAS, ALIAS);

        assertEquals("the password read in connect() must be resolved from the credential store", STORED, connectAndGetPassword(properties));
    }

    @Test
    public void noPairUsesRawPassword() {
        assertEquals("without a credential pair the raw password property must be used",
                RAW, connectAndGetPassword(elasticSearchProperties(RAW)));
    }

    private static String connectAndGetPassword(Map<String, String> properties) {
        try (MockedStatic<PropertiesUtil> propertiesUtil = mockStatic(PropertiesUtil.class)) {
            propertiesUtil.when(() -> PropertiesUtil.getProperty(anyString())).thenAnswer(invocation -> properties.get(invocation.getArgument(0)));
            propertiesUtil.when(() -> PropertiesUtil.getProperty(anyString(), anyString())).thenAnswer(invocation -> properties.getOrDefault(invocation.getArgument(0), invocation.getArgument(1)));

            ElasticSearchMgr elasticSearchMgr = new ElasticSearchMgr();
            try {
                elasticSearchMgr.connect();

                assertNotNull("the client must be initialized with the resolved password", elasticSearchMgr.client);

                return elasticSearchMgr.password;
            } finally {
                closeClient(elasticSearchMgr);
            }
        }
    }

    private static Map<String, String> elasticSearchProperties(String password) {
        Map<String, String> properties = new HashMap<>();

        properties.put(CONFIG_PREFIX + "." + CONFIG_URLS, "localhost");
        properties.put(CONFIG_PREFIX + "." + CONFIG_PROTOCOL, "http");
        properties.put(CONFIG_PREFIX + "." + CONFIG_USER, "esuser");
        properties.put(CONFIG_PREFIX + "." + CONFIG_PWRD, password);
        properties.put(CONFIG_PREFIX + "." + CONFIG_PORT, "1");
        properties.put(CONFIG_PREFIX + "." + CONFIG_INDEX, "ranger_audits");

        return properties;
    }

    private static void closeClient(ElasticSearchMgr elasticSearchMgr) {
        if (elasticSearchMgr.client != null) {
            try {
                elasticSearchMgr.client.close();
            } catch (Exception ignored) {
                //
            }
        }
    }

    private static void createCredentialEntry(String url, String alias, String value) throws Exception {
        Configuration hadoopConf = new Configuration();
        hadoopConf.set(CredentialProviderFactory.CREDENTIAL_PROVIDER_PATH, url);

        CredentialProvider provider = CredentialProviderFactory.getProviders(hadoopConf).get(0);
        provider.createCredentialEntry(alias, value.toCharArray());
        provider.flush();
    }

}
