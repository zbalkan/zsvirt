package org.zstack.test.integration.oauth

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.sun.net.httpserver.HttpHandler
import com.sun.net.httpserver.HttpServer
import org.mockito.Mockito
import org.zstack.core.db.Q
import org.zstack.core.db.SQL
import org.zstack.header.errorcode.OperationFailureException
import org.zstack.identity.imports.entity.AccountThirdPartyAccountSourceRefVO
import org.zstack.identity.imports.entity.AccountThirdPartyAccountSourceRefVO_
import org.zstack.sdk.UpdateAccountAction
import org.zstack.header.identity.AccountVO
import org.zstack.header.identity.AccountVO_
import org.zstack.header.identity.SessionVO
import org.zstack.header.identity.SessionVO_
import org.zstack.sdk.CreateOAuthClientAction
import org.zstack.sso.oauth2.AuthGolabalProperty
import org.zstack.sso.oauth2.service.OAuth2ManagerImpl
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase
import org.zstack.testlib.premium.PremiumEnv

import javax.servlet.http.HttpServletRequest
import javax.servlet.http.HttpServletResponse
import java.util.concurrent.atomic.AtomicReference

class OAuthAccountLifecycleCase extends SubCase {
    EnvSpec env

    @Override
    void setup() {
        useSpring(PremiumEnv.makeSpring())
        spring {
            include("sso.xml")
        }
    }

    @Override
    void environment() {
        env = makeEnv {}
    }

    @Override
    void clean() {
        env.delete()
    }

    @Override
    void test() {
        env.create {
            testOrdinaryLogin()
        }
    }

