package org.zstack.longjob;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.header.Component;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.longjob.LongJob;
import org.zstack.header.longjob.LongJobFor;
import org.zstack.utils.BeanUtils;
import org.zstack.utils.ObjectUtils;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeMap;

import static org.zstack.core.Platform.operr;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

/**
 * Created by GuoYi on 11/14/17.
 */
public class LongJobFactoryImpl implements LongJobFactory, Component {
    private static final CLogger logger = Utils.getLogger(LongJobFactoryImpl.class);
    @Autowired
    private PluginLongJobs pluginJobs;

    /**
     * Key:LongJobName
     */
    private TreeMap<String, LongJob> allLongJob = new TreeMap<>();
    private TreeMap<String, String> fullJobName = new TreeMap<>();

    private Set<String> notSupportCancelJobType = new HashSet<>();
    private Set<String> notSupportSuspendJobType = new HashSet<>();
    private Set<String> notSupportResumeJobType = new HashSet<>();
    private Set<String> notSupportCleanJobType = new HashSet<>();

    @Override
    public LongJob getLongJob(String jobName) {
        LongJob job = allLongJob.get(jobName);
        if (job != null) {
            return ObjectUtils.newAndCopy(job, job.getClass());
        }
        job = pluginJobs.get(jobName);
        if (job == null) {
            throw new OperationFailureException(operr(ORG_ZSTACK_LONGJOB_10012, "%s has no corresponding longjob", jobName));
        }
        return job;
    }

    @Override
    public boolean start() {
        LongJob job = null;
        Set<Class<?>> longJobClasses = BeanUtils.reflections.getTypesAnnotatedWith(LongJobFor.class);
        for (Class it : longJobClasses) {
            LongJobFor at = (LongJobFor) it.getAnnotation(LongJobFor.class);
            try {
                job = (LongJob) it.newInstance();
            } catch (InstantiationException | IllegalAccessException e) {
                e.printStackTrace();
            }
            if (null == job) {
                logger.warn(String.format("[LongJob] class name [%s] but get LongJob instance is null ", at.getClass().getSimpleName()));
                continue;
            }
            logger.debug(String.format("[LongJob] collect class [%s]", job.getClass().getSimpleName()));

            String jobName = at.value().getSimpleName();

            LongJob old = allLongJob.get(jobName);
            if (old != null) {
                throw new CloudRuntimeException(String.format("[LongJob] duplicate LongJob[name: %s] and LongJob[name: %s] for %s",
                        it.getCanonicalName(), old.getClass().getCanonicalName(), jobName));
            }

            allLongJob.put(jobName, job);
            fullJobName.put(jobName, at.value().getName());

            checkBehaviorSupported(jobName, job);
        }
        return true;
    }

    @Override
    public boolean supportCancel(String jobName) {
        PluginLongJobs.Binding binding = pluginJobs.get(jobName);
        return binding == null ? allLongJob.containsKey(jobName) && !notSupportCancelJobType.contains(jobName)
                : binding.supports("cancel");
    }

    @Override
    public boolean supportSuspend(String jobName) {
        PluginLongJobs.Binding binding = pluginJobs.get(jobName);
        return binding == null ? allLongJob.containsKey(jobName) && !notSupportSuspendJobType.contains(jobName)
                : binding.supports("suspend");
    }

    @Override
    public boolean supportResume(String jobName) {
        PluginLongJobs.Binding binding = pluginJobs.get(jobName);
        return binding == null ? allLongJob.containsKey(jobName) && !notSupportResumeJobType.contains(jobName)
                : binding.supports("resume");
    }

    @Override
    public boolean supportClean(String jobName) {
        PluginLongJobs.Binding binding = pluginJobs.get(jobName);
        return binding == null ? allLongJob.containsKey(jobName) && !notSupportCleanJobType.contains(jobName)
                : binding.supports("clean");
    }

    private void checkBehaviorSupported(String jobName, LongJob job) {
        for (Method method : job.getClass().getMethods()) {
            if (method.getName().equals("cancel") && method.isDefault()) {
                notSupportCancelJobType.add(jobName);
            }

            if (method.getName().equals("suspend") && method.isDefault()) {
                notSupportSuspendJobType.add(jobName);
            }

            if (method.getName().equals("resume") && method.isDefault()) {
                notSupportResumeJobType.add(jobName);
            }

            if (method.getName().equals("clean") && method.isDefault()) {
                notSupportCleanJobType.add(jobName);
            }

        }
    }

    @Override
    public TreeMap<String, String> getFullJobName() {
        TreeMap<String, String> names = new TreeMap<>(fullJobName);
        pluginJobs.addNames(names);
        return names;
    }

    @Override
    public boolean stop() {
        allLongJob.clear();
        return true;
    }
}
