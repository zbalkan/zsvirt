package org.zstack.test.integration.rest

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import org.zstack.header.image.ImageVO
import org.zstack.rest.AsyncRestVO
import org.zstack.rest.RestConstants
import org.zstack.sdk.ImageInventory
import org.zstack.sdk.ZSClient
import org.zstack.test.integration.identity.IdentityTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase

/** Check ordinary job completion and the minimal persisted response-metadata contract. */
class AsyncJobMetadataRetentionCase extends SubCase {
    private final OkHttpClient http = new OkHttpClient()
    EnvSpec env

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
            ImageInventory image = env.inventoryByName("image1") as ImageInventory
            verifyJob(image.uuid, "schema-requested", true)
            verifyJob(image.uuid, "schema-not-requested", false)
        }
    }

    private void verifyJob(String image, String description, boolean schemaRequested) {
        String base = "http://127.0.0.1:${ZSClient.config.port}${RestConstants.API_VERSION}"
        String job = UUID.randomUUID().toString().replace("-", "")
        String session = env.session.uuid
        def request = new Request.Builder()
                .url("${base}/images/${image}/actions")
                .header("Authorization", "${RestConstants.HEADER_OAUTH} ${session}")
                .header(RestConstants.HEADER_JOB_UUID, job)
                .header("X-Fixture-Label", "ordinary-metadata")
                .put(RequestBody.create(MediaType.parse("application/json"),
                        JsonOutput.toJson([updateImage: [description: description]])))
        if (schemaRequested) {
            request.header(RestConstants.HEADER_JSON_SCHEMA, "fixture")
        }
        Response response = http.newCall(request.build()).execute()
        try {
            assert response.code() == 202
        } finally {
            response.close()
        }

        retryInSecs {
            Response reply = http.newCall(new Request.Builder()
                    .url("${base}${RestConstants.ASYNC_JOB_PATH}/${job}")
                    .header("Authorization", "${RestConstants.HEADER_OAUTH} ${session}")
                    .get().build()).execute()
            try {
                assert reply.code() == 200
                Map result = new JsonSlurper().parseText(reply.body().string()) as Map
                boolean successful = result.error == null
                assert successful : "the ordinary job must complete successfully"
            } finally {
                reply.close()
            }
        }

        assert dbFindByUuid(image, ImageVO.class).description == description
        AsyncRestVO record = dbFindByUuid(job, AsyncRestVO.class)
        assert record != null
        Map stored = new JsonSlurper().parseText(record.requestData) as Map
        assert stored.apiMessage != null
        assert stored.requestInfo.method == "PUT"
        Map headers = stored.requestInfo.headers as Map
        assert headers != null
        Set<String> names = headers.keySet().collect {
            it.toString().toLowerCase(Locale.ROOT)
        } as Set
        Set<String> expected = schemaRequested ?
                [RestConstants.HEADER_JSON_SCHEMA.toLowerCase(Locale.ROOT)] as Set : [] as Set
        boolean minimal = names == expected
        assert minimal : "the persisted metadata must contain only the required schema flag"
        boolean presenceOnly = headers.values().flatten().every { it == "" }
        assert presenceOnly : "schema selection requires presence, not the original header value"
    }
}
