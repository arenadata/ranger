/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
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
package org.apache.ranger.audit.queue;

import org.apache.hadoop.security.UserGroupInformation;
import org.apache.ranger.audit.model.AuditEventBase;
import org.apache.ranger.audit.model.AuditIndexRecord;
import org.apache.ranger.audit.model.AuthzAuditEvent;
import org.apache.ranger.audit.provider.DummyAuditProvider;
import org.apache.ranger.audit.provider.MiscUtil;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.PrivilegedExceptionAction;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class AuditFileSpoolTest {
    @Test
    public void testSolrBatchFileSpoolSubdirModeIsApplied() throws Exception {
        Path baseDir = Files.createTempDirectory("audit-solr-spool");

        try {
            Files.setPosixFilePermissions(baseDir, PosixFilePermissions.fromString("rwxr-xr-x"));

            String     propPrefix = "xasecure.audit.destination.solr.batch";
            Properties props      = new Properties();

            props.setProperty(propPrefix + "." + AuditFileSpool.PROP_FILE_SPOOL_LOCAL_DIR, baseDir.toString());
            props.setProperty(propPrefix + "." + AuditFileSpool.PROP_FILE_SPOOL_SUBDIR_MODE, "peruser");

            DummyAuditProvider consumer = new DummyAuditProvider();
            AuditFileSpool     spool    = new AuditFileSpool(new AuditBatchQueue(consumer), consumer);

            assertTrue(spool.init(props, propPrefix));
            assertEquals(baseDir, spool.logFolder.toPath().getParent());
            assertTrue(Files.isDirectory(spool.logFolder.toPath()));
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(spool.logFolder.toPath()));
        } finally {
            deleteRecursively(baseDir);
        }
    }

    @Test
    public void testSolrBatchFileSpoolPerGroupUsesLocalPosixGroup() throws Exception {
        Path   baseDir    = Files.createTempDirectory("audit-solr-spool");
        String posixGroup = Files.readAttributes(baseDir, PosixFileAttributes.class).group().getName();

        try {
            Files.setPosixFilePermissions(baseDir, PosixFilePermissions.fromString("rwxr-xr-x"));

            UserGroupInformation user = UserGroupInformation.createUserForTesting("spark_user2", new String[] {"spark_user2", posixGroup});
            user.doAs((PrivilegedExceptionAction<Void>) () -> {
                AuditFileSpool spool = initSpool(baseDir, "pergroup");

                assertEquals(baseDir.resolve(posixGroup), spool.logFolder.toPath());
                assertTrue(Files.isDirectory(spool.logFolder.toPath()));
                assertEquals(PosixFilePermissions.fromString("rwxrwx---"), Files.getPosixFilePermissions(spool.logFolder.toPath()));
                assertEquals(posixGroup, Files.readAttributes(spool.logFolder.toPath(), PosixFileAttributes.class).group().getName());
                return null;
            });
        } finally {
            deleteRecursively(baseDir);
        }
    }

    @Test
    public void testLegacySolrBatchSubdirModeIsIgnored() throws Exception {
        Path baseDir = Files.createTempDirectory("audit-solr-spool");

        try {
            Files.setPosixFilePermissions(baseDir, PosixFilePermissions.fromString("rwxr-xr-x"));

            String     propPrefix = "xasecure.audit.destination.solr.batch";
            Properties props      = new Properties();

            props.setProperty(propPrefix + "." + AuditFileSpool.PROP_FILE_SPOOL_LOCAL_DIR, baseDir.toString());
            props.setProperty(propPrefix + ".subdir.mode", "peruser");

            DummyAuditProvider consumer = new DummyAuditProvider();
            AuditFileSpool     spool    = new AuditFileSpool(new AuditBatchQueue(consumer), consumer);

            assertTrue(spool.init(props, propPrefix));
            assertEquals(baseDir, spool.logFolder.toPath());
            assertFalse(Files.isDirectory(baseDir.resolve(System.getProperty("user.name"))));
        } finally {
            deleteRecursively(baseDir);
        }
    }

    @Test
    public void testPerUserSpoolDirectoryIsNamedByUgiAndOwnedByProcessUser() throws Exception {
        Path baseDir = Files.createTempDirectory("audit-solr-spool");

        try {
            Files.setPosixFilePermissions(baseDir, PosixFilePermissions.fromString("rwxr-xr-x"));

            UserGroupInformation user = UserGroupInformation.createRemoteUser("spark_user_test");
            user.doAs((PrivilegedExceptionAction<Void>) () -> {
                AuditFileSpool spool = initSpool(baseDir, "peruser");
                Path           spoolDir = spool.logFolder.toPath();

                assertEquals("spark_user_test", spoolDir.getFileName().toString());
                assertEquals(baseDir, spoolDir.getParent());
                assertEquals(System.getProperty("user.name"), Files.getOwner(spoolDir).getName());
                assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(spoolDir));
                return null;
            });
        } finally {
            deleteRecursively(baseDir);
        }
    }

    @Test
    public void testReopenSharedSpoolWithoutChangingArchiveOrIndex() throws Exception {
        for (String mode : new String[] {"disabled", "pergroup"}) {
            Path base = Files.createTempDirectory("shared-audit-spool");
            try {
                Files.setPosixFilePermissions(base, PosixFilePermissions.fromString("rwxr-xr-x"));
                AuditFileSpool first = initSpool(base, mode);
                first.stop();

                Path archive = first.archiveFolder.toPath();
                Path index = first.indexFile.toPath();
                Path done = first.indexDoneFile.toPath();
                Object archiveTime = Files.getAttribute(archive, "unix:ctime");
                Object indexTime = Files.getAttribute(index, "unix:ctime");
                Object doneTime = Files.getAttribute(done, "unix:ctime");

                AuditFileSpool second = initSpool(base, mode);
                try {
                    assertEquals(archiveTime, Files.getAttribute(archive, "unix:ctime"));
                    assertEquals(indexTime, Files.getAttribute(index, "unix:ctime"));
                    assertEquals(doneTime, Files.getAttribute(done, "unix:ctime"));
                    second.stashLogsString("audit-event");
                    second.flush();
                    assertTrue(second.indexFile.length() > 0);
                } finally {
                    second.stop();
                }
            } finally {
                deleteRecursively(base);
            }
        }
    }

    @Test
    public void testTruncatedSurrogateDoesNotCorruptSpoolBatch() throws Exception {
        Path base = Files.createTempDirectory("audit-spool-encoding");
        try {
            Files.setPosixFilePermissions(base, PosixFilePermissions.fromString("rwxr-xr-x"));
            AuditFileSpool spool = initSpool(base, "disabled");
            String emoji = "\uD83D\uDE00";
            // The first event rolls into its own file. Keep the truncated field between valid events.
            List<AuditEventBase> batch = new ArrayList<>();
            for (String request : Arrays.asList("seed", "first", "cut" + emoji.substring(0, 1), "last", "after1", "after2" + emoji)) {
                AuthzAuditEvent event = new AuthzAuditEvent();
                event.setRequestData(request);
                batch.add(event);
            }
            try {
                spool.stashLogs(batch);
            } finally {
                spool.stop();
            }

            spool.loadIndexFile();
            List<String> requests = new ArrayList<>();
            for (AuditIndexRecord record : spool.indexRecords) {
                for (String line : Files.readAllLines(Paths.get(record.getFilePath()), Charset.defaultCharset())) {
                    AuthzAuditEvent event = MiscUtil.fromJson(line, AuthzAuditEvent.class);
                    assertNotNull("Invalid JSON at event " + (requests.size() + 1), event);
                    requests.add(event.getRequestData());
                }
            }
            assertEquals(Arrays.asList("seed", "first", "cut?", "last", "after1", "after2" + emoji), requests);
        } finally {
            deleteRecursively(base);
        }
    }

    @Test
    public void testIndexWriterDoesNotRecreateOrFollowReplacedIndex() throws Exception {
        Path base = Files.createTempDirectory("shared-audit-spool");
        try {
            Files.setPosixFilePermissions(base, PosixFilePermissions.fromString("rwxr-xr-x"));
            AuditFileSpool spool = initSpool(base, "disabled");
            try {
                Path index = spool.indexFile.toPath();
                Files.delete(index);
                try {
                    spool.saveIndexFile();
                    fail("Missing index must not be silently recreated");
                } catch (java.nio.file.NoSuchFileException expected) {
                    assertFalse(Files.exists(index));
                }

                Path target = Files.write(base.resolve("other"), new byte[] {1});
                Files.createSymbolicLink(index, target);
                try {
                    spool.saveIndexFile();
                    fail("Index must not follow a symbolic link");
                } catch (IOException expected) {
                    assertEquals(1, Files.size(target));
                }
            } finally {
                spool.stop();
            }
        } finally {
            deleteRecursively(base);
        }
    }

    private static AuditFileSpool initSpool(Path baseDir, String subdirMode) {
        String     propPrefix = "xasecure.audit.destination.solr.batch";
        Properties props      = new Properties();

        props.setProperty(propPrefix + "." + AuditFileSpool.PROP_FILE_SPOOL_LOCAL_DIR, baseDir.toString());
        props.setProperty(propPrefix + "." + AuditFileSpool.PROP_FILE_SPOOL_SUBDIR_MODE, subdirMode);

        DummyAuditProvider consumer = new DummyAuditProvider();
        AuditFileSpool     spool    = new AuditFileSpool(new AuditBatchQueue(consumer), consumer);

        assertTrue(spool.init(props, propPrefix));
        return spool;
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (path == null || !Files.exists(path)) {
            return;
        }

        try (java.util.stream.Stream<Path> paths = Files.walk(path)) {
            paths.sorted(Comparator.reverseOrder()).forEach(currentPath -> {
                try {
                    Files.deleteIfExists(currentPath);
                } catch (IOException ignored) {
                }
            });
        }
    }
}
