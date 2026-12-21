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

package org.apache.ranger.security.handler;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.ranger.biz.SessionMgr;
import org.apache.ranger.biz.UserMgr;
import org.apache.ranger.common.PropertiesUtil;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.mockito.Mockito;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.ldap.authentication.LdapAuthenticationProvider;
import org.springframework.security.ldap.authentication.LdapAuthenticator;
import org.springframework.security.ldap.authentication.ad.ActiveDirectoryLdapAuthenticationProvider;
import org.springframework.security.provisioning.JdbcUserDetailsManager;

public class TestRangerAuthenticationProvider {
    private RangerAuthenticationProvider provider;
    private UserMgr                      userMgr;
    private SessionMgr                   sessionMgr;
    private JdbcUserDetailsManager       userDetailsManager;

    private final Authentication externalResult = new UsernamePasswordAuthenticationToken(
            "authenticated-name", "pw", Collections.singletonList(new SimpleGrantedAuthority("ROLE_USER")));
    private Map<String, String> savedProperties;

    @Before
    public void setUp() throws Exception {
        savedProperties = new HashMap<>(PropertiesUtil.getPropertiesMap());
        PropertiesUtil.getPropertiesMap().clear();

        provider           = new RangerAuthenticationProvider();
        userMgr            = Mockito.mock(UserMgr.class);
        sessionMgr         = Mockito.mock(SessionMgr.class);
        userDetailsManager = Mockito.mock(JdbcUserDetailsManager.class);

        provider.userMgr    = userMgr;
        provider.sessionMgr = sessionMgr;
        setPrivateField(provider, "userDetailsService", userDetailsManager);
    }

    @After
    public void restoreProperties() {
        PropertiesUtil.getPropertiesMap().clear();
        PropertiesUtil.getPropertiesMap().putAll(savedProperties);
    }

    @Test
    public void supports_usernamePasswordToken() {
        Assert.assertTrue(provider.supports(UsernamePasswordAuthenticationToken.class));
        Assert.assertFalse(provider.supports(Authentication.class));
    }

    @Test
    public void authenticate_jdbc_sha256_success() {
        String username = "alice";
        String rawPwd   = "pwd";
        String encoded  = new RangerCustomPasswordEncoder(username, "SHA-256").encode(rawPwd);

        Mockito.when(sessionMgr.isLoginIdLocked(username)).thenReturn(false);
        Mockito.when(userDetailsManager.loadUserByUsername(username))
               .thenReturn(User.withUsername(username).password(encoded).roles("USER").build());

        UsernamePasswordAuthenticationToken input  = new UsernamePasswordAuthenticationToken(username, rawPwd);
        Authentication                      result = provider.authenticate(input);

        Assert.assertNotNull(result);
        Assert.assertTrue(result.isAuthenticated());
        Assert.assertEquals(username, ((UserDetails) result.getPrincipal()).getUsername());
    }

    @Test
    public void authenticate_jdbc_md5_fallback_updatesPassword() {
        String username = "bob";
        String rawPwd   = "secret";
        String md5Enc   = new RangerCustomPasswordEncoder(username, "MD5").encode(rawPwd);

        Mockito.when(sessionMgr.isLoginIdLocked(username)).thenReturn(false);
        Mockito.when(userDetailsManager.loadUserByUsername(username))
               .thenReturn(User.withUsername(username).password(md5Enc).roles("USER").build());

        PropertiesUtil.getPropertiesMap().put("ranger.sha256Password.update.disable", "false");

        UsernamePasswordAuthenticationToken input = new UsernamePasswordAuthenticationToken(username, rawPwd);
        try {
            Authentication result = provider.authenticate(input);
            Assert.assertNotNull(result);
            Assert.assertTrue(result.isAuthenticated());
        } finally {
            ArgumentCaptor<String> userCaptor = ArgumentCaptor.forClass(String.class);
            ArgumentCaptor<String> pwdCaptor   = ArgumentCaptor.forClass(String.class);
            Mockito.verify(userMgr, Mockito.atLeastOnce()).updatePasswordInSHA256(userCaptor.capture(), pwdCaptor.capture(), Mockito.eq(false));
            Assert.assertEquals(username, userCaptor.getValue());
            Assert.assertEquals(rawPwd, pwdCaptor.getValue());
        }
    }

