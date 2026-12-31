package org.zstack.test.integration.rest

import org.zstack.header.rest.RestException
import org.zstack.header.rest.RestRequest
import org.zstack.header.zone.APICreateZoneMsg
import org.zstack.rest.RestServer
import org.zstack.test.integration.SimpleTest
import org.zstack.testlib.SubCase

import java.lang.reflect.InvocationTargetException

class RestRequestMetadataCase extends SubCase {
    @Override
    void clean() {
    }

    @Override
    void setup() {
        useSpring(SimpleTest.springSpec)
    }

    @Override
    void environment() {
    }

    @Override
    void test() {
        Class apiClass = RestServer.declaredClasses.find { it.simpleName == "Api" }
        def constructor = apiClass.getDeclaredConstructor(RestServer, Class, RestRequest)
        constructor.accessible = true
        def api = constructor.newInstance(new RestServer(), APICreateZoneMsg,
                APICreateZoneMsg.getAnnotation(RestRequest))
        def bind = apiClass.getDeclaredMethod("bindParameters", Map)
        bind.accessible = true

        String resourceUuid = UUID.randomUUID().toString().replace("-", "")
        Map params = [
                name: "test-zone", description: "ordinary request", isDefault: false,
                resourceUuid: resourceUuid, tagUuids: ["tag-one"], userTags: ["user-tag"],
                unknownField: "ignored"
        ]
        APICreateZoneMsg normal = bind.invoke(api, params)
        assert normal.name == "test-zone"
        assert normal.description == "ordinary request"
        assert normal.getDefault() == false
        assert normal.resourceUuid == resourceUuid
        assert normal.tagUuids == ["tag-one"]
        assert normal.userTags == ["user-tag"]

        // Inert markers exercise the production binder without any authorization action.
        APICreateZoneMsg bound = bind.invoke(api, params + [
                headers: [testMarker: "not-server-metadata"], id: "external-id",
                serviceId: "external-service", createdTime: 1L, timeout: 1L,
                session: [:], type: "internal-zone-type"
        ])
        assert bound.headers.isEmpty()
        assert bound.session == null
        assert bound.id != null && bound.id != "external-id"
        assert bound.serviceId == normal.serviceId
        assert bound.createdTime > 1L
        assert bound.timeout == normal.timeout
        assert bound.type == normal.type
        assert bound.name == normal.name
        assert bound.resourceUuid == normal.resourceUuid
        assert bound.tagUuids == normal.tagUuids
        assert bound.userTags == normal.userTags

        try {
            bind.invoke(api, [name: "test-zone", isDefault: "invalid"])
            assert false : "Invalid boolean must be rejected"
        } catch (InvocationTargetException e) {
            assert e.cause instanceof RestException
            assert ((RestException) e.cause).statusCode == 400
        }
    }
}
