package org.zstack.longjob;

import org.apache.logging.log4j.ThreadContext;
import org.apache.logging.log4j.util.Strings;
import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.Platform;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.cloudbus.CloudBusCallBack;
import org.zstack.core.cloudbus.ResourceDestinationMaker;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.config.GlobalConfigException;
import org.zstack.core.config.GlobalConfigValidatorExtensionPoint;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.db.EntityEvent;
import org.zstack.core.db.Q;
import org.zstack.core.db.SQLBatchWithReturn;
import org.zstack.core.defer.Defer;
import org.zstack.core.defer.Deferred;
import org.zstack.core.progress.ProgressReportService;
import org.zstack.core.thread.ChainTask;
import org.zstack.core.thread.SyncTaskChain;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.core.timeout.ApiTimeoutExtensionPoint;
import org.zstack.core.timeout.ApiTimeoutManager;
import org.zstack.header.AbstractService;
import org.zstack.header.Constants;
import org.zstack.header.core.*;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.SysErrors;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.longjob.*;
import org.zstack.header.managementnode.ManagementNodeChangeListener;
import org.zstack.header.managementnode.ManagementNodeInventory;
import org.zstack.header.managementnode.ManagementNodeReadyExtensionPoint;
import org.zstack.header.message.APIEvent;
import org.zstack.header.message.APIMessage;
import org.zstack.header.message.Message;
import org.zstack.header.message.MessageReply;
import org.zstack.tag.TagManager;
import org.zstack.utils.BeanUtils;
import org.zstack.utils.ThreadContextUtils;
import org.zstack.utils.Utils;
import org.zstack.utils.gson.JSONObjectUtil;
import org.zstack.utils.logging.CLogger;

import javax.persistence.Tuple;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.zstack.core.Platform.err;
import static org.zstack.core.db.DBSourceUtils.isDBConnected;
import static org.zstack.core.db.DBSourceUtils.waitDBConnected;
import static org.zstack.core.progress.ProgressReportService.reportProgress;
import static org.zstack.header.longjob.LongJobConstants.LongJobOperation;
import static org.zstack.longjob.LongJobUtils.*;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

/**
 * Created by GuoYi on 11/14/17.
 */
