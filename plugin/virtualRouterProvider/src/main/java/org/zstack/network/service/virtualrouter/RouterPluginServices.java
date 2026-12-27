package org.zstack.network.service.virtualrouter;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.beans.factory.InjectionPoint;
import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.plugin.FeaturePlugins;
import org.zstack.header.core.Completion;
import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.plugin.contract.RouterFillInSet;
import org.zstack.header.plugin.contract.RouterFillIns;
import org.zstack.header.plugin.contract.RouterPluginCommands;
import org.zstack.utils.gson.JSONObjectUtil;

import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

import static org.zstack.core.Platform.operr;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_PLUGIN_SDK_10003;

/**
 * The platform's RouterPluginCommands and RouterFillIns. Each feature plugin bean that autowires them gets an instance
 * of its own, bound at injection to the plugin whose class loader defined the bean's class; no argument names the
 * plugin. A call reaches the router at its management IP over the native command channel without blocking a thread.
 */
public class RouterPluginServices implements RouterPluginCommands, RouterFillIns {
    @Autowired
    private RouterPluginDirectory directory;

    private final String pluginId;

    RouterPluginServices(String pluginId) {
        if (!RouterPluginChannel.validId(pluginId)) {
            throw new IllegalArgumentException("Invalid plugin id");
        }
        this.pluginId = pluginId;
    }

    /**
     * The factory of the prototype bean: the instance for the feature plugin whose class declares the injected field,
     * method or constructor. Anything else gets none: Spring then has no such bean for a platform bean that asks for
     * the services, and leaves it out for one that takes every bean by type, as each new AnsibleRunner does.
     */
    public static RouterPluginServices boundTo(InjectionPoint point) {
        String id = FeaturePlugins.pluginIdOf(point.getMember().getDeclaringClass());
        return id == null ? null : new RouterPluginServices(id);
    }

    String pluginId() {
        return pluginId;
    }

    // overridden by tests, which make errors without the platform's error facade
    ErrorCode codedError(String globalErrorCode, String fmt, Object... args) {
        return operr(globalErrorCode, fmt, args);
    }

    private ErrorCode error(String fmt, Object... args) {
        return codedError(ORG_ZSTACK_PLUGIN_SDK_10003, "%s", String.format(fmt, args));
    }

    RouterPluginChannel.AsyncPoster posterFor(String routerUuid) {
        String ip = directory.managementIp(routerUuid, pluginId);
        if (ip == null) {
            return (path, body, logBody, timeout, completion) -> completion.fail(
                    error("router[uuid:%s] is not a running, connected router with plugins", routerUuid));
        }
        return directory.asyncPoster(ip);
    }

    String peerOf(String routerUuid) {
        return directory.peerOf(routerUuid);
    }

    long generation(String routerUuid) {
        return directory.nextFillInGeneration(routerUuid);
    }

