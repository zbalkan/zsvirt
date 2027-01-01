package org.zstack.test.integration.rest

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import org.zstack.header.errorcode.SysErrors
import org.zstack.header.image.ImageVO
import org.zstack.rest.AsyncRestVO
import org.zstack.rest.RestConstants
import org.zstack.sdk.AccountInventory
import org.zstack.sdk.ImageInventory
import org.zstack.sdk.SessionInventory
import org.zstack.sdk.ZSClient
import org.zstack.sdk.identity.role.RoleInventory
import org.zstack.test.integration.identity.IdentityTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase

class AsyncJobHeaderContractCase extends SubCase {
    private static final String MARKER = "async-header-contract-marker"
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
            AccountInventory account = createAccount {
                delegate.name = "async-header-contract"
                delegate.password = "fixture-password"
            } as AccountInventory
            shareResource {
                delegate.resourceUuids = [image.uuid]
                delegate.accountUuids = [account.uuid]
            }
            RoleInventory role = createRole {
                delegate.name = "rest-metadata-permitted"
                delegate.policies = [".header.image.APIUpdateImageMsg"]
            } as RoleInventory
            attachRoleToAccount {
                delegate.roleUuid = role.uuid
                delegate.accountUuid = account.uuid
            }
            SessionInventory session = logInByAccount {
                delegate.accountName = account.name
                delegate.password = "fixture-password"
            } as SessionInventory

            Map ordinary = submit(session.uuid, image.uuid, [description: "ordinary-update"])
            assert ordinary.error == null
            assert dbFindByUuid(image.uuid, ImageVO.class).description == "ordinary-update"

            detachRoleFromAccount {
                delegate.roleUuid = role.uuid
                delegate.accountUuid = account.uuid
            }
            Map denied = submit(session.uuid, image.uuid, [description: "denied-update"])
            assert denied.error?.code == SysErrors.OPERATION_DENIED.toString()
            assert dbFindByUuid(image.uuid, ImageVO.class).description == "ordinary-update"
            println("F09 completed and rejected jobs returned expected results")
            println("F09 completed HTTP credential omitted=" + !ordinary.authRetained)
            println("F09 rejected HTTP credential omitted=" + !denied.authRetained)
            assert !ordinary.authRetained && !denied.authRetained :
                    "Persisted HTTP metadata must omit authentication values"
        }
    }

    private Map submit(String session, String image, Map params) {
        // Use only the embedded simulator HTTP endpoint; no external system.
        String base = "http://127.0.0.1:${ZSClient.config.port}${RestConstants.API_VERSION}"
        String job = UUID.randomUUID().toString().replace("-", "")
        Request request = new Request.Builder()
                .url("${base}/images/${image}/actions")
                .header("Authorization", "${RestConstants.HEADER_OAUTH} ${session}")
                .header(RestConstants.HEADER_JOB_UUID, job)
                .header("X-Regression-Marker", MARKER)
                .put(RequestBody.create(MediaType.parse("application/json"), JsonOutput.toJson([updateImage: params])))
                .build()
        Response response = http.newCall(request).execute()
        try {
            assert response.code() == 202
        } finally {
            response.close()
        }

        Map result = null
        retryInSecs {
            Request poll = new Request.Builder()
                    .url("${base}${RestConstants.ASYNC_JOB_PATH}/${job}")
                    .header("Authorization", "${RestConstants.HEADER_OAUTH} ${session}")
                    .get()
                    .build()
            Response reply = http.newCall(poll).execute()
            try {
                assert reply.code() in [200, 503]
                result = new JsonSlurper().parseText(reply.body().string()) as Map
            } finally {
                reply.close()
            }
        }
        AsyncRestVO record = dbFindByUuid(job, AsyncRestVO.class)
        assert record != null
        Map stored = new JsonSlurper().parseText(record.requestData) as Map
        assert stored.apiMessage != null
        Map headers = stored.requestInfo.headers as Map
        assert headers != null
        assert stored.requestInfo.method == "PUT"
        assert headers.any { key, value ->
            key.toString().equalsIgnoreCase("X-Regression-Marker") && value.toString().contains(MARKER)
        }
        // Report only a Boolean, never the temporary session value or stored record.
        boolean authRetained = headers.values().any { it.toString().contains(session) }
        return [error: result.error, authRetained: authRetained]
    }
}
