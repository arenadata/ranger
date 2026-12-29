/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.  The
 * ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.ranger.audit.destination;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import java.util.Properties;

import org.elasticsearch.client.RestHighLevelClient;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.security.alias.CredentialProvider;
import org.apache.hadoop.security.alias.CredentialProviderFactory;

/**
 * Verifies the wiring of the password.credential.file / password.alias pair of
 * {@link ElasticSearchAuditDestination}; the resolver outcomes themselves are pinned in agents-cred.
 */
public class ElasticSearchPasswordResolutionTest {

    private static final String PROPERTY_PREFIX = ElasticSearchAuditDestination.CONFIG_PREFIX;

    private static final String ALIAS  = "es.password";
    private static final String STORED = "stored-secret";
    private static final String RAW    = "raw-secret";

    @ClassRule
    public static final TemporaryFolder TEMP_FOLDER = new TemporaryFolder();

    @Test
    public void noPairReturnsRaw() {
        assertEquals(RAW, ElasticSearchAuditDestination.resolvePassword(RAW, null, null));
        assertEquals(RAW, ElasticSearchAuditDestination.resolvePassword(RAW, "", ""));
    }

    @Test
    public void storeWinsOverRaw() throws Exception {
        String storeUrl = "localjceks://file/" + TEMP_FOLDER.newFile("ranger-es-test.jceks").getAbsolutePath();
        createCredentialEntry(storeUrl, ALIAS, STORED);

        assertEquals(STORED, ElasticSearchAuditDestination.resolvePassword(RAW, storeUrl, ALIAS));
    }

    @Test
    public void passwordMentioningKeytabStaysBasic() {
        Properties props = new Properties();
        props.setProperty(PROPERTY_PREFIX + "." + ElasticSearchAuditDestination.CONFIG_URLS, "localhost");
        props.setProperty(PROPERTY_PREFIX + "." + ElasticSearchAuditDestination.CONFIG_PORT, "1");
        props.setProperty(PROPERTY_PREFIX + "." + ElasticSearchAuditDestination.CONFIG_USER, "esuser");
        props.setProperty(PROPERTY_PREFIX + "." + ElasticSearchAuditDestination.CONFIG_PWRD, "my-keytab-password");

        ElasticSearchAuditDestination destination = new ElasticSearchAuditDestination();
        try {
            destination.init(props, PROPERTY_PREFIX);

            // No Kerberos login is possible with the keytab file "my-keytab-password" missing: had the
            // Kerberos branch been selected, CredentialsProviderUtil.login() would have failed and left
            // the client uninitialized, so getClient() returns null.
            RestHighLevelClient client = destination.getClient();
            assertNotNull("A password mentioning keytab that names no existing file must select basic auth and initialize the destination", client);
        } finally {
            destination.stop();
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