    Map<String, String> reported(String routerUuid, String digest) {
        return directory.reportedFillIns(routerUuid, pluginId, digest);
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

    private static String detailsOf(ErrorCode error) {
        if (error == null) {
            return "";
        }
        return error.getDetails() != null ? error.getDetails() : String.valueOf(error.getDescription());
    }

    /**
     * Sends to every router at once and answers once all have answered: the answers by router, or a failure that names
     * the outcome on each router, so an HA pair out of step is visible.
     */
    private void each(List<String> routers, BiConsumer<String, ReturnValueCompletion<String>> send,
                      ReturnValueCompletion<Map<String, String>> done) {
        Map<String, String> answers = Collections.synchronizedMap(new LinkedHashMap<>());
        Map<String, String> failures = Collections.synchronizedMap(new LinkedHashMap<>());
        AtomicInteger left = new AtomicInteger(routers.size());
        Runnable finish = () -> {
            if (left.decrementAndGet() != 0) {
                return;
            }
            if (failures.isEmpty()) {
                Map<String, String> ordered = new LinkedHashMap<>();
                routers.forEach(r -> ordered.put(r, answers.get(r)));
                done.success(ordered);
                return;
            }
            List<String> outcomes = new ArrayList<>();
            for (String r : routers) {
                outcomes.add(failures.containsKey(r) ? String.format("router[uuid:%s] failed: %s", r, failures.get(r))
                        : String.format("router[uuid:%s] succeeded", r));
            }
            done.fail(error("router plugin call of %s failed: %s", pluginId, String.join("; ", outcomes)));
        };
        for (String router : routers) {
            try {
                send.accept(router, new ReturnValueCompletion<String>(done) {
                    @Override
                    public void success(String answer) {
                        answers.put(router, answer);
                        finish.run();
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        failures.put(router, detailsOf(errorCode));
                        finish.run();
                    }
                });
            } catch (RuntimeException e) {
                failures.put(router, String.valueOf(e.getMessage()));
                finish.run();
            }
        }
    }

    private void command(String router, String operation, String json, ReturnValueCompletion<String> completion) {
        String path = RouterPluginChannel.commandPath(pluginId, operation, json);
        posterFor(router).post(path, json, json, RouterPluginChannel.COMMAND_TIMEOUT, new ReturnValueCompletion<String>(completion) {
            @Override
            public void success(String reply) {
                String answer;
                try {
                    answer = RouterPluginChannel.commandAnswer(reply);
                } catch (RuntimeException e) {
                    completion.fail(error("%s", e.getMessage()));
                    return;
                }
                completion.success(answer);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    @Override
    public void post(String routerUuid, String operation, String json, ReturnValueCompletion<String> completion) {
        each(Collections.singletonList(routerUuid), (r, c) -> command(r, operation, json, c),
                new ReturnValueCompletion<Map<String, String>>(completion) {
                    @Override
                    public void success(Map<String, String> answers) {
                        completion.success(answers.get(routerUuid));
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        completion.fail(errorCode);
                    }
                });
    }

    @Override
    public void postWithPeer(String routerUuid, String operation, String json,
                             ReturnValueCompletion<Map<String, String>> completion) {
        List<String> routers;
        try {
            routers = routers(routerUuid, true);
        } catch (RuntimeException e) {
            completion.fail(error("router plugin call of %s failed: %s", pluginId, e.getMessage()));
            return;
        }
        each(routers, (r, c) -> command(r, operation, json, c), completion);
    }

    private static Map<String, Object> fillInBody(String routerUuid, String pluginId, RouterFillInSet set) {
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
        body.put("complete", true);
        body.put("haproxy", haproxy);
        body.put("firewall", firewall);
        body.put("dnsmasq", set.getDnsmasq());
        body.put("files", files);
        return body;
    }

    private void answer(String refusal, ReturnValueCompletion<String> completion) {
        if (refusal == null) {
            completion.success("");
        } else {
            completion.fail(error("the router refused the fill-ins: %s", refusal));
        }
    }

    private void fillIn(String router, RouterFillInSet set, ReturnValueCompletion<String> completion) {
        Map<String, Object> body = fillInBody(router, pluginId, set);
        // the router stores this name of the content with the set and reports it
        String digest = DigestUtils.sha256Hex(JSONObjectUtil.toJsonString(body));
        Map<String, String> report = reported(router, digest);
        if (report != null) {
            answer(report.get("fillInRefusal"), completion);
            return;
        }
        body.put("digest", digest);
        // the generation comes from the database, so a set through either management node is newer than the last
        body.put("generation", generation(router));
        String json = JSONObjectUtil.toJsonString(body);
        body.put("files", "[" + set.getFiles().size() + " files]");
        posterFor(router).post("/pluginruntime/fillins", json, JSONObjectUtil.toJsonString(body),
                RouterPluginChannel.COMMAND_TIMEOUT, new ReturnValueCompletion<String>(completion) {
                    @Override
                    public void success(String answer) {
                        JsonObject reply;
                        try {
                            reply = new JsonParser().parse(answer).getAsJsonObject();
                        } catch (RuntimeException e) {
                            completion.fail(error("invalid router answer"));
                            return;
                        }
                        boolean refused = !reply.has("success") || !reply.get("success").getAsBoolean();
                        answer(!refused ? null : reply.has("error") && !reply.get("error").isJsonNull()
                                ? reply.get("error").getAsString() : "", completion);
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        completion.fail(errorCode);
                    }
                });
    }

    private void fillIns(String routerUuid, RouterFillInSet set, boolean withPeer, Completion completion) {
        RouterFillInSet complete = set == null ? new RouterFillInSet() : set;
        List<String> routers;
        try {
            routers = routers(routerUuid, withPeer);
        } catch (RuntimeException e) {
            completion.fail(error("router plugin call of %s failed: %s", pluginId, e.getMessage()));
            return;
        }
        each(routers, (r, c) -> fillIn(r, complete, c), new ReturnValueCompletion<Map<String, String>>(completion) {
            @Override
            public void success(Map<String, String> answers) {
                completion.success();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    @Override
    public void set(String routerUuid, RouterFillInSet set, Completion completion) {
        fillIns(routerUuid, set, false, completion);
    }

    @Override
    public void setWithPeer(String routerUuid, RouterFillInSet set, Completion completion) {
        fillIns(routerUuid, set, true, completion);
    }
}
