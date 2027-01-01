package org.zstack.test.integration.rest

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.zstack.rest.RestConstants
import org.zstack.sdk.ZSClient
import org.zstack.test.integration.identity.IdentityTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase

class RestAuthLogContractCase extends SubCase {
    EnvSpec env
    private final OkHttpClient http = new OkHttpClient()

    @Override
    void setup() {
        useSpring(IdentityTest.springSpec)
    }

    @Override
    void environment() {
        env = IdentityTest.oneVmBasicEnv()
    }

    @Override
    void clean() {
        env.delete()
    }

    @Override
    void test() {
        env.create {
            // All credentials are disposable simulator fixtures.
            String valid = adminSession()
            String invalid = "invalid-fixture-" + UUID.randomUUID().toString()
            boolean validRedacted = verifyTrace(valid, true)
            boolean invalidRedacted = verifyTrace(invalid, false)
            assert validRedacted && invalidRedacted :
                    "REST request trace must omit credential values"
        }
    }

    private boolean verifyTrace(String credential, boolean valid) {
        String marker = "rest-log-contract-" + UUID.randomUUID().toString()
        String base = "http://127.0.0.1:${ZSClient.config.port}${RestConstants.API_VERSION}"
        Request request = new Request.Builder()
                .url(base + "/images")
                .header("Authorization", "${RestConstants.HEADER_OAUTH} ${credential}")
                .header("X-Regression-Marker", marker)
                .get()
                .build()
        Response response = http.newCall(request).execute()
        try {
            assert valid ? response.code() == 200 : response.code() >= 400
        } finally {
            response.close()
        }

        // Inspect only trace entries for the marked request, never output values.
        File log = new File("zstack-api.log")
        List<String> entries = []
        retryInSecs {
            assert log.isFile()
            entries = log.readLines("UTF-8").findAll { it.contains(marker) && it.contains("Request from") }
            assert !entries.isEmpty() : "Request trace must be present"
        }
        boolean redacted = !entries.any { it.contains(credential) }
        println("F04 " + (valid ? "accepted" : "rejected") +
                " request trace present=true credential redacted=" + redacted)
        return redacted
    }
}