    private void testOrdinaryLogin() {
        assert AuthGolabalProperty.OAUTH2_GET_TOKEN_USERINFO == "access_token"
        String username = "oauth-fixture-user"
        String subject = "oauth-fixture-subject"
        Algorithm algorithm = Algorithm.HMAC256("isolated-test-provider-only")
        def makeToken = { String type ->
            JWT.create().withSubject(subject)
                    .withClaim("preferred_username", username)
                    .withClaim("sid", "oauth-fixture-session")
                    .withClaim("token_kind", type)
                    .withExpiresAt(new Date(System.currentTimeMillis() + 300000L))
                    .sign(algorithm)
        }
        String accessToken = makeToken("access")
        String idToken = makeToken("id")
        AtomicReference<String> observed = new AtomicReference<>("none")

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/token/introspect", { exchange ->
            try {
                String body = exchange.requestBody.getText("UTF-8")
                Map<String, String> form = [:]
                body.split("&").each { part ->
                    String[] kv = part.split("=", 2)
                    if (kv.length == 2) {
                        form[URLDecoder.decode(kv[0], "UTF-8")] = URLDecoder.decode(kv[1], "UTF-8")
                    }
                }
                String token = form["token"]
                String kind = token == accessToken ? "access" : token == idToken ? "id" : "unknown"
                observed.set(kind)
                byte[] response = (kind == "unknown" ? '{"active":false}' : '{"active":true}').getBytes("UTF-8")
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, response.length)
                exchange.responseBody.write(response)
            } finally {
                exchange.close()
            }
        } as HttpHandler)
        server.start()
        try {
            String base = "http://127.0.0.1:" + server.address.port
            def action = new CreateOAuthClientAction(
                    name: "oauth-fixture-client",
                    clientId: "oauth-fixture-client-id",
                    clientSecret: "oauth-fixture-client-secret",
                    authorizationUrl: base + "/authorize",
                    tokenUrl: base + "/token",
                    redirectUrl: base + "/callback",
                    grantType: "authorization_code",
                    urlTemplate: 'http://127.0.0.1/ui?sessionId=${sessionId}',
                    sessionId: adminSession())
            def created = action.call()
            assert created.error == null
            String clientUuid = created.value.inventory.uuid

            HttpServletRequest request = Mockito.mock(HttpServletRequest)
            HttpServletResponse response = Mockito.mock(HttpServletResponse)
            Mockito.when(request.getRequestURL()).thenReturn(new StringBuffer(base + "/callback"))
            Mockito.when(request.getParameter("clientUuid")).thenReturn(clientUuid)
            Mockito.when(request.getParameter("access_token")).thenReturn(accessToken)
            Mockito.when(request.getParameter("id_token")).thenReturn(idToken)
            Mockito.when(request.getParameter("refresh_token")).thenReturn("fixture-refresh")
            Mockito.when(response.getWriter()).thenReturn(new PrintWriter(new StringWriter()))

            OAuth2ManagerImpl manager = bean(OAuth2ManagerImpl)
            manager.oauth2Redirect(request, response)

            String accountUuid = Q.New(AccountVO.class).eq(AccountVO_.name, username)
                    .select(AccountVO_.uuid).findValue()
            assert accountUuid != null : "Ordinary fixture login must resolve the account"
            assert Q.New(SessionVO.class).eq(SessionVO_.accountUuid, accountUuid).isExists()
            Mockito.verify(response).sendRedirect(Mockito.anyString())
            println("F06 enabled account control passed")

            // Create the historical record in the disposable migration fixture only.
            // Account state itself is changed through the normal administration API.
            def setState = { String state ->
                def changed = new UpdateAccountAction(uuid: accountUuid, state: state,
                        sessionId: adminSession()).call()
                assert changed.error == null
                assert Q.New(AccountVO.class).eq(AccountVO_.uuid, accountUuid)
                        .select(AccountVO_.state).findValue().toString() == state
            }
            def seedMapping = { String mapping ->
                SQL.New(AccountThirdPartyAccountSourceRefVO.class)
                        .eq(AccountThirdPartyAccountSourceRefVO_.accountUuid, accountUuid)
                        .eq(AccountThirdPartyAccountSourceRefVO_.accountSourceUuid, clientUuid)
                        .set(AccountThirdPartyAccountSourceRefVO_.credentials, mapping).update()
            }
            def sessions = {
                Q.New(SessionVO.class).eq(SessionVO_.accountUuid, accountUuid)
                        .select(SessionVO_.uuid).listValues().toSet()
            }
            def expectBlocked = { String label ->
                def before = sessions()
                def attempt = Mockito.mock(HttpServletResponse)
                Mockito.when(attempt.getWriter()).thenReturn(new PrintWriter(new StringWriter()))
                boolean rejected = false
                try {
                    manager.oauth2Redirect(request, attempt)
                } catch (OperationFailureException expectedFailure) {
                    rejected = true
                }
                boolean unchanged = sessions() == before
                println("F06 " + label + " contract satisfied=" + (rejected && unchanged))
                rejected && unchanged
            }
            List<Boolean> results = []
            try {
                for (String state : ["Disabled", "Staled"]) {
                    setState(state)
                    seedMapping(subject)
                    results.add(expectBlocked(state + " current record"))
                    seedMapping("::" + accountUuid)
                    results.add(expectBlocked(state + " historical record"))
                }
            } finally {
                seedMapping(subject)
                setState("Enabled")
            }
            assert results.every { it } : "Both account mapping formats must enforce the account-state contract"

            // Positive control: an enabled historical account still migrates normally.
            seedMapping("::" + accountUuid)
            def beforeMigration = sessions()
            def migratedResponse = Mockito.mock(HttpServletResponse)
            Mockito.when(migratedResponse.getWriter()).thenReturn(new PrintWriter(new StringWriter()))
            manager.oauth2Redirect(request, migratedResponse)
            Mockito.verify(migratedResponse).sendRedirect(Mockito.anyString())
            assert (sessions() - beforeMigration).size() == 1
            assert Q.New(AccountThirdPartyAccountSourceRefVO.class)
                    .eq(AccountThirdPartyAccountSourceRefVO_.accountUuid, accountUuid)
                    .eq(AccountThirdPartyAccountSourceRefVO_.accountSourceUuid, clientUuid)
                    .select(AccountThirdPartyAccountSourceRefVO_.credentials).findValue() == subject
            println("F06 enabled historical migration passed")

        } finally {
            server.stop(0)
        }
    }
}