    @Test
    public void getAuthenticationWithGrantedAuthority_usesRolesFromUserMgr() {
        Mockito.when(userMgr.getRolesByLoginId("carol")).thenReturn(Arrays.asList("ROLE_A", "ROLE_B"));

        UsernamePasswordAuthenticationToken input =
                new UsernamePasswordAuthenticationToken(
                        new User("carol", "x", Collections.emptyList()),
                        "x",
                        Collections.singletonList(new SimpleGrantedAuthority("ROLE_PRE")));

        Authentication out = provider.getAuthenticationWithGrantedAuthority(input);
        Assert.assertTrue(out instanceof UsernamePasswordAuthenticationToken);
        List<? extends GrantedAuthority> auths = (List<? extends GrantedAuthority>) out.getAuthorities();
        Assert.assertEquals(2, auths.size());
        Assert.assertTrue(auths.stream().anyMatch(a -> a.getAuthority().equals("ROLE_A")));
        Assert.assertTrue(auths.stream().anyMatch(a -> a.getAuthority().equals("ROLE_B")));
    }

    @Test
    public void settersAndGetters_work() {
        provider.setRangerAuthenticationMethod("LDAP");
        Assert.assertEquals("LDAP", provider.getRangerAuthenticationMethod());

        LdapAuthenticator authenticator = Mockito.mock(LdapAuthenticator.class);
        provider.setAuthenticator(authenticator);
        Assert.assertSame(authenticator, provider.getAuthenticator());

        provider.setSsoEnabled(true);
        Assert.assertTrue(provider.isSsoEnabled());
    }

    @Test
    public void ssoEnabled_authenticateReturnsSameToken() {
        provider.setSsoEnabled(true);
        UsernamePasswordAuthenticationToken input  = new UsernamePasswordAuthenticationToken("u", "p");
        Authentication                      result = provider.authenticate(input);
        Assert.assertSame(input, result);
    }

    @Test
    public void getADAuthentication_skipsWhenNoPassword() {
        UsernamePasswordAuthenticationToken input  = new UsernamePasswordAuthenticationToken("u", "");
        Authentication                      result = provider.getADAuthentication(input);
        Assert.assertSame(input, result);
    }

    @Test
    public void getPamAuthentication_skipsWhenNoPassword() {
        UsernamePasswordAuthenticationToken input  = new UsernamePasswordAuthenticationToken("u", "");
        Authentication                      result = provider.getPamAuthentication(input);
        Assert.assertSame(input, result);
    }

    @Test
    public void getUnixAuthentication_skipsWhenNoPassword() {
        UsernamePasswordAuthenticationToken input  = new UsernamePasswordAuthenticationToken("u", "");
        Authentication                      result = provider.getUnixAuthentication(input);
        Assert.assertSame(input, result);
    }

    @Test
    public void getLdapAuthentication_skipsWhenNoPassword() throws Exception {
        UsernamePasswordAuthenticationToken input = new UsernamePasswordAuthenticationToken("u", "");
        Method                              m     = provider.getClass().getDeclaredMethod("getLdapAuthentication", Authentication.class);
        m.setAccessible(true);
        Authentication result = (Authentication) m.invoke(provider, input);
        Assert.assertSame(input, result);
    }

    @Test
    public void getADBindAuthentication_skipsWhenNoPassword() throws Exception {
        UsernamePasswordAuthenticationToken input = new UsernamePasswordAuthenticationToken("u", "");
        Method                              m     = provider.getClass().getDeclaredMethod("getADBindAuthentication", Authentication.class);
        m.setAccessible(true);
        Authentication result = (Authentication) m.invoke(provider, input);
        Assert.assertSame(input, result);
    }

    @Test
    public void getLdapBindAuthentication_skipsWhenNoPassword() throws Exception {
        UsernamePasswordAuthenticationToken input = new UsernamePasswordAuthenticationToken("u", "");
        Method                              m     = provider.getClass().getDeclaredMethod("getLdapBindAuthentication", Authentication.class);
        m.setAccessible(true);
        Authentication result = (Authentication) m.invoke(provider, input);
        Assert.assertSame(input, result);
    }

    @Test
    public void getADAuthentication_withCredentials_handlesFailureGracefully() {
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.ad.url", "ldap://127.0.0.1:0");
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.ad.domain", "example.com");
        UsernamePasswordAuthenticationToken input  = new UsernamePasswordAuthenticationToken("user", "pass");
        Authentication                      result = provider.getADAuthentication(input);
        Assert.assertNotNull(result);
    }

    @Test
    public void getLdapAuthentication_withStartTlsAndGroupProps_handlesFailureGracefully() throws Exception {
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.url", "ldap://127.0.0.1:0");
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.user.dnpattern", "uid={0}");
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.group.searchbase", "ou=groups,dc=example,dc=com");
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.group.searchfilter", "(member={0})");
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.group.roleattribute", "cn");
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.starttls", "true");

        Method m = provider.getClass().getDeclaredMethod("getLdapAuthentication", Authentication.class);
        m.setAccessible(true);
        UsernamePasswordAuthenticationToken input = new UsernamePasswordAuthenticationToken("user", "pass");
        Authentication result = (Authentication) m.invoke(provider, input);
        Assert.assertNotNull(result);
    }

