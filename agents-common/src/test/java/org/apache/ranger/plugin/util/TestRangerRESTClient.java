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


package org.apache.ranger.plugin.util;

import org.apache.hadoop.conf.Configuration;
import org.junit.Test;

import java.io.IOException;
import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class TestRangerRESTClient {
    @Test
    public void testMissingAdminUrls() {
        for (String url : new String[] {null, "", "  \t", ",,,", " , \t, "}) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                    new RangerRESTClient(url, null, new Configuration(false)));

            assertTrue(error.getMessage(), error.getMessage().contains("Ranger Admin URL"));
        }
    }

    @Test
    public void testRetryPreservesOriginalFailure() throws Exception {
        String url = "http://admin:6080";
        RangerRESTClient client = new RangerRESTClient(url, null, new Configuration(false));
        client.setMaxRetryAttempts(1);
        client.setRetryIntervalMs(0);
        IOException failure = new IOException("request failed", new IOException("connection lost"));

        assertTrue(client.shouldRetry(url, 0, 0, failure));
        assertSame(failure, assertThrows(IOException.class, () -> client.shouldRetry(url, 0, 1, failure)));
    }

    @Test
    public void testMultipleAdminUrls() {
        RangerRESTClient client = new RangerRESTClient("http://one:6080/,,http://two:6080/", null, new Configuration(false));

        assertEquals(Arrays.asList("http://one:6080", "http://two:6080"), client.getConfiguredURLs());
        int index = client.getLastKnownActiveUrlIndex();
        assertTrue(index >= 0 && index < client.getConfiguredURLs().size());
    }
}
