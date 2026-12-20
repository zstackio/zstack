package org.zstack.compute.vm;

import org.junit.Test;
import org.zstack.core.errorcode.ErrorFacade;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.vm.SshKeyPairAssociateExtensionPoint;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class TestVmSshKeyPairAssociation {
    private final List<String> keys = Collections.singletonList("key");

    private VmInstanceExtensionPointEmitter emitter(List<SshKeyPairAssociateExtensionPoint> providers) throws Exception {
        VmInstanceExtensionPointEmitter emitter = new VmInstanceExtensionPointEmitter();
        Field hooks = VmInstanceExtensionPointEmitter.class.getDeclaredField("sshKeyPairAssociateExtensionPoints");
        hooks.setAccessible(true);
        hooks.set(emitter, providers);
        Field errf = VmInstanceExtensionPointEmitter.class.getDeclaredField("errf");
        errf.setAccessible(true);
        errf.set(emitter, Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ErrorFacade.class},
                (proxy, method, args) -> new ErrorCode("SYS.1006", "operation error", (String) args[1])));
        return emitter;
    }

    @Test
    public void missingProviderRefusesOnlyRequestedKeys() throws Exception {
        VmInstanceExtensionPointEmitter emitter = emitter(Collections.emptyList());
        assertTrue(emitter.associateSshKeyPair("vm", null).isEmpty());
        assertTrue(emitter.associateSshKeyPair("vm", Collections.emptyList()).isEmpty());
        assertEquals(1, emitter.associateSshKeyPair("vm", keys).size());
    }

    @Test
    public void nativeResultIsKeptAndUnexpectedFailureCannotLookLikeSuccess() throws Exception {
        ErrorCode refusal = new ErrorCode("not-found", "no such key");
        SshKeyPairAssociateExtensionPoint provider = (SshKeyPairAssociateExtensionPoint) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class[]{SshKeyPairAssociateExtensionPoint.class},
                (proxy, method, args) -> {
                    assertSame(keys, args[1]);
                    if ("missing".equals(args[0])) return refusal;
                    if ("broken".equals(args[0])) throw new IllegalStateException("internal failure");
                    return null;
                });
        VmInstanceExtensionPointEmitter emitter = emitter(Collections.singletonList(provider));
        assertTrue(emitter.associateSshKeyPair("vm", keys).isEmpty());
        assertSame(refusal, emitter.associateSshKeyPair("missing", keys).get(0));
        assertEquals(1, emitter.associateSshKeyPair("broken", keys).size());
    }
}
