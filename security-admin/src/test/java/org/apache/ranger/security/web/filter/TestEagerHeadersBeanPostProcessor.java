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

package org.apache.ranger.security.web.filter;

import java.util.Collections;

import org.junit.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.web.header.HeaderWriterFilter;
import org.springframework.security.web.header.writers.CacheControlHeadersWriter;

import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class TestEagerHeadersBeanPostProcessor {
    @Test
    public void writeHeadersBeforeRedirect() throws Exception {
        HeaderWriterFilter filter = new HeaderWriterFilter(Collections.singletonList(new CacheControlHeadersWriter()));
        EagerHeadersBeanPostProcessor processor = new EagerHeadersBeanPostProcessor();
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertSame(filter, processor.postProcessAfterInitialization(filter, "headerWriterFilter"));
        filter.doFilter(new MockHttpServletRequest(), response, (request, res) -> {
            assertTrue(response.containsHeader("Cache-Control"));
            response.sendRedirect("/login.jsp");
        });
        assertTrue(response.isCommitted());
        assertTrue(response.containsHeader("Cache-Control"));
    }
}
