package org.zstack.network.service.virtualrouter;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.plugin.FeaturePlugins;
import org.zstack.core.thread.Task;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.core.Completion;
import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.plugin.contract.RouterFillInSet;
import org.zstack.header.plugin.contract.RouterFillIns;
import org.zstack.header.plugin.contract.RouterPluginCommands;
import org.zstack.utils.gson.JSONObjectUtil;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;

import static org.zstack.core.Platform.operr;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_PLUGIN_SDK_10002;

/**
 * The platform's RouterPluginCommands and RouterFillIns. A call runs on a platform thread, reaches the router at its
 * management IP over the native command channel, and identifies the plugin by the class of the caller's object.
 */
public class RouterPluginServices implements RouterPluginCommands, RouterFillIns {
    @Autowired
    private RouterPluginDirectory directory;
    @Autowired
    private ThreadFacade thdf;

    Executor runner = command -> thdf.submit(new Task<Void>() {
        @Override
        public String getName() {
            return "router-plugin-call";
        }

        @Override
        public Void call() {
            command.run();
            return null;
        }
    });

    // a fill-in generation increases on every set from any management node; zvr refuses an older one
    private final AtomicLong generation = new AtomicLong(System.currentTimeMillis() * 1000);

    org.zstack.header.errorcode.ErrorCode error(String fmt, Object... args) {
        return operr(ORG_ZSTACK_PLUGIN_SDK_10002, fmt, args);
    }

    String pluginOf(Object caller) {
        String id = caller == null ? null : FeaturePlugins.pluginIdOf(caller.getClass());
        if (id == null) {
            throw new IllegalArgumentException("the caller is not an object of a feature plugin");
        }
        return id;
    }

    RouterPluginChannel.Poster posterFor(String routerUuid) {
        String ip = directory.managementIp(routerUuid);
        if (ip == null) {
            throw new IllegalStateException(String.format("router[uuid:%s] is not a running, connected router with plugins", routerUuid));
        }
        return directory.poster(ip);
    }

    String peerOf(String routerUuid) {
        return directory.peerOf(routerUuid);
    }

    private List<String> routers(String routerUuid, boolean withPeer) {
        List<String> routers = new ArrayList<>();
        routers.add(routerUuid);
        String peer = withPeer ? peerOf(routerUuid) : null;
        if (peer != null) {
            routers.add(peer);
        }
        return routers;
    }

    private Map<String, String> commands(String pluginId, List<String> routers, String operation, String json) {
        Map<String, String> answers = new LinkedHashMap<>();
        for (String router : routers) {
            try {
                answers.put(router, new RouterPluginChannel(router, pluginId, posterFor(router)).apply(operation, json));
            } catch (RuntimeException e) {
                throw new IllegalStateException(String.format("router[uuid:%s]: %s", router, e.getMessage()), e);
            }
        }
        return answers;
    }

    @Override
    public void post(Object caller, String routerUuid, String operation, String json, ReturnValueCompletion<String> completion) {
        call(caller, completion, id -> commands(id, routers(routerUuid, false), operation, json).get(routerUuid));
    }

    @Override
    public void postWithPeer(Object caller, String routerUuid, String operation, String json,
                             ReturnValueCompletion<Map<String, String>> completion) {
        call(caller, completion, id -> commands(id, routers(routerUuid, true), operation, json));
    }

    private interface Work<T> {
        T run(String pluginId) throws IOException;
    }

    private <T> void call(Object caller, ReturnValueCompletion<T> completion, Work<T> work) {
        String id;
        try {
            id = pluginOf(caller);
        } catch (RuntimeException e) {
            completion.fail(error("%s", e.getMessage()));
            return;
        }
        runner.execute(() -> {
            T result;
            try {
                result = work.run(id);
            } catch (IOException | RuntimeException e) {
                completion.fail(error("router plugin call of %s failed: %s", id, e.getMessage()));
                return;
            }
            completion.success(result);
        });
    }

    static Map<String, Object> fillInBody(String routerUuid, String pluginId, long generation, RouterFillInSet set) {
        Map<String, Object> haproxy = new TreeMap<>();
        set.getHaproxy().forEach((key, h) -> {
            Map<String, Object> slots = new LinkedHashMap<>();
            slots.put("global", h.getGlobal());
            slots.put("defaults", h.getDefaults());
            slots.put("frontend", h.getFrontend());
            slots.put("backends", h.getBackends());
            slots.put("server", h.getServer());
            haproxy.put(key, slots);
        });
        List<Map<String, String>> jumps = new ArrayList<>();
        for (RouterFillInSet.FirewallJump j : set.getFirewallJumps()) {
            Map<String, String> jump = new LinkedHashMap<>();
            jump.put("position", j.position);
            jump.put("direction", j.direction);
            jump.put("nic", j.nic);
            jump.put("chain", j.chain);
            jump.put("family", j.family);
            jumps.add(jump);
        }
        Map<String, Object> firewall = new LinkedHashMap<>();
        firewall.put("chains", set.getFirewallChains());
        firewall.put("chains6", set.getFirewallChains6());
        firewall.put("jumps", jumps);
        Map<String, String> files = new TreeMap<>();
        set.getFiles().forEach((name, content) -> files.put(name, Base64.getEncoder().encodeToString(content)));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("routerUuid", routerUuid);
        body.put("pluginId", pluginId);
        body.put("generation", generation);
        body.put("complete", true);
        body.put("haproxy", haproxy);
        body.put("firewall", firewall);
        body.put("dnsmasq", set.getDnsmasq());
        body.put("files", files);
        return body;
    }

    private Void fillIns(String pluginId, List<String> routers, RouterFillInSet set) throws IOException {
        for (String router : routers) {
            Map<String, Object> body = fillInBody(router, pluginId, generation.incrementAndGet(), set);
            String json = JSONObjectUtil.toJsonString(body);
            body.put("files", "[" + set.getFiles().size() + " files]");
            JsonObject reply = new JsonParser().parse(posterFor(router).post("/pluginruntime/fillins", json,
                    JSONObjectUtil.toJsonString(body), RouterPluginChannel.COMMAND_TIMEOUT)).getAsJsonObject();
            if (!reply.has("success") || !reply.get("success").getAsBoolean()) {
                throw new IllegalStateException(String.format("router[uuid:%s] refused the fill-ins: %s", router,
                        reply.has("error") ? reply.get("error").getAsString() : ""));
            }
        }
        return null;
    }

    private void fillIns(Object caller, String routerUuid, RouterFillInSet set, boolean withPeer, Completion completion) {
        call(caller, new ReturnValueCompletion<Void>(completion) {
            @Override
            public void success(Void returnValue) {
                completion.success();
            }

            @Override
            public void fail(org.zstack.header.errorcode.ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        }, id -> fillIns(id, routers(routerUuid, withPeer), set == null ? new RouterFillInSet() : set));
    }

    @Override
    public void set(Object caller, String routerUuid, RouterFillInSet set, Completion completion) {
        fillIns(caller, routerUuid, set, false, completion);
    }

    @Override
    public void setWithPeer(Object caller, String routerUuid, RouterFillInSet set, Completion completion) {
        fillIns(caller, routerUuid, set, true, completion);
    }
}