    @Test
    public void getADBindAuthentication_withEmptyFilter_usesDefaultAndHandlesFailure() throws Exception {
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.ad.url", "ldap://127.0.0.1:0");
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.ad.base.dn", "dc=example,dc=com");
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.ad.bind.dn", "cn=admin,dc=example,dc=com");
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.ad.bind.password", "secret");
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.ad.user.searchfilter", " ");

        Method m = provider.getClass().getDeclaredMethod("getADBindAuthentication", Authentication.class);
        m.setAccessible(true);
        UsernamePasswordAuthenticationToken input = new UsernamePasswordAuthenticationToken("user", "pass");
        Authentication result = (Authentication) m.invoke(provider, input);
        Assert.assertNotNull(result);
    }

    @Test
    public void getLdapBindAuthentication_withProps_handlesFailureGracefully() throws Exception {
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.url", "ldap://127.0.0.1:0");
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.user.dnpattern", "uid={0}");
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.group.searchbase", "ou=groups,dc=example,dc=com");
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.group.searchfilter", "(member={0})");
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.group.roleattribute", "cn");
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.base.dn", "dc=example,dc=com");
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.bind.dn", "cn=admin,dc=example,dc=com");
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.bind.password", "secret");
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.user.searchfilter", "(uid={0})");

        Method m = provider.getClass().getDeclaredMethod("getLdapBindAuthentication", Authentication.class);
        m.setAccessible(true);
        UsernamePasswordAuthenticationToken input = new UsernamePasswordAuthenticationToken("user", "pass");
        Authentication result = (Authentication) m.invoke(provider, input);
        Assert.assertNotNull(result);
    }

    @Test
    public void authenticate_activeDirectory_thenJdbc_successful() {
        provider.setRangerAuthenticationMethod("ACTIVE_DIRECTORY");
        String username = "dave";
        String rawPwd   = "pw";
        String encoded  = new RangerCustomPasswordEncoder(username, "SHA-256").encode(rawPwd);
        Mockito.when(sessionMgr.isLoginIdLocked(username)).thenReturn(false);
        Mockito.when(userDetailsManager.loadUserByUsername(username))
               .thenReturn(User.withUsername(username).password(encoded).roles("USER").build());

        UsernamePasswordAuthenticationToken input  = new UsernamePasswordAuthenticationToken(username, rawPwd);
        Authentication                      result = provider.authenticate(input);

        Assert.assertNotNull(result);
        Assert.assertTrue(result.isAuthenticated());
    }

    @Test
    public void blockActiveUser() throws Exception {
        String username = "erin";
        Mockito.when(userMgr.isUserNotActive(username)).thenReturn(true);
        Method m = provider.getClass().getDeclaredMethod("blockNotActiveUser", String.class);
        m.setAccessible(true);
        Exception thrown = null;
        try {
            m.invoke(provider, username);
        } catch (java.lang.reflect.InvocationTargetException e) {
            thrown = (Exception) e.getCause();
        }
        Assert.assertNotNull("expected blockNotActiveUser to reject a disabled account", thrown);
        Assert.assertTrue(thrown instanceof DisabledException);
    }

    @Test
    public void blockEnabledOrUnknown() throws Exception {
        String username = "frank";
        Mockito.when(userMgr.isUserNotActive(username)).thenReturn(false);
        Method m = provider.getClass().getDeclaredMethod("blockNotActiveUser", String.class);
        m.setAccessible(true);
        // should not throw
        m.invoke(provider, username);
    }

    @Test
    public void ldapPrimaryChecksLocalAccountStatus() {
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.url", "ldap://localhost");
        try (MockedConstruction<LdapAuthenticationProvider> ldap = mockSuccessfulDirectory(LdapAuthenticationProvider.class)) {
            assertLocalAccountStatus("LDAP");
            assertDirectoryAttempts(ldap, 2);
        }
    }

    @Test
    public void ldapFallbackChecksLocalAccountStatus() {
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.url", "ldap://localhost");
        try (MockedConstruction<LdapAuthenticationProvider> ldap = Mockito.mockConstruction(
                LdapAuthenticationProvider.class, (mock, context) -> {
                    // With no group search configured, only the fallback supplies an authorities populator.
                    if (context.arguments().size() == 1) {
                        Mockito.when(mock.authenticate(Mockito.any())).thenThrow(new BadCredentialsException("Primary failed"));
                    } else {
                        Mockito.when(mock.authenticate(Mockito.any())).thenReturn(externalResult);
                    }
                })) {
            assertLocalAccountStatus("LDAP");
            assertDirectoryAttempts(ldap, 4);
        }
    }

