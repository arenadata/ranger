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

package org.apache.ranger.resource.mapper.hive.event.fetch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import org.apache.hadoop.hive.metastore.IMetaStoreClient;
import org.apache.hadoop.hive.metastore.api.Database;
import org.apache.hadoop.hive.metastore.api.PrincipalType;
import org.apache.ranger.resource.mapper.event.retry.PolicyBasedRetrySupport;
import org.apache.ranger.resource.mapper.event.retry.RetryPolicyFactory;
import org.apache.ranger.resource.mapper.hive.auth.HiveAuthenticator;
import org.apache.ranger.resource.mapper.model.ResourceDiffStreamRecord;
import org.apache.ranger.resource.mapper.model.ResourceMapping;
import org.apache.ranger.resource.mapper.model.ResourceMappingDiff;
import org.junit.jupiter.api.Test;

public class HiveMetastoreSnapshotFetcherTest {
    /** databases with the same name in two catalogs: each one is read from its catalog, not from the default one */
    @Test
    public void testDatabaseOwnerIsReadFromItsCatalog() throws Exception {
        IMetaStoreClient metaStoreClient = mock(IMetaStoreClient.class);
        when(metaStoreClient.getCatalogs()).thenReturn(Arrays.asList("hive", "spark"));
        when(metaStoreClient.getAllDatabases(anyString())).thenReturn(Collections.singletonList("sales"));
        when(metaStoreClient.getAllTables(anyString(), anyString())).thenReturn(Collections.emptyList());
        when(metaStoreClient.getDatabase("sales")).thenReturn(database("hive", "alice"));
        when(metaStoreClient.getDatabase("hive", "sales")).thenReturn(database("hive", "alice"));
        when(metaStoreClient.getDatabase("spark", "sales")).thenReturn(database("spark", "bob"));

        HiveMetastoreSnapshotFetcher fetcher = HiveMetastoreSnapshotFetcher.builder()
            .metaStoreClient(metaStoreClient)
            .authenticator(HiveAuthenticator.noOpAuthenticator())
            .retrySupport(new PolicyBasedRetrySupport(RetryPolicyFactory.NO_RETRIES_POLICY, Thread::sleep))
            .eventBatchSize(10)
            .build();

        fetcher.pollRecordsBatch(1L);

        Map<String, String> owners = new HashMap<>();
        for (ResourceDiffStreamRecord record : fetcher.getOutputQueue()) {
            if (!record.isLastRecord()) {
                ResourceMapping mapping = ((ResourceMappingDiff) record).getOldEntity();
                owners.put(mapping.getName(), mapping.getOwner());
            }
        }

        Map<String, String> expected = new HashMap<>();
        expected.put("hive.sales", "alice");
        expected.put("spark.sales", "bob");
        assertEquals(expected, owners);
    }

    private static Database database(String catalog, String owner) {
        Database database = new Database("sales", null, "hdfs://nn1:8020/" + catalog + "/sales.db", null);
        database.setCatalogName(catalog);
        database.setOwnerName(owner);
        database.setOwnerType(PrincipalType.USER);
        return database;
    }
}
