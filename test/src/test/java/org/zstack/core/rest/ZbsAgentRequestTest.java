package org.zstack.core.rest;

import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.rest.AgentRequest;
import org.zstack.header.rest.JsonAsyncRESTCallback;
import org.zstack.header.rest.RESTFacade;
import org.zstack.storage.zbs.MdsInfo;
import org.zstack.storage.zbs.ZbsGlobalProperty;
import org.zstack.storage.zbs.ZbsMdsBase;
import org.zstack.storage.zbs.ZbsPrimaryStorageMdsBase;
import org.zstack.testlib.BeanConstructor;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class ZbsAgentRequestTest {
    @Test
    public void requestsUseSelectedMdsAddress() throws Exception {
        BeanConstructor constructor = new BeanConstructor();
        constructor.setLoadAll(true);
        constructor.build();
        boolean unitTest = CoreGlobalProperty.UNIT_TEST_ON;
        try {
            CoreGlobalProperty.UNIT_TEST_ON = false;
            for (String address : Arrays.asList("192.0.2.10", "2001:db8::10")) {
                ZbsPrimaryStorageMdsBase mds = new ZbsPrimaryStorageMdsBase(MdsInfo.valueOf(
                        "root:password@" + (address.contains(":") ? "[" + address + "]" : address)));
                RESTFacade sender = mock(RESTFacade.class);
                Field restf = ZbsMdsBase.class.getDeclaredField("restf");
                restf.setAccessible(true);
                restf.set(mds, sender);
                Object command = new Object();
                mds.syncCall(ZbsPrimaryStorageMdsBase.PING_PATH, command, ZbsMdsBase.AgentResponse.class,
                        TimeUnit.SECONDS, 10);
                ReturnValueCompletion<ZbsMdsBase.AgentResponse> completion = mock(ReturnValueCompletion.class);
                mds.httpCall(ZbsPrimaryStorageMdsBase.PING_PATH, command, ZbsMdsBase.AgentResponse.class, completion);
                ArgumentCaptor<AgentRequest> requests = ArgumentCaptor.forClass(AgentRequest.class);
                verify(sender).syncJsonPost(requests.capture(), same(command), eq(ZbsMdsBase.AgentResponse.class),
                        eq(TimeUnit.SECONDS), eq(10L));
                verify(sender).asyncJsonPost(requests.capture(), same(command), any(JsonAsyncRESTCallback.class));
                for (AgentRequest request : requests.getAllValues()) {
                    assertEquals("https://" + (address.contains(":") ? "[" + address + "]" : address)
                            + ":" + ZbsGlobalProperty.PRIMARY_STORAGE_AGENT_PORT + ZbsPrimaryStorageMdsBase.PING_PATH,
                            request.getSecureUrl());
                }
            }
        } finally {
            CoreGlobalProperty.UNIT_TEST_ON = unitTest;
        }
    }
}
