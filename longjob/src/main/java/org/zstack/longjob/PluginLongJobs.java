package org.zstack.longjob;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.plugin.FeaturePluginHookCalls;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.core.NoErrorCompletion;
import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.longjob.LongJob;
import org.zstack.header.longjob.LongJobFor;
import org.zstack.header.longjob.LongJobVO;
import org.zstack.header.message.APIEvent;
import org.zstack.header.message.APIMessage;

import java.lang.reflect.Modifier;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/** One snapshot for dispatch, API lookup and timeout selection. Only platform jobs use newAndCopy. */
public class PluginLongJobs {
    @Autowired
    ThreadFacade thdf;
    FeaturePluginHookCalls calls = new FeaturePluginHookCalls("LongJob");
    long boundMillis = TimeUnit.SECONDS.toMillis(30);
    private volatile Map<String, Binding> jobs = Collections.emptyMap();
    private long generation;

    Binding get(String name) {
        return jobs.get(name);
    }

    boolean isTask(String type) {
        return jobs.values().stream().anyMatch(b -> b.bean.getClass().toString().equals(type));
    }

    void addNames(Map<String, String> names) {
        jobs.forEach((name, binding) -> names.put(name, binding.api.getName()));
    }

    synchronized void register(LoadedFeaturePlugin plugin, Set<String> existing) {
        List<Class<?>> types = plugin.classesAnnotatedWith(LongJobFor.class);
        Map<String, LongJob> beans = plugin.getApplicationContext().getBeansOfType(LongJob.class);
        if (types.size() != beans.size()) {
            throw new IllegalArgumentException("each plugin @LongJobFor requires exactly one local LongJob bean");
        }
        if (types.isEmpty()) {
            return;
        }
        Map<String, Binding> next = new HashMap<>(jobs);
        for (LongJob bean : beans.values()) {
            Class<?> type = bean.getClass();
            if (!types.contains(type) || type.getClassLoader() != plugin.getClassLoader()) {
                throw new IllegalArgumentException("not a local @LongJobFor bean: " + type.getName());
            }
            Class<?> target = type.getAnnotation(LongJobFor.class).value();
            String name = target.getSimpleName();
            String prefix = "APIPlugin_" + plugin.getId().replace('-', '_') + "_";
            if (!APIMessage.class.isAssignableFrom(target) || Modifier.isAbstract(target.getModifiers())
                    || target.getClassLoader() != plugin.getClassLoader() || !plugin.getClasses().contains(target)
                    || target.getEnclosingClass() != null || name.length() > 255
                    || !name.startsWith(prefix) || !name.substring(prefix.length()).matches("[A-Z][a-zA-Z0-9]*Msg")
                    || existing.contains(name) || next.containsKey(name)) {
                throw new IllegalArgumentException("invalid or duplicate plugin long job API: " + target.getName());
            }
            next.put(name, new Binding(plugin, bean, target.asSubclass(APIMessage.class)));
        }
        jobs = next;
    }

    Set<String> names(LoadedFeaturePlugin plugin) {
        return jobs.values().stream().filter(b -> b.owner == plugin).map(b -> b.api.getSimpleName())
                .collect(Collectors.toSet());
    }

    synchronized Set<String> remove(LoadedFeaturePlugin plugin) {
        Set<String> removed = names(plugin);
        if (!removed.isEmpty()) {
            Map<String, Binding> next = new HashMap<>(jobs);
            next.keySet().removeAll(removed);
            jobs = next;
        }
        return removed;
    }

    final class Binding implements LongJob {
        final LoadedFeaturePlugin owner;
        final LongJob bean;
        final Class<? extends APIMessage> api;
        private final String key;
        private final Set<String> unsupported = new HashSet<>();

        Binding(LoadedFeaturePlugin owner, LongJob bean, Class<? extends APIMessage> api) {
            this.owner = owner;
            this.bean = bean;
            this.api = api;
            this.key = owner.getId() + "-" + api.getSimpleName() + "-" + ++generation;
            Arrays.stream(bean.getClass().getMethods()).filter(m -> m.isDefault())
                    .forEach(m -> unsupported.add(m.getName()));
        }

        boolean supports(String method) {
            return !unsupported.contains(method);
        }

        boolean current() {
            return get(api.getSimpleName()) == this;
        }

        // Bound only the call that starts work. The async operation may take hours.
        private <T> void invoke(String method, ReturnValueCompletion<T> target,
                                Consumer<ReturnValueCompletion<T>> action) {
            AtomicBoolean completed = new AtomicBoolean();
            ReturnValueCompletion<T> once = new ReturnValueCompletion<T>(target) {
                @Override
                public void success(T value) {
                    if (completed.compareAndSet(false, true) && current()) {
                        target.success(value);
                    }
                }

                @Override
                public void fail(ErrorCode error) {
                    if (completed.compareAndSet(false, true) && current()) {
                        target.fail(error);
                    }
                }
            };
            try {
                calls.call(thdf, owner.getId(), key, method, this::current, boundMillis, () -> {
                    action.accept(once);
                    return null;
                });
            } catch (OperationFailureException error) {
                once.fail(error.getErrorCode());
            }
        }

        @Override
        public void start(LongJobVO job, ReturnValueCompletion<APIEvent> completion) {
            invoke("start", completion, cb -> bean.start(job, cb));
        }

        @Override
        public void resume(LongJobVO job, ReturnValueCompletion<APIEvent> completion) {
            invoke("resume", completion, cb -> bean.resume(job, cb));
        }

        @Override
        public void cancel(LongJobVO job, ReturnValueCompletion<Boolean> completion) {
            invoke("cancel", completion, cb -> bean.cancel(job, cb));
        }

        @Override
        public void suspend(LongJobVO job, ReturnValueCompletion<Boolean> completion) {
            invoke("suspend", completion, cb -> bean.suspend(job, cb));
        }

        @Override
        public void clean(LongJobVO job, NoErrorCompletion completion) {
            invoke("clean", new ReturnValueCompletion<Void>(completion) {
                @Override
                public void success(Void unused) {
                    completion.done();
                }

                @Override
                public void fail(ErrorCode error) {
                    // The platform's cleanup path marks the interrupted job failed.
                    completion.done();
                }
            }, cb -> bean.clean(job, new NoErrorCompletion(cb) {
                @Override
                public void done() {
                    cb.success(null);
                }
            }));
        }
    }
}