public class LongJobManagerImpl extends AbstractService implements LongJobManager, ManagementNodeReadyExtensionPoint
        , ManagementNodeChangeListener, ApiTimeoutExtensionPoint {
    private static final CLogger logger = Utils.getLogger(LongJobManagerImpl.class);

    @Autowired
    private CloudBus bus;
    @Autowired
    private DatabaseFacade dbf;
    @Autowired
    private ThreadFacade thdf;
    @Autowired
    private TagManager tagMgr;
    @Autowired
    private ProgressReportService progRpt;
    @Autowired
    protected ApiTimeoutManager timeoutMgr;
    @Autowired
    private PluginRegistry pluginRgty;
    private List<LongJobExtensionPoint> exts = new ArrayList<>();
    @Autowired
    private transient ResourceDestinationMaker destinationMaker;

    // we need a longjob factory to produce LongJob based on JobName
    @Autowired
    private LongJobFactory longJobFactory;

    private List<String> longJobClasses = new ArrayList<String>();
    private Map<String, Class<? extends APIMessage>> useApiTimeout = new HashMap<>();
    private Map<String, SafeConsumer<APIEvent>> longJobCallBacks = new ConcurrentHashMap<>();

    private void collectLongJobs() {
        Set<Class<?>> subs = BeanUtils.reflections.getTypesAnnotatedWith(LongJobFor.class);
        for (Class sub : subs) {
            UseApiTimeout timeout = (UseApiTimeout) sub.getAnnotation(UseApiTimeout.class);
            if (timeout != null) {
                useApiTimeout.put(sub.toString(), timeout.value());
            }

            longJobClasses.add(sub.toString());
        }
    }

    @Override
    public void handleMessage(Message msg) {
        if (msg instanceof APIMessage) {
            handleApiMessage((APIMessage) msg);
        } else {
            handleLocalMessage(msg);
        }
    }

    private void handleApiMessage(APIMessage msg) {
        if (msg instanceof APISubmitLongJobMsg) {
            handle((APISubmitLongJobMsg) msg);
        } else if (msg instanceof APICancelLongJobMsg) {
            handle((APICancelLongJobMsg) msg);
        } else if (msg instanceof APIDeleteLongJobMsg) {
            handle((APIDeleteLongJobMsg) msg);
        } else if (msg instanceof APIUpdateLongJobMsg) {
            handle((APIUpdateLongJobMsg) msg);
        } else if (msg instanceof APIRerunLongJobMsg) {
            handle((APIRerunLongJobMsg) msg);
        } else if (msg instanceof APIResumeLongJobMsg) {
            handle((APIResumeLongJobMsg) msg);
        } else if (msg instanceof APISuspendLongJobMsg) {
            handle((APISuspendLongJobMsg) msg);
        } else if (msg instanceof APICleanLongJobMsg) {
            handle((APICleanLongJobMsg) msg);
        } else {
            bus.dealWithUnknownMessage(msg);
        }
    }

    private void handleLocalMessage(Message msg) {
        if (msg instanceof SubmitLongJobMsg) {
            handle((SubmitLongJobMsg) msg);
        } else if (msg instanceof CancelLongJobMsg) {
            handle((CancelLongJobMsg) msg);
        } else if (msg instanceof ResumeLongJobMsg) {
            handle((ResumeLongJobMsg) msg);
        } else {
            bus.dealWithUnknownMessage(msg);
        }
    }

    private void handle(APIRerunLongJobMsg msg) {
        APIRerunLongJobEvent evt = new APIRerunLongJobEvent(msg.getId());
        SubmitLongJobMsg smsg = new SubmitLongJobMsg();
        LongJobVO job = dbf.findByUuid(msg.getUuid(), LongJobVO.class);
        smsg.setJobUuid(job.getUuid());
        smsg.setDescription(job.getDescription());
        smsg.setJobData(job.getJobData());
        smsg.setJobName(job.getJobName());
        smsg.setName(job.getName());
        smsg.setTargetResourceUuid(job.getTargetResourceUuid());
        smsg.setResourceUuid(job.getUuid());
        smsg.setSystemTags(msg.getSystemTags());
        smsg.setUserTags(msg.getUserTags());
        smsg.setAccountUuid(msg.getSession().getAccountUuid());
        bus.makeLocalServiceId(smsg, LongJobConstants.SERVICE_ID);
        bus.send(smsg, new CloudBusCallBack(msg) {
            @Override
            public void run(MessageReply rly) {
                SubmitLongJobReply reply = rly.castReply();
                evt.setInventory(reply.getInventory());
                bus.publish(evt);
            }
        });
    }

    private void handle(APIUpdateLongJobMsg msg) {
        thdf.chainSubmit(new ChainTask(msg) {
            @Override
            public String getSyncSignature() {
		return String.format("update-longjob-%s", msg.getUuid());
            }

            @Override
            public void run(SyncTaskChain chain) {
                APIUpdateLongJobEvent evt = new APIUpdateLongJobEvent(msg.getId());
                LongJobVO vo = dbf.findByUuid(msg.getUuid(), LongJobVO.class);

                boolean update = false;
                if (msg.getName() != null) {
                    vo.setName(msg.getName());
                    update = true;
                }
                if (msg.getDescription() != null) {
                    vo.setDescription(msg.getDescription());
                    update = true;
                }
                if (update) {
		    vo = dbf.updateAndRefresh(vo);
                }

                evt.setInventory(LongJobInventory.valueOf(vo));
                bus.publish(evt);
                chain.next();
            }

            @Override
            public String getName() {
                return String.format("update-longjob-%s", msg.getName());
            }
        });
    }
    

    private void handle(APIDeleteLongJobMsg msg) {
        thdf.chainSubmit(new ChainTask(msg) {
            @Override
            public String getSyncSignature() {
                return "longjob-" + msg.getUuid();
            }

            @Override
            public void run(SyncTaskChain chain) {
                final APIDeleteLongJobEvent evt = new APIDeleteLongJobEvent(msg.getId());
                LongJobVO vo = dbf.findByUuid(msg.getUuid(), LongJobVO.class);
                dbf.remove(vo);
                logger.info(String.format("longjob [uuid:%s, name:%s] has been deleted", vo.getUuid(), vo.getName()));
                bus.publish(evt);

                chain.next();
            }

            @Override
            public String getName() {
                return String.format("delete-longjob-%s", msg.getUuid());
            }
        });
    }

    private void handle(APICancelLongJobMsg msg) {
        thdf.chainSubmit(new ChainTask(msg) {
            @Override
            public String getSyncSignature() {
                return "longjob-" + msg.getUuid();
            }

            @Override
            public void run(SyncTaskChain chain) {
                final APICancelLongJobEvent evt = new APICancelLongJobEvent(msg.getId());
                cancelLongJob(msg.getUuid(), new Completion(chain) {
                    @Override
                    public void success() {
                        bus.publish(evt);
                        chain.next();
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        evt.setError(errorCode);
                        bus.publish(evt);
                        chain.next();
                    }
                });
            }

            @Override
            public String getName() {
                return String.format("cancel-longjob-%s", msg.getUuid());
            }
        });
    }

    private void handle(CancelLongJobMsg msg) {
        thdf.chainSubmit(new ChainTask(msg) {
            @Override
            public String getSyncSignature() {
                return "longjob-" + msg.getUuid();
            }

            @Override
            public void run(SyncTaskChain chain) {
                final CancelLongJobReply reply = new CancelLongJobReply();
                cancelLongJob(msg.getUuid(), new Completion(chain) {
                    @Override
                    public void success() {
                        bus.reply(msg, reply);
                        chain.next();
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        reply.setError(errorCode);
                        bus.reply(msg, reply);
                        chain.next();
                    }
                });
            }

            @Override
            public String getName() {
                return String.format("cancel-longjob-%s", msg.getUuid());
            }
        });
    }

    private void cancelLongJob(String uuid, Completion completion) {
        Tuple t = Q.New(LongJobVO.class).eq(LongJobVO_.uuid, uuid).select(LongJobVO_.state, LongJobVO_.jobName).findTuple();
        LongJobState originState = t.get(0, LongJobState.class);
        if (originState == LongJobState.Canceled) {
            logger.info(String.format("longjob [uuid:%s] has been canceled before", uuid));
            completion.success();
            return;
        }

        if (!longJobFactory.supportCancel(t.get(1, String.class))) {
            completion.fail(err(ORG_ZSTACK_LONGJOB_10000, LongJobErrors.NOT_SUPPORTED, "not supported"));
            return;
        }

        LongJobVO vo = changeState(uuid, LongJobStateEvent.canceling);
        LongJob job = longJobFactory.getLongJob(vo.getJobName());
        logger.info(String.format("longjob [uuid:%s, name:%s] has been marked canceling", vo.getUuid(), vo.getName()));

        job.cancel(vo, new ReturnValueCompletion<Boolean>(completion) {
            @Override
            public void success(Boolean cancelled) {
                boolean needClean = !cancelled && originState != LongJobState.Running && longJobFactory.supportClean(vo.getJobName());
                if (needClean) {
                    doCleanJob(vo, completion);
                    return;
                }

                if (cancelled || originState != LongJobState.Running) {
                    changeState(uuid, LongJobStateEvent.canceled);
                    logger.info(String.format("longjob [uuid:%s, name:%s] has been canceled", vo.getUuid(), vo.getName()));
                } else {
                    logger.debug(String.format("wait for canceling longjob [uuid:%s, name:%s] rollback", vo.getUuid(), vo.getName()));
                }
                completion.success();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                if (Q.New(LongJobVO.class).eq(LongJobVO_.uuid, vo.getUuid()).eq(LongJobVO_.state, LongJobState.Canceled).isExists()){
                    completion.success();
                    return;
                }

                logger.error(String.format("failed to cancel longjob [uuid:%s, name:%s]", vo.getUuid(), vo.getName()));
                completion.fail(errorCode);
            }
        });
    }

    private void handle(APICleanLongJobMsg msg) {
        thdf.chainSubmit(new ChainTask(msg) {
            @Override
            public String getSyncSignature() {
                return "longjob-" + msg.getUuid();
            }

            @Override
            public void run(SyncTaskChain chain) {
                final APICleanLongJobEvent evt = new APICleanLongJobEvent(msg.getId());
                LongJobVO vo = Q.New(LongJobVO.class).eq(LongJobVO_.uuid, msg.getUuid()).find();

                if (!longJobFactory.supportClean(vo.getJobName()) || vo.getState() != LongJobState.Canceling) {
                    evt.setError(err(ORG_ZSTACK_LONGJOB_10001, LongJobErrors.NOT_SUPPORTED, "not supported or state is not Canceling"));
                    bus.publish(evt);
                    chain.next();
                    return;
                }
                doCleanJob(vo, new Completion(chain) {
                    @Override
                    public void success() {
                        bus.publish(evt);
                        chain.next();
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        evt.setError(errorCode);
                        bus.publish(evt);
                        chain.next();
                    }
                });
            }

            @Override
            public String getName() {
                return String.format("clean-longjob-%s", msg.getUuid());
            }
        });
    }

    private void handle(APIResumeLongJobMsg msg) {
        thdf.chainSubmit(new ChainTask(msg) {
            @Override
            public String getSyncSignature() {
                return "longjob-" + msg.getUuid();
            }

            @Override
            public void run(SyncTaskChain chain) {
                final APIResumeLongJobEvent evt = new APIResumeLongJobEvent(msg.getId());
                resumeLongJob(msg.getUuid(), new ReturnValueCompletion<LongJobVO>(chain) {
                    @Override
                    public void success(LongJobVO vo) {
                        evt.setInventory(LongJobInventory.valueOf(vo));
                        bus.publish(evt);
                        chain.next();
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        evt.setError(errorCode);
                        bus.publish(evt);
                        chain.next();
                    }
                });
            }

            @Override
            public String getName() {
                return String.format("resume-longjob-%s", msg.getUuid());
            }
        });
    }

    private void handle(APISuspendLongJobMsg msg) {
        thdf.chainSubmit(new ChainTask(msg) {
            @Override
            public String getSyncSignature() {
                return "longjob-" + msg.getUuid();
            }

            @Override
            public void run(SyncTaskChain chain) {
                final APISuspendLongJobEvent evt = new APISuspendLongJobEvent(msg.getId());
                suspendLongJob(msg.getUuid(), new ReturnValueCompletion<LongJobVO>(chain) {
                    @Override
                    public void success(LongJobVO vo) {
                        evt.setInventory(LongJobInventory.valueOf(vo));
                        bus.publish(evt);
                        chain.next();
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        evt.setError(errorCode);
                        bus.publish(evt);
                        chain.next();
                    }
                });
            }

            @Override
            public String getName() {
                return String.format("suspend-longjob-%s", msg.getUuid());
            }
        });
    }

    private void suspendLongJob(String uuid, ReturnValueCompletion<LongJobVO> completion) {
        Tuple t = Q.New(LongJobVO.class).eq(LongJobVO_.uuid, uuid).select(LongJobVO_.state, LongJobVO_.jobName).findTuple();
        LongJobState currentState = t.get(0, LongJobState.class);
        String jobName = t.get(1, String.class);

        if (currentState == LongJobState.Suspended) {
            LongJobVO vo = updateByUuid(uuid, it -> it.setUserSuspended(true));
            completion.success(vo);
            return;
        }

        if (currentState != LongJobState.Running) {
            completion.fail(err(ORG_ZSTACK_LONGJOB_10002, LongJobErrors.NOT_SUPPORTED, "can only suspend running jobs, current state: %s", currentState));
            return;
        }

        if (!longJobFactory.supportSuspend(jobName)) {
            completion.fail(err(ORG_ZSTACK_LONGJOB_10002, LongJobErrors.NOT_SUPPORTED, "job type %s does not support suspend", jobName));
            return;
        }

        LongJobVO vo = dbf.findByUuid(uuid, LongJobVO.class);
        LongJob job = longJobFactory.getLongJob(vo.getJobName());

        job.suspend(vo, new ReturnValueCompletion<Boolean>(completion) {
            @Override
            public void success(Boolean suspended) {
                LongJobVO updatedVo = changeState(uuid, LongJobStateEvent.suspend, jobvo -> jobvo.setUserSuspended(true));
                logger.info(String.format("longjob [uuid:%s, name:%s] has been suspended", vo.getUuid(), vo.getName()));
                completion.success(updatedVo);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                logger.error(String.format("failed to suspend longjob [uuid:%s, name:%s]: %s", vo.getUuid(), vo.getName(), errorCode));
                completion.fail(errorCode);
            }
        });
    }

    private void handle(ResumeLongJobMsg msg) {
        thdf.chainSubmit(new ChainTask(msg) {
            @Override
            public String getSyncSignature() {
                return "longjob-" + msg.getUuid();
            }

            @Override
            public void run(SyncTaskChain chain) {
                final ResumeLongJobReply reply = new ResumeLongJobReply();
                resumeLongJob(msg.getUuid(), new ReturnValueCompletion<LongJobVO>(chain) {
                    @Override
                    public void success(LongJobVO vo) {
                        reply.setInventory(LongJobInventory.valueOf(vo));
                        bus.reply(msg, reply);
                        chain.next();
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        reply.setError(errorCode);
                        bus.reply(msg, reply);
                        chain.next();
                    }
                });
            }

            @Override
            public String getName() {
                return String.format("resume-longjob-%s", msg.getUuid());
            }
        });
    }

    private void resumeLongJob(String uuid, ReturnValueCompletion<LongJobVO> completion) {
        String jobName = Q.New(LongJobVO.class).select(LongJobVO_.jobName)
                .eq(LongJobVO_.uuid, uuid)
                .findValue();

        if (longJobFactory.supportResume(jobName)) {
            completion.success(doResumeJob(uuid, new NopeCompletion()));
        } else {
            completion.fail(err(ORG_ZSTACK_LONGJOB_10002, LongJobErrors.NOT_SUPPORTED, "not supported"));
        }
    }

    private void handle(APISubmitLongJobMsg msg) {
        APISubmitLongJobEvent evt = new APISubmitLongJobEvent(msg.getId());
        SubmitLongJobMsg smsg = SubmitLongJobMsg.valueOf(msg);
        bus.makeLocalServiceId(smsg, LongJobConstants.SERVICE_ID);
        bus.send(smsg, new CloudBusCallBack(msg) {
            @Override
            public void run(MessageReply rly) {
                if (rly.isSuccess()) {
                    SubmitLongJobReply reply = rly.castReply();
                    evt.setInventory(reply.getInventory());
                    evt.setNeedAudit(reply.isNeedAudit());
                } else {
                    evt.setError(rly.getError());
                }

                bus.publish(evt);
            }
        });
    }

    private void handle(SubmitLongJobMsg msg) {
        // create new LongJobVO or get old LongJobVO
        LongJobVO vo = null;
        if (msg.getResourceUuid() != null) {
            vo = dbf.findByUuid(msg.getResourceUuid(), LongJobVO.class);
        }

        if (vo != null) {
            // clean old progress data immediately before updating apiId,
            // otherwise rerun will show stale 100% progress from previous execution
            String oldApiId = vo.getApiId();
            if (oldApiId != null) {
                progRpt.deleteTaskProgress(oldApiId);
            }

            vo.setState(LongJobState.Waiting);
            vo.setExecuteTime(null);
            vo.setUserSuspended(false);
            vo.setManagementNodeUuid(Platform.getManagementServerId());
            Timestamp now = Timestamp.valueOf(LocalDateTime.now());
            vo.setCreateDate(now);
            vo.setLastOpDate(now);
            vo.setJobResult(null);
            vo = dbf.updateAndRefresh(vo);
            logger.info(String.format("longjob [uuid:%s, name:%s] has been re-submitted", vo.getUuid(), vo.getName()));
        } else {
            vo = new LongJobVO();
            if (msg.getResourceUuid() != null) {
                vo.setUuid(msg.getResourceUuid());
            } else {
                vo.setUuid(Platform.getUuid());
            }
            if (msg.getName() != null) {
                vo.setName(msg.getName());
            } else {
                vo.setName(msg.getJobName());
            }

            String apiId = ThreadContext.getImmutableContext().get(Constants.THREAD_CONTEXT_API) != null ?
                    ThreadContext.getImmutableContext().get(Constants.THREAD_CONTEXT_API) : msg.getJobRequestUuid();
            vo.setDescription(msg.getDescription());
            vo.setApiId(apiId);
            vo.setJobName(msg.getJobName());
            vo.setJobData(msg.getJobData());
            vo.setState(LongJobState.Waiting);
            vo.setTargetResourceUuid(msg.getTargetResourceUuid());
            vo.setManagementNodeUuid(Platform.getManagementServerId());
            vo.setAccountUuid(msg.getAccountUuid());
            Timestamp now = Timestamp.valueOf(LocalDateTime.now());
            vo.setCreateDate(now);
            vo.setLastOpDate(now);
            vo = dbf.persistAndRefresh(vo);
            msg.setJobUuid(vo.getUuid());
            tagMgr.createTags(msg.getSystemTags(), msg.getUserTags(), vo.getUuid(), LongJobVO.class.getSimpleName());
            logger.info(String.format("new longjob [uuid:%s, name:%s] has been created", vo.getUuid(), vo.getName()));
        }

        // wait in line
        thdf.chainSubmit(new ChainTask(msg) {
            @Override
            public String getSyncSignature() {
                return "longjob-" + msg.getJobUuid();
            }

            @Override
            public void run(SyncTaskChain chain) {
                SubmitLongJobReply reply = new SubmitLongJobReply();
                // launch the long job right now
                LongJobVO vo = doStartJob(msg.getJobUuid(), msg);

                reply.setInventory(LongJobInventory.valueOf(vo));
                if (longJobFactory.getLongJob(vo.getJobName()).getAuditType() != null) {
                    reply.setNeedAudit(true);
                }
                logger.info(String.format("longjob [uuid:%s, name:%s] has been started", vo.getUuid(), vo.getName()));
                bus.reply(msg, reply);

                chain.next();
            }

            @Override
            public String getName() {
                return String.format("submit-longjob-%s", msg.getJobUuid());
            }
        });
    }

    @Deferred
    private void doCleanJob(LongJobVO vo, Completion completion) {
        LongJob job = longJobFactory.getLongJob(vo.getJobName());

        Runnable cleanup = ThreadContextUtils.saveThreadContext();
        Defer.defer(cleanup);
        ThreadContext.put(Constants.THREAD_CONTEXT_API, vo.getApiId());
        ThreadContext.put(Constants.THREAD_CONTEXT_TASK_NAME, job.getClass().toString());

        logger.info(String.format("start to clean longjob [uuid:%s, name:%s]", vo.getUuid(), vo.getName()));
        job.clean(vo, new NoErrorCompletion(completion) {
            @Override
            public void done() {
                changeState(vo.getUuid(), LongJobStateEvent.fail);
                completion.success();
            }
        });
    }

    @Deferred
    private LongJobVO doResumeJob(String uuid, AsyncBackup async) {
        LongJobVO vo = changeState(uuid, LongJobStateEvent.resume, jobvo -> {
            jobvo.setManagementNodeUuid(Platform.getManagementServerId());
            jobvo.setUserSuspended(false);
        });
        LongJob job = longJobFactory.getLongJob(vo.getJobName());

        Runnable cleanup = ThreadContextUtils.saveThreadContext();
        Defer.defer(cleanup);
        ThreadContext.put(Constants.THREAD_CONTEXT_API, vo.getApiId());
        ThreadContext.put(Constants.THREAD_CONTEXT_TASK_NAME, job.getClass().toString());

        logger.info(String.format("start to resume longjob [uuid:%s, name:%s]", vo.getUuid(), vo.getName()));
        job.resume(vo, buildJobOverCompletion(job, vo, async));
        return vo;
    }

    @Deferred
    private LongJobVO doStartJob(String uuid, AsyncBackup async) {
        LongJobVO vo = changeState(uuid, LongJobStateEvent.start);
        LongJob job = longJobFactory.getLongJob(vo.getJobName());

        Runnable cleanup = ThreadContextUtils.saveThreadContext();
        Defer.defer(cleanup);
        ThreadContext.put(Constants.THREAD_CONTEXT_API, vo.getApiId());
        ThreadContext.put(Constants.THREAD_CONTEXT_TASK_NAME, job.getClass().toString());
        job.start(vo, buildJobOverCompletion(job, vo, async));
        return vo;
    }

    private ReturnValueCompletion<APIEvent> buildJobOverCompletion(LongJob job, LongJobVO vo, AsyncBackup async) {
        String longJobUuid = vo.getUuid();
        return new ReturnValueCompletion<APIEvent>(async) {
            @Override
            public void success(APIEvent evt) {
                reportProgress("100");

                // ZSTAC-82086: Re-read current state from DB to check if job was suspended
                // during download completion. Suspended state doesn't allow 'succeed' event,
                // which would cause CloudRuntimeException. Save the result but keep Suspended
                // state so user can resume/cancel.
                LongJobVO currentVo = dbf.findByUuid(longJobUuid, LongJobVO.class);
                if (currentVo != null && currentVo.getState() == LongJobState.Suspended) {
                    logger.info(String.format("longjob [uuid:%s, name:%s] completed but was suspended, saving result without state change",
                            currentVo.getUuid(), currentVo.getName()));
                    updateByUuid(longJobUuid, it -> {
                        if (evt != null) {
                            it.setJobResult(JSONObjectUtil.toJsonString(evt));
                        } else {
                            it.setJobResult(LongJobUtils.succeeded);
                        }
                    });
                    return;
                }

                changeState(longJobUuid, LongJobStateEvent.succeed, it -> {
                    if (!Strings.isEmpty(it.getJobResult())) {
                        it.setJobResult(it.getJobResult());
                    } else if (evt != null) {
                        it.setJobResult(JSONObjectUtil.toJsonString(evt));
                    } else {
                        it.setJobResult(LongJobUtils.succeeded);
                    }
                });

                if (evt != null) {
                    exts.forEach(ext -> ext.afterJobFinished(job, vo, evt));
                    runLongJobCallBack(vo, evt);
                } else {
                    exts.forEach(ext -> ext.afterJobFinished(job, vo));
                }

                logger.info(String.format("successfully run longjob [uuid:%s, name:%s]", vo.getUuid(), vo.getName()));
            }

            @Override
            public void fail(ErrorCode errorCode) {
                LongJobVO vo = changeState(longJobUuid, getEventOnError(errorCode), it -> {
                    if (Strings.isEmpty(it.getJobResult())) {
                        it.setJobResult(ErrorCode.getJobResult(wrapDefaultError(it, errorCode)));
                    }
                });

                if (vo.getState() == LongJobState.Suspended) {
                    logger.info(String.format("longjob [uuid:%s, name:%s] suspended for some reason. wait to resume.", vo.getUuid(), vo.getName()));
                    return;
                }

                APIEvent evt = new APIEvent(ThreadContext.get(Constants.THREAD_CONTEXT_API));
                evt.setError(errorCode);

                exts.forEach(ext -> ext.afterJobFailed(job, vo, evt));
                runLongJobCallBack(vo, evt);

                logger.info(String.format("failed to run longjob [uuid:%s, name:%s]", vo.getUuid(), vo.getName()));
            }
        };
    }

    private void runLongJobCallBack(LongJobVO vo, APIEvent evt) {
        Optional.ofNullable(longJobCallBacks.remove(vo.getApiId())).ifPresent(it -> {
            logger.debug(String.format("run callback for longjob [uuid:%s, name:%s]", vo.getUuid(), vo.getName()));
            it.safeAccept(evt);
        });
    }

    private void runLongJobCallBack(LongJobVO vo, ErrorCode err) {
        Optional.ofNullable(longJobCallBacks.remove(vo.getApiId())).ifPresent(it -> {
            APIEvent evt = new APIEvent(vo.getApiId());
            evt.setError(err);
            logger.debug(String.format("run callback for longjob [uuid:%s, name:%s]", vo.getUuid(), vo.getName()));
            it.safeAccept(evt);
        });
    }

    @Override
    public void submitLongJob(SubmitLongJobMsg msg, CloudBusCallBack submitCallBack, SafeConsumer<APIEvent> jobCallBack) {
        String apiId = Platform.getUuid();
        String originApiId = ThreadContext.get(Constants.THREAD_CONTEXT_API);

        ThreadContext.put(Constants.THREAD_CONTEXT_API, apiId);
        longJobCallBacks.put(apiId, jobCallBack);
        bus.makeLocalServiceId(msg, LongJobConstants.SERVICE_ID);
        bus.send(msg, new CloudBusCallBack(submitCallBack) {
            @Override
            public void run(MessageReply reply) {
                if (!reply.isSuccess()) {
                    longJobCallBacks.remove(apiId);
                }

                if (submitCallBack != null) {
                    submitCallBack.run(reply);
                }
            }
        });

        if (originApiId != null) {
            ThreadContext.put(Constants.THREAD_CONTEXT_API, originApiId);
        } else {
            ThreadContext.remove(Constants.THREAD_CONTEXT_API);
        }
    }

    @Override
    public String getId() {
        return bus.makeLocalServiceId(LongJobConstants.SERVICE_ID);
    }

    @Override
    public boolean start() {
        collectLongJobs();

        LongJobGlobalConfig.LONG_JOB_DEFAULT_TIMEOUT.installValidateExtension(new GlobalConfigValidatorExtensionPoint() {
            @Override
            public void validateGlobalConfig(String category, String name, String oldValue, String newValue) throws GlobalConfigException {
                long v = Long.parseLong(newValue);
                if (v < 10800) {
                    throw new GlobalConfigException("long job timeout must be larger than 10800s");
                }
            }
        });

        dbf.installEntityLifeCycleCallback(LongJobVO.class, EntityEvent.PRE_UPDATE, (evt, o) -> {
            LongJobVO job = (LongJobVO) o;
            if (job.getExecuteTime() == null && jobCompleted(job)) {
                setExecuteTimeIfNeed(job);
            }
        });

        populateExtensions();

        return true;
    }

    private void populateExtensions() {
        exts = pluginRgty.getExtensionList(LongJobExtensionPoint.class);
    }

    @Override
    public boolean stop() {
        return true;
    }

    @Override
    public void nodeJoin(ManagementNodeInventory inv) {

    }

    @Override
    public void nodeLeft(ManagementNodeInventory inv) {
        logger.debug(String.format("Management node[uuid:%s] left, node[uuid:%s] starts to take over longjobs", inv.getUuid(), Platform.getManagementServerId()));
        takeOverLongJob();
        resumeLocalSuspendLongJob();
    }

    @Override
    public void iAmDead(ManagementNodeInventory inv) {

    }

    @Override
    public void iJoin(ManagementNodeInventory inv) {
    }

    private void resumeLocalSuspendLongJob() {
        logger.debug("Starting to resume local suspend long jobs");
        List<String> uuids = readAgainAfterReconnect(() -> Q.New(LongJobVO.class)
                .select(LongJobVO_.uuid)
                .eq(LongJobVO_.managementNodeUuid, Platform.getManagementServerId())
                .eq(LongJobVO_.state, LongJobState.Suspended)
                .listValues());
        uuids.forEach(this::retryTakeOverLongJob);
    }

    private void takeOverLongJob() {
        logger.debug("Starting to take over long jobs");
        final int group = 1000;
        long amount = readAgainAfterReconnect(() -> dbf.count(LongJobVO.class));
        int times = (int) ((amount + group - 1)/group);
        int start = 0;
        for (int i = 0; i < times; i++) {
            final int first = start;
            List<String> uuids = readAgainAfterReconnect(() -> Q.New(LongJobVO.class)
                    .select(LongJobVO_.uuid)
                    .isNull(LongJobVO_.managementNodeUuid)
                    .notIn(LongJobVO_.state, LongJobState.finalStates)
                    .limit(group).start(first).listValues());
            for (String uuid : uuids) {
                if (destinationMaker.isManagedByUs(uuid)) {
                    retryTakeOverLongJob(uuid);
                }
            }
            start += group;
        }
    }

    // When a node leaves, the address of the database can move: the open connections break, a new one works at once.
    private static <T> T readAgainAfterReconnect(Supplier<T> read) {
        try {
            return read.get();
        } catch (RuntimeException e) {
            if (!waitDBConnected(5, 5)) {
                throw e;
            }
            return read.get();
        }
    }

    // Hibernate and Spring wrap the exception of the driver.
    private static boolean isConnectionLost(Throwable t) {
        for (Throwable cause = t; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLRecoverableException || cause instanceof SQLNonTransientConnectionException) {
                return true;
            }
        }
        return false;
    }

    private void retryTakeOverLongJob(String uuid) {
        try {
            takeOverLongJob(uuid);
        } catch (Throwable t) {
            if (!isConnectionLost(t) && isDBConnected()) {
                throw t;
            }

            if (!waitDBConnected(5, 5)) {
                throw t;
            }

            // what follows the claim may have been stored before the connection was lost
            LongJobVO now = dbf.findByUuid(uuid, LongJobVO.class);
            if (now != null && !LongJobState.finalStates.contains(now.getState())) {
                takeOverLongJob(uuid);
            }
        }
    }

    private void takeOverLongJob(String uuid) {
        doLoadLongJob(updateByUuid(uuid, it -> it.setManagementNodeUuid(Platform.getManagementServerId())));
    }

    @Override
    public void loadLongJob() {
        List<LongJobVO> managedByUsJobs = new SQLBatchWithReturn< List<LongJobVO>>() {
            @Override
            protected List<LongJobVO> scripts() {
                List<LongJobVO> vos = Q.New(LongJobVO.class).isNull(LongJobVO_.managementNodeUuid)
                        .notIn(LongJobVO_.state, LongJobState.finalStates)
                        .list();
                vos.removeIf(it -> !destinationMaker.isManagedByUs(it.getUuid()));
                vos.forEach(it -> {
                    it.setManagementNodeUuid(Platform.getManagementServerId());
                    merge(it);
                });

                return vos;
            }
        }.execute();

        managedByUsJobs.forEach(this::doLoadLongJob);
    }

    private void doLoadLongJob(LongJobVO vo) {
        doLoadLongJob(vo, null);
    }

    private void doLoadLongJob(LongJobVO vo, LongJobOperation operation) {
        if (vo.getState() == LongJobState.Suspended && vo.isUserSuspended()) {
            return;
        }

        if (operation == null) {
            operation = getLoadOperation(vo);
        }

        if (operation == LongJobOperation.Start) {
            doStartJob(vo.getUuid(), new NopeCompletion());
            return;
        }

        if (operation == LongJobOperation.Resume && longJobFactory.supportResume(vo.getJobName())) {
            doResumeJob(vo.getUuid(), new NopeCompletion());
            return;
        }

        if (!longJobFactory.supportClean(vo.getJobName())) {
            changeState(vo.getUuid(), LongJobStateEvent.fail);
            runLongJobCallBack(vo, err(ORG_ZSTACK_LONGJOB_10003, SysErrors.MANAGEMENT_NODE_UNAVAILABLE_ERROR,
                    "management node is unavailable"));
            return;
        }

        doCleanJob(vo, new Completion(null) {
            @Override
            public void success() {
                runLongJobCallBack(vo, err(ORG_ZSTACK_LONGJOB_10004, SysErrors.MANAGEMENT_NODE_UNAVAILABLE_ERROR,
                        "management node is unavailable"));
            }

            @Override
            public void fail(ErrorCode errorCode) {
                runLongJobCallBack(vo, err(ORG_ZSTACK_LONGJOB_10005, SysErrors.MANAGEMENT_NODE_UNAVAILABLE_ERROR,
                        "management node is unavailable"));
            }
        });
    }

    private LongJobOperation getLoadOperation(LongJobVO vo) {
        if (vo.getState() == LongJobState.Waiting) {
            return LongJobOperation.Start;
        } else if (vo.getState() == LongJobState.Running || vo.getState() == LongJobState.Suspended) {
            return LongJobOperation.Resume;
        } else if (vo.getState() == LongJobState.Canceling) {
            return LongJobOperation.Cancel;
        }
        return null;
    }

    @Override
    public void managementNodeReady() {
        logger.debug(String.format("Management node[uuid:%s] is ready, starts to load longjobs", Platform.getManagementServerId()));
        loadLongJob();
    }

    @Override
    public Long getApiTimeout() {
        String type = ThreadContext.get(Constants.THREAD_CONTEXT_TASK_NAME);
        if (type != null && longJobClasses.contains(type)) {
            Class<? extends APIMessage> batchJobFor = useApiTimeout.get(type);
            if (batchJobFor != null) {
                return getMessageTimeout(batchJobFor);
            }

            // default input unit is second should be changed to millis
            return TimeUnit.SECONDS.toMillis(LongJobGlobalConfig.LONG_JOB_DEFAULT_TIMEOUT.value(Long.class));
        }

        return null;
    }

    private long getMessageTimeout(Class<? extends APIMessage> clz) {
        try {
            return timeoutMgr.getMessageTimeout(clz.newInstance());
        } catch (InstantiationException | IllegalAccessException e) {
            throw new CloudRuntimeException(e);
        }
    }
}
