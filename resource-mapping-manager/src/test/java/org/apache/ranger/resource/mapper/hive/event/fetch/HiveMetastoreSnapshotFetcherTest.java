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

import static org.apache.ranger.resource.mapper.hive.event.MetastoreEntityDiffFactory.HDFS_SERVICE;
import static org.apache.ranger.resource.mapper.hive.event.MetastoreEntityDiffFactory.OZONE_SERVICE;
import static org.apache.ranger.resource.mapper.hive.event.ResourceMappingDiffFactory.diffBuilder;
import static org.apache.ranger.resource.mapper.hive.model.HiveEntityDiffType.CREATE;
import static org.apache.ranger.resource.mapper.hive.model.HiveEntityType.DATABASE;
import static org.apache.ranger.resource.mapper.hive.model.HiveEntityType.TABLE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.apache.hadoop.hive.metastore.IMetaStoreClient;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.apache.hadoop.hive.metastore.TableType;
import org.apache.hadoop.hive.metastore.api.Database;
import org.apache.hadoop.hive.metastore.api.MetaException;
import org.apache.hadoop.hive.metastore.api.PrincipalType;
import org.apache.hadoop.hive.metastore.api.StorageDescriptor;
import org.apache.hadoop.hive.metastore.api.Table;
import org.apache.ranger.resource.mapper.event.retry.PolicyBasedRetrySupport;
import org.apache.ranger.resource.mapper.event.retry.RetryPolicyFactory;
import org.apache.ranger.resource.mapper.event.retry.RetryStrategy;
import org.apache.ranger.resource.mapper.hive.auth.HiveAuthenticator;
import org.apache.ranger.resource.mapper.hive.model.HiveEntityType;
import org.apache.ranger.resource.mapper.model.ResourceDiffStreamRecord;
import org.apache.ranger.resource.mapper.model.ResourceMapping;
import org.apache.ranger.resource.mapper.model.ResourceMappingDiff;
import org.apache.thrift.TException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class HiveMetastoreSnapshotFetcherTest {
    private static final String CATALOG = "hive";

    private IMetaStoreClient metaStoreClient;

    private HiveMetastoreSnapshotFetcher snapshotFetcher;

    private ListAppender<ILoggingEvent> logAppender;

    @BeforeEach
    public void setUp() {
        metaStoreClient = mock(IMetaStoreClient.class);

        snapshotFetcher = HiveMetastoreSnapshotFetcher.builder()
            .metaStoreClient(metaStoreClient)
            // we don't use executor in tests
            .executor(mock(ExecutorService.class))
            .eventBatchSize(1000)
            .authenticator(HiveAuthenticator.noOpAuthenticator())
            .retrySupport(new PolicyBasedRetrySupport(
                RetryPolicyFactory.NO_RETRIES_POLICY, Thread::sleep))
            .build();

        logAppender = new ListAppender<>();
        logAppender.start();
        ((Logger) LoggerFactory.getLogger(HiveMetastoreSnapshotFetcher.class)).addAppender(logAppender);
    }

    @AfterEach
    public void cleanUp() {
        ((Logger) LoggerFactory.getLogger(HiveMetastoreSnapshotFetcher.class)).detachAppender(logAppender);
    }

    @Test
    public void testSnapshotKeepsEntitiesWithSupportedLocations() throws Exception {
        stubMetastore(
            Collections.singletonMap("db", "hdfs://nn/warehouse/db"),
            "hdfs://nn/warehouse/db/t1", "ofs://om/vol/b/t2", "hdfs://nn/warehouse/db/t3");

        List<ResourceDiffStreamRecord> expectedRecords = Arrays.asList(
            createDiff("hive.db", DATABASE, "hdfs://nn/warehouse/db", HDFS_SERVICE),
            createDiff("hive.db.t1", TABLE, "hdfs://nn/warehouse/db/t1", HDFS_SERVICE),
            createDiff("hive.db.t2", TABLE, "ofs://om/vol/b/t2", OZONE_SERVICE),
            createDiff("hive.db.t3", TABLE, "hdfs://nn/warehouse/db/t3", HDFS_SERVICE),
            ResourceDiffStreamRecord.endOfStreamRecord());

        assertEquals(expectedRecords, fetchSnapshot());
    }

    @Test
    public void testSnapshotSkipsEntityWithUnsupportedScheme() throws Exception {
        stubMetastore(
            Collections.singletonMap("db", "s3a://bucket/warehouse/db"),
            "s3a://bucket/warehouse/db/t1", "hdfs://nn/warehouse/db/t2");

        List<ResourceDiffStreamRecord> expectedRecords = Arrays.asList(
            createDiff("hive.db.t2", TABLE, "hdfs://nn/warehouse/db/t2", HDFS_SERVICE),
            ResourceDiffStreamRecord.endOfStreamRecord());

        assertEquals(expectedRecords, fetchSnapshot());
    }

    @Test
    public void testSnapshotSkipsEntityWithMalformedLocation() throws Exception {
        stubMetastore(
            Collections.singletonMap("db", "hdfs://nn/warehouse/db"),
            "hdfs://nn/a b/t1", "hdfs://nn/warehouse/db/t2");

        List<ResourceDiffStreamRecord> fetchedRecords = fetchSnapshot();

        List<ResourceDiffStreamRecord> expectedRecords = Arrays.asList(
            createDiff("hive.db", DATABASE, "hdfs://nn/warehouse/db", HDFS_SERVICE),
            createDiff("hive.db.t2", TABLE, "hdfs://nn/warehouse/db/t2", HDFS_SERVICE),
            ResourceDiffStreamRecord.endOfStreamRecord());

        assertEquals(expectedRecords, fetchedRecords);
    }

    @Test
    public void testSnapshotConsistsOfEndOfStreamWhenAllEntitiesAreSkipped() throws Exception {
        stubMetastore(
            Collections.singletonMap("db", "s3a://bucket/warehouse/db"),
            "s3a://bucket/warehouse/db/t1", "s3a://bucket/warehouse/db/t2");

        List<ResourceDiffStreamRecord> fetchedRecords = fetchSnapshot();

        assertEquals(1, fetchedRecords.size());
        assertTrue(fetchedRecords.get(0).isLastRecord());
    }

    @Test
    public void testSnapshotLogsSkippedEntityCountPerScheme() throws Exception {
        stubMetastore(
            Collections.singletonMap("db", "hdfs://nn/warehouse/db"),
            "hdfs://nn/a b/t1", "s3a://bucket/warehouse/db/t2", "hdfs://nn/warehouse/db/t3", "s3a://bucket/warehouse/db/t4");

        fetchSnapshot();

        List<String> infoMessages = logAppender.list.stream()
            .filter(event -> event.getLevel().isGreaterOrEqual(Level.INFO))
            .map(ILoggingEvent::getFormattedMessage)
            .collect(Collectors.toList());

        assertTrue(infoMessages.stream().anyMatch(message ->
            message.contains("Hive metastore snapshot finished") && message.contains("s3a=2") && message.contains("malformed=1")),
            infoMessages.toString());
    }

    @Test
    public void testSnapshotStillFailsOnMetastoreError() throws Exception {
        stubMetastore(
            Collections.singletonMap("db", "hdfs://nn/warehouse/db"),
            "hdfs://nn/warehouse/db/t1");
        when(metaStoreClient.getTableObjectsByName(CATALOG, "db", Collections.singletonList("t1")))
            .thenThrow(new MetaException("metastore is unavailable"));

        snapshotFetcher = HiveMetastoreSnapshotFetcher.builder()
            .metaStoreClient(metaStoreClient)
            .executor(mock(ExecutorService.class))
            .eventBatchSize(1000)
            .authenticator(HiveAuthenticator.noOpAuthenticator())
            .retrySupport(new PolicyBasedRetrySupport(
                new RetryPolicyFactory().provide(RetryStrategy.FIXED_SLEEP, 2, 0L), retryIntervalMs -> {}))
            .build();

        snapshotFetcher.pollRecordsBatch(HiveMetastoreSnapshotFetcher.SNAPSHOT_EVENT_ID);

        verify(metaStoreClient, times(3)).getTableObjectsByName(CATALOG, "db", Collections.singletonList("t1"));
    }

    /** databases with the same name in two catalogs: each one is read from its catalog, not from the default one */
    @Test
    public void testDatabaseOwnerIsReadFromItsCatalog() throws Exception {
        when(metaStoreClient.getCatalogs()).thenReturn(Arrays.asList("hive", "spark"));
        when(metaStoreClient.getAllDatabases(anyString())).thenReturn(Collections.singletonList("sales"));
        when(metaStoreClient.getAllTables(anyString(), anyString())).thenReturn(Collections.emptyList());
        when(metaStoreClient.getDatabase("hive", "sales")).thenReturn(ownedDatabase("hive", "alice"));
        when(metaStoreClient.getDatabase("spark", "sales")).thenReturn(ownedDatabase("spark", "bob"));

        Map<String, String> owners = new HashMap<>();
        for (ResourceDiffStreamRecord record : fetchSnapshot()) {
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

    private static Database ownedDatabase(String catalog, String owner) {
        Database database = new Database("sales", null, "hdfs://nn1:8020/" + catalog + "/sales.db", null);
        database.setCatalogName(catalog);
        database.setOwnerName(owner);
        database.setOwnerType(PrincipalType.USER);
        return database;
    }

    @Test
    public void testSnapshotCountsSkippedEntitiesOfTheLastAttemptOnly() throws Exception {
        stubMetastore(
            Collections.singletonMap("db", "s3a://bucket/warehouse/db"),
            "s3a://bucket/warehouse/db/t1");
        when(metaStoreClient.getTableObjectsByName(CATALOG, "db", Collections.singletonList("t1")))
            .thenThrow(new MetaException("metastore is unavailable"))
            .thenReturn(Collections.emptyList());

        snapshotFetcher = HiveMetastoreSnapshotFetcher.builder()
            .metaStoreClient(metaStoreClient)
            .executor(mock(ExecutorService.class))
            .eventBatchSize(1000)
            .authenticator(HiveAuthenticator.noOpAuthenticator())
            .retrySupport(new PolicyBasedRetrySupport(
                new RetryPolicyFactory().provide(RetryStrategy.FIXED_SLEEP, 1, 0L), retryIntervalMs -> {}))
            .build();

        fetchSnapshot();

        List<String> infoMessages = logAppender.list.stream()
            .filter(event -> event.getLevel().isGreaterOrEqual(Level.INFO))
            .map(ILoggingEvent::getFormattedMessage)
            .collect(Collectors.toList());

        assertTrue(infoMessages.stream().anyMatch(message -> message.endsWith("{s3a=1}")), infoMessages.toString());
    }

    @Test
    public void testSkipWarningDoesNotLogLocationOrException() throws Exception {
        stubMetastore(
            Collections.singletonMap("db", "hdfs://nn/warehouse/db"),
            "s3a://user:EXAMPLE_ONLY@bucket/warehouse/db/t1", "hdfs://nn/a b/t2?token=EXAMPLE_ONLY");

        fetchSnapshot();

        List<ILoggingEvent> warnings = logAppender.list.stream()
            .filter(event -> event.getLevel() == Level.WARN)
            .collect(Collectors.toList());

        List<String> messages = warnings.stream().map(ILoggingEvent::getFormattedMessage).collect(Collectors.toList());

        assertTrue(messages.stream().anyMatch(message ->
            message.contains("scheme 's3a'") && message.contains("entity 'hive.db.t1'")), messages.toString());
        assertTrue(messages.stream().anyMatch(message ->
            message.contains("scheme 'malformed'") && message.contains("entity 'hive.db.t2'")), messages.toString());
        assertTrue(messages.stream().noneMatch(message -> message.contains("EXAMPLE_ONLY")), messages.toString());
        assertTrue(warnings.stream().allMatch(event -> event.getThrowableProxy() == null), messages.toString());
    }

    private void stubMetastore(Map<String, String> dbNameToLocation, String... tableLocations) throws Exception {
        when(metaStoreClient.getCatalogs()).thenReturn(Collections.singletonList(CATALOG));
        when(metaStoreClient.getAllDatabases(CATALOG))
            .thenReturn(new ArrayList<>(dbNameToLocation.keySet()));
        when(metaStoreClient.getAllTables(CATALOG, "db"))
            .thenReturn(IntStream.rangeClosed(1, tableLocations.length)
                .mapToObj(i -> "t" + i)
                .collect(Collectors.toList()));

        dbNameToLocation.forEach((dbName, location) -> {
            Database database = new Database();
            database.setName(dbName);
            database.setLocationUri(location);

            try {
                when(metaStoreClient.getDatabase(CATALOG, dbName)).thenReturn(database);
            } catch (TException e) {
                throw new IllegalStateException(e);
            }
        });

        List<Table> tables = new ArrayList<>();
        for (int i = 0; i < tableLocations.length; i++) {
            Table table = new Table();
            table.setDbName("db");
            table.setTableName("t" + (i + 1));
            table.setTableType(TableType.EXTERNAL_TABLE.name());
            StorageDescriptor sd = new StorageDescriptor();
            sd.setLocation(tableLocations[i]);
            table.setSd(sd);
            tables.add(table);
        }

        when(metaStoreClient.getTableObjectsByName(CATALOG, "db", tables.stream()
                .map(Table::getTableName).collect(Collectors.toList())))
            .thenReturn(tables);
    }

    private List<ResourceDiffStreamRecord> fetchSnapshot() {
        snapshotFetcher.pollRecordsBatch(HiveMetastoreSnapshotFetcher.SNAPSHOT_EVENT_ID);

        List<ResourceDiffStreamRecord> records = new ArrayList<>();
        snapshotFetcher.getOutputQueue().drainTo(records);
        return records;
    }

    private static ResourceDiffStreamRecord createDiff(
        String name, HiveEntityType type, String location, String targetService) {
        return diffBuilder(HiveMetastoreSnapshotFetcher.SNAPSHOT_EVENT_ID, type, CREATE)
            .targetService(targetService)
            .oldEntity(new ResourceMapping(name, location))
            .build();
    }
}
