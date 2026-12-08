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

package org.apache.ranger.resource.mapper.hive;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.ranger.resource.mapper.Application;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * When HMS is unreachable at startup the process has to exit with code 1 so that k8s restarts
 * the container and RMM retries once HMS comes back. An exit code is a property of a whole JVM,
 * so the real {@link Application} is started in a child process against an unreachable HMS.
 */
class HiveResourceMappingManagerTest {
    /**
     * Generous for JVM startup plus the Hive client connection attempts, yet an honest timeout:
     * the old behavior parked the main thread forever and could only fail this test by hanging.
     */
    private static final long STARTUP_TIMEOUT_MS = 60_000;

    @TempDir
    private Path confDir;

    @Test
    void runExitsProcessWithFailureCodeWhenHmsIsUnreachableAtStartup() throws Exception {
        int deadHmsPort = findUnboundPort();
        writeConfigurationXml(confDir.resolve("ranger-rmm-default.xml"), Map.of());
        writeConfigurationXml(confDir.resolve("ranger-rmm-site.xml"), Map.of(
            "ranger.rmm.db.driver.classname", "org.apache.derby.iapi.jdbc.AutoloadedDriver",
            "ranger.rmm.db.jdbc.url", "jdbc:derby:memory:rmmStartupTest;create=true",
            "ranger.rmm.db.username", "sa",
            "ranger.rmm.db.password", "sa"));
        writeConfigurationXml(confDir.resolve("hive-site.xml"), Map.of(
            "hive.metastore.uris", "thrift://127.0.0.1:" + deadHmsPort,
            "hive.metastore.connection.retries", "1",
            "hive.metastore.connect.retry.interval", "1"));

        Path processLog = confDir.resolve("rmm-process.log");
        Process process = startApplication(processLog);

        try {
            process.waitFor(STARTUP_TIMEOUT_MS, TimeUnit.MILLISECONDS);

            assertFalse(process.isAlive(), () -> "RMM did not exit within " + STARTUP_TIMEOUT_MS
                + " ms: it is parked instead of failing fast. Process log:\n" + readLog(processLog));
            assertEquals(1, process.exitValue(), () -> "RMM exited with an unexpected code. Process log:\n"
                + readLog(processLog));
        } finally {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
        }
    }

    private Process startApplication(Path processLog) throws IOException {
        String childClasspath = confDir + System.getProperty("path.separator")
            + System.getProperty("java.class.path");

        return new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", childClasspath,
                "-Dderby.stream.error.file=" + processLog.getParent().resolve("derby.log"),
                Application.class.getName())
            .redirectErrorStream(true)
            .redirectOutput(processLog.toFile())
            .start();
    }

    private static int findUnboundPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static void writeConfigurationXml(Path file, Map<String, String> properties) throws IOException {
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<configuration>\n");
        properties.forEach((name, value) -> xml
            .append("  <property><name>").append(name)
            .append("</name><value>").append(value)
            .append("</value></property>\n"));
        xml.append("</configuration>\n");
        Files.writeString(file, xml.toString(), StandardCharsets.UTF_8);
    }

    private static String readLog(Path processLog) {
        try {
            return Files.readString(processLog, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "<unreadable: " + e.getMessage() + ">";
        }
    }
}
