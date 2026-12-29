/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.ranger.server.tomcat;

import static org.junit.Assert.assertEquals;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.security.alias.CredentialProvider;
import org.apache.hadoop.security.alias.CredentialProviderFactory;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Verifies the pair and the legacy ranger.credential.provider.path + alias fallback of
 * {@link ElasticSearchIndexBootStrapper#resolvePassword}; the resolver contract is pinned in agents-cred.
 */
public class ElasticSearchIndexBootStrapperPasswordResolutionTest {

	private static final String ALIAS = "es.password";

	private static final String STORED = "stored-secret";
	private static final String RAW    = "raw-secret";

	@ClassRule
	public static final TemporaryFolder TEMP_FOLDER = new TemporaryFolder();

	private static String storeUrl;

	@BeforeClass
	public static void setUpClass() throws Exception {
		storeUrl = "localjceks://file/" + TEMP_FOLDER.newFile("ranger-test.jceks").getAbsolutePath();
		createCredentialEntry(storeUrl, ALIAS, STORED);
	}

	@Test
	public void completePairYieldsStoredPassword() {
		assertEquals(STORED, ElasticSearchIndexBootStrapper.resolvePassword(RAW, storeUrl, ALIAS, null, null));
	}

	@Test
	public void legacyProviderPathAndAliasStillResolve() {
		assertEquals(STORED, ElasticSearchIndexBootStrapper.resolvePassword(RAW, null, null, storeUrl, ALIAS));
	}

	@Test
	public void neitherPairNorLegacyProviderYieldsRawPassword() {
		assertEquals(RAW, ElasticSearchIndexBootStrapper.resolvePassword(RAW, null, null, null, null));
		assertEquals(RAW, ElasticSearchIndexBootStrapper.resolvePassword(RAW, "", "", null, null));
	}

	private static void createCredentialEntry(String url, String alias, String value) throws Exception {
		Configuration hadoopConf = new Configuration();
		hadoopConf.set(CredentialProviderFactory.CREDENTIAL_PROVIDER_PATH, url);

		CredentialProvider provider = CredentialProviderFactory.getProviders(hadoopConf).get(0);
		provider.createCredentialEntry(alias, value.toCharArray());
		provider.flush();
	}

}