    @Test
    public void adBindChecksLocalAccountStatus() {
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.ad.url", "ldap://localhost");
        try (MockedConstruction<LdapAuthenticationProvider> bind = mockSuccessfulDirectory(LdapAuthenticationProvider.class);
             MockedConstruction<ActiveDirectoryLdapAuthenticationProvider> fallback =
                     Mockito.mockConstruction(ActiveDirectoryLdapAuthenticationProvider.class)) {
            assertLocalAccountStatus("ACTIVE_DIRECTORY");
            assertDirectoryAttempts(bind, 2);
            Assert.assertTrue(fallback.constructed().isEmpty());
        }
    }

    @Test
    public void adFallbackChecksLocalAccountStatus() {
        PropertiesUtil.getPropertiesMap().put("ranger.ldap.ad.url", "ldap://localhost");
        try (MockedConstruction<LdapAuthenticationProvider> bind = Mockito.mockConstruction(
                LdapAuthenticationProvider.class, (mock, context) -> Mockito.when(mock.authenticate(Mockito.any()))
                        .thenThrow(new BadCredentialsException("Primary failed")));
             MockedConstruction<ActiveDirectoryLdapAuthenticationProvider> fallback =
                     mockSuccessfulDirectory(ActiveDirectoryLdapAuthenticationProvider.class)) {
            assertLocalAccountStatus("ACTIVE_DIRECTORY");
            assertDirectoryAttempts(bind, 2);
            assertDirectoryAttempts(fallback, 2);
        }
    }

    private <T extends AuthenticationProvider> MockedConstruction<T> mockSuccessfulDirectory(Class<T> type) {
        return Mockito.mockConstruction(type, (mock, context) ->
                Mockito.when(mock.authenticate(Mockito.any())).thenReturn(externalResult));
    }

    private static void assertDirectoryAttempts(MockedConstruction<? extends AuthenticationProvider> mocks, int count) {
        Assert.assertEquals(count, mocks.constructed().size());
        for (AuthenticationProvider directory : mocks.constructed()) {
            Mockito.verify(directory).authenticate(Mockito.any());
        }
    }

    @Test
    public void unixChecksLocalAccountStatus() {
        provider = Mockito.spy(provider);
        Mockito.doReturn(externalResult).when(provider).getUnixAuthentication(Mockito.any());

        assertLocalAccountStatus("UNIX");

        Mockito.verify(provider, Mockito.never()).getPamAuthentication(Mockito.any());
    }

    @Test
    public void unixConfiguredForPamChecksLocalAccountStatus() {
        PropertiesUtil.getPropertiesMap().put("ranger.pam.authentication.enabled", "true");
        assertPamChecksLocalAccountStatus("UNIX");
    }

    @Test
    public void explicitPamChecksLocalAccountStatus() {
        assertPamChecksLocalAccountStatus("PAM");
    }

    private void assertPamChecksLocalAccountStatus(String method) {
        provider = Mockito.spy(provider);
        Mockito.doReturn(externalResult).when(provider).getPamAuthentication(Mockito.any());

        assertLocalAccountStatus(method);

        Mockito.verify(provider, Mockito.never()).getUnixAuthentication(Mockito.any());
    }

    private void assertLocalAccountStatus(String method) {
        provider.setRangerAuthenticationMethod(method);
        String login = externalResult.getName();
        Mockito.when(userMgr.isUserNotActive(login)).thenReturn(false);

        Authentication enabled = provider.authenticate(new UsernamePasswordAuthenticationToken("submitted-name", "pw"));
        Assert.assertTrue(enabled.isAuthenticated());
        Assert.assertEquals(login, enabled.getName());
        Mockito.verify(userMgr).isUserNotActive(login);

        Mockito.when(userMgr.isUserNotActive(login)).thenReturn(true);
        Assert.assertThrows(DisabledException.class, () ->
                provider.authenticate(new UsernamePasswordAuthenticationToken("submitted-name", "pw")));

        Mockito.verify(userMgr, Mockito.times(2)).isUserNotActive(login);
        Mockito.verifyNoInteractions(sessionMgr, userDetailsManager);
    }

    private static void setPrivateField(Object target, String fieldName, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(fieldName);
        f.setAccessible(true);
        f.set(target, value);
    }
}
