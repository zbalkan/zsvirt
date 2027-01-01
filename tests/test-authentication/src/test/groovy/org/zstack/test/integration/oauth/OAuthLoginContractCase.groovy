package org.zstack.test.integration.oauth

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.sun.net.httpserver.HttpHandler
import com.sun.net.httpserver.HttpServer
import org.mockito.Mockito
import org.zstack.core.db.Q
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

class OAuthLoginContractCase extends SubCase {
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
                byte[] response = (kind == "access" ? '{"active":true}' : '{"active":false}').getBytes("UTF-8")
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
            println("F01 access-token introspection=" + (observed.get() == "access"))
            println("F01 ordinary login resolved account=" + (accountUuid != null))
            assert accountUuid != null : "Ordinary OAuth login must resolve the fixture account"
            assert Q.New(SessionVO.class).eq(SessionVO_.accountUuid, accountUuid).isExists()
            Mockito.verify(response).sendRedirect(Mockito.anyString())
            println("F01 ordinary login and session creation passed")

            String expected = AuthGolabalProperty.OAUTH2_GET_TOKEN_USERINFO == "id_token" ? "id" : "access"
            println("F01 provider checked expected token kind=" + (observed.get() == expected))
            assert observed.get() == expected : "Provider should check the token configured as the identity source"
        } finally {
            server.stop(0)
        }
    }
}
