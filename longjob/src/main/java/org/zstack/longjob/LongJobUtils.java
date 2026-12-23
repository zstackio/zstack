package org.zstack.longjob;

import com.google.common.collect.Interner;
import com.google.common.collect.Interners;
import org.apache.logging.log4j.ThreadContext;
import org.springframework.beans.factory.annotation.Autowire;
import org.springframework.beans.factory.annotation.Configurable;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.zstack.core.Platform;
import org.zstack.core.db.Q;
import org.zstack.core.db.SQLBatchWithReturn;
import org.zstack.core.errorcode.GlobalErrorCodeI18nService;
import org.zstack.core.errorcode.LocaleUtils;
import org.zstack.core.progress.ProgressReportService;
import org.zstack.header.Constants;
import org.zstack.header.core.ExceptionSafe;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.ErrorCodeList;
import org.zstack.header.errorcode.JobResultError;
import org.zstack.header.errorcode.SysErrors;
import org.zstack.header.longjob.*;
import org.zstack.utils.Utils;
import org.zstack.utils.gson.JSONObjectUtil;
import org.zstack.utils.logging.CLogger;
import org.zstack.utils.string.ErrorCodeElaboration;

import javax.persistence.EntityManager;
import javax.persistence.LockModeType;
import javax.persistence.Tuple;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

import static org.zstack.core.Platform.err;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

@Configurable(preConstruction = true, autowire = Autowire.BY_TYPE)
public class LongJobUtils {
    private static final CLogger logger = Utils.getLogger(LongJobUtils.class);

    public static String succeeded = "Succeeded";

    /**
     * Opaque key for marking an error as recoverable in long job framework.
     * Business modules can set this flag to true in error code's opaque field
     * to indicate that the error is recoverable and the long job should be suspended
     * instead of failed, enabling automatic retry after service restart.
     *
     * Usage example:
     * <pre>
     * ErrorCode err = Platform.err(...);
     * err.putToOpaque(LongJobUtils.OPAQUE_KEY_LONG_JOB_RECOVERABLE, true);
     * </pre>
     */
    public static final String OPAQUE_KEY_LONG_JOB_RECOVERABLE = "longJobRecoverable";

    // of a feature plugin's error, and of the platform's for a plugin's hook that failed
    private static final String PLUGIN_ERROR_PREFIX = "ORG_ZSTACK_PLUGIN_";

    private static Interner<String> jobUuids = Interners.newWeakInterner();

    private static List<LongJobState> completedStates = Arrays.asList(LongJobState.Failed, LongJobState.Succeeded, LongJobState.Canceled);
    private static List<LongJobState> canceledStates = Arrays.asList(LongJobState.Canceled, LongJobState.Canceling);

    public static ErrorCode cancelErr(String longJobUuid) {
        return Platform.err(ORG_ZSTACK_LONGJOB_10013, LongJobErrors.CANCELED, "long job[uuid:%s] has been canceled", longJobUuid);
    }

    public static ErrorCode cancelErr(String longJobUuid, ErrorCode cause) {
        return err(ORG_ZSTACK_LONGJOB_10014, LongJobErrors.CANCELED, cause,
                "long job[uuid:%s] has been canceled", longJobUuid);
    }

    public static ErrorCode noncancelableErr(String error) {
        return err(ORG_ZSTACK_LONGJOB_10015, LongJobErrors.NONCANCELABLE, error);
    }

    public static ErrorCode noncancelableErr(String error, List<ErrorCode> causes) {
        ErrorCode err = noncancelableErr(error);
        if (err instanceof ErrorCodeList) {
            ((ErrorCodeList) err).setCauses(causes);
        }
        return err;
    }

    public static ErrorCode interruptedErr(String longJobUuid, ErrorCode cause) {
        return err(ORG_ZSTACK_LONGJOB_10016, LongJobErrors.INTERRUPTED, cause, "some error interrupt long job[uuid:%s]," +
                " analysis the cause to fix it and resume long job if you want to continue.", longJobUuid);
    }

    public static ErrorCode buildErrIfCanceled() {
        Tuple t = Q.New(LongJobVO.class).select(LongJobVO_.state, LongJobVO_.uuid)
                .eq(LongJobVO_.apiId, ThreadContext.get(Constants.THREAD_CONTEXT_API))
                .findTuple();

        return t == null || !canceledStates.contains(t.get(0, LongJobState.class)) ? null : cancelErr(t.get(1, String.class));
    }

    public static boolean jobCanceled(String longJobUuid) {
        LongJobState state = Q.New(LongJobVO.class).eq(LongJobVO_.uuid,longJobUuid).select(LongJobVO_.state).findValue();
        return canceledStates.contains(state);
    }

    public static boolean jobCanceled() {
        LongJobState state = Q.New(LongJobVO.class).select(LongJobVO_.state)
                .eq(LongJobVO_.apiId, ThreadContext.get(Constants.THREAD_CONTEXT_API))
                .findValue();
        return canceledStates.contains(state);
    }

    public static boolean jobCanceled(LongJobVO vo) {
        return canceledStates.contains(vo.getState());
    }

    static ErrorCode wrapDefaultError(LongJobVO job, ErrorCode err) {
        if (jobCanceled(job) && !err.isError(LongJobErrors.CANCELED)) {
            return cancelErr(job.getUuid(), err);
        } else {
            return err;
        }
    }

    /**
     * What a failed task keeps of its error. A page shows the message of it in the user's language, and without a message
     * the English detail. The caller of an API gets the text of a feature plugin's error translated; for the user of a
     * task it is kept in both languages, also when it is below an error of the platform. A cancelled task says only that.
     */
    static String failureResult(LongJobVO job, ErrorCode err, GlobalErrorCodeI18nService i18n) {
        ErrorCode error = wrapDefaultError(job, err);
        ErrorCode reason = error == null || error.isError(LongJobErrors.CANCELED) ? null : pluginError(error);
        if (reason == null) {
            return ErrorCode.getJobResult(error);
        }

        ErrorCodeElaboration message = new ErrorCodeElaboration();
        message.setMessage_cn(i18n.localizeErrorCodeDetails(reason, "zh_CN").getDetails());
        message.setMessage_en(i18n.localizeErrorCodeDetails(reason, LocaleUtils.DEFAULT_LOCALE).getDetails());
        JobResultError result = JobResultError.valueOf(error);
        result.setMessage(message);
        return JSONObjectUtil.toJsonString(result);
    }

    // the error itself, or the first of a feature plugin among its causes
    private static ErrorCode pluginError(ErrorCode error) {
        if (error == null || error.getGlobalErrorCode() != null && error.getGlobalErrorCode().startsWith(PLUGIN_ERROR_PREFIX)) {
            return error;
        }

        ErrorCode found = pluginError(error.getCause());
        if (found == null && error instanceof ErrorCodeList && ((ErrorCodeList) error).getCauses() != null) {
            found = ((ErrorCodeList) error).getCauses().stream().map(LongJobUtils::pluginError)
                    .filter(Objects::nonNull).findFirst().orElse(null);
        }
        return found;
    }

    public static LongJobVO setJobError(String uuid, ErrorCode error) {
        return updateByUuid(uuid, vo -> vo.setJobResult(failureResult(vo, error,
                Platform.getComponentLoader().getComponent(GlobalErrorCodeI18nService.class))));
    }

    public static LongJobVO setJobResult(String uuid, String result) {
        return updateByUuid(uuid, vo -> vo.setJobResult(result));
    }

    public static LongJobVO setJobResult(String uuid, Object result) {
        return updateByUuid(uuid, vo -> vo.setJobResult(JSONObjectUtil.toJsonString(result)));
    }

    public static boolean jobCompleted(LongJobVO vo) {
        return completedStates.contains(vo.getState());
    }

    static LongJobVO updateByUuid(String uuid, Consumer<LongJobVO> consumer) {
        return updateByUuid(uuid, null, consumer, null);
    }

    private static LongJobVO updateByUuid(String uuid, String expectedOwner,
                                          Consumer<LongJobVO> consumer, Consumer<LongJobVO> afterCommit) {
        final boolean[] jobCompleted = {false};
        LongJobVO job = new SQLBatchWithReturn<LongJobVO>() {
            @Override
            protected LongJobVO scripts() {
                LongJobVO job;
                if (expectedOwner == null) {
                    job = findByUuid(uuid, LongJobVO.class);
                } else {
                    EntityManager em = databaseFacade.getEntityManager();
                    job = em.find(LongJobVO.class, uuid, LockModeType.PESSIMISTIC_WRITE);
                    if (job == null) {
                        return null;
                    }
                    // A joined transaction may already have cached the row before takeover.
                    em.refresh(job, LockModeType.PESSIMISTIC_WRITE);
                    if (!expectedOwner.equals(job.getManagementNodeUuid()) || jobCompleted(job)) {
                        return null;
                    }
                }
                LongJobState originState = job.getState();
                consumer.accept(job);
                if (jobCompleted(job)) {
                    setExecuteTimeIfNeed(job);
                    jobCompleted[0] = true;
                }
                if (originState != job.getState()) {
                    logger.debug(String.format("change longjob [uuid:%s] state from %s to %s", uuid, originState, job.getState()));
                }
                merge(job);
                return job;
            }
        }.execute();
        if (job != null) {
            afterJobUpdate(expectedOwner != null, () -> {
                try {
                    if (afterCommit != null) {
                        afterCommit.accept(job);
                    }
                } finally {
                    if (jobCompleted[0]) {
                        cleanProgress(job);
                    }
                }
            });
        }
        return job;
    }

    // A plugin can complete synchronously inside its own transaction.
    static void afterJobUpdate(boolean pluginJob, Runnable action) {
        if (!pluginJob || !TransactionSynchronizationManager.isActualTransactionActive() ||
                !TransactionSynchronizationManager.isSynchronizationActive()) {
            action.run();
            return;
        }

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            // Detach the committed transaction so progress cleanup can open its own.
            @Transactional(propagation = Propagation.NOT_SUPPORTED)
            public void afterCommit() {
                action.run();
            }
        });
    }

    static LongJobVO updateByUuidIfOwned(String uuid, String expectedOwner, Consumer<LongJobVO> consumer,
                                         Consumer<LongJobVO> afterCommit) {
        if (expectedOwner == null || expectedOwner.isEmpty()) {
            return null;
        }
        return updateByUuid(uuid, expectedOwner, consumer, afterCommit);
    }

    static LongJobVO changeStateIfOwned(String uuid, String expectedOwner, LongJobStateEvent stateEvent, Consumer<LongJobVO> consumer) {
        synchronized (jobUuids.intern(uuid)) {
            return updateByUuidIfOwned(uuid, expectedOwner, it -> {
                it.setState(it.getState().nextState(stateEvent));
                consumer.accept(it);
            }, null);
        }
    }

    static LongJobVO changeState(String uuid, LongJobStateEvent stateEvent) {
        synchronized (jobUuids.intern(uuid)) {
            return updateByUuid(uuid, it -> it.setState(it.getState().nextState(stateEvent)));
        }
    }

    static LongJobVO changeState(String uuid, LongJobStateEvent stateEvent, Consumer<LongJobVO> consumer) {
        synchronized (jobUuids.intern(uuid)) {
            return updateByUuid(uuid, it -> {
                it.setState(it.getState().nextState(stateEvent));
                consumer.accept(it);
            });
        }
    }

    static LongJobStateEvent getEventOnError(ErrorCode errorCode) {
        if (errorCode.isError(SysErrors.MANAGEMENT_NODE_UNAVAILABLE_ERROR, LongJobErrors.INTERRUPTED)) {
            return LongJobStateEvent.suspend;
        } else if (errorCode.isError(LongJobErrors.CANCELED)) {
            return LongJobStateEvent.canceled;
        } else if (isRecoverableError(errorCode)) {
            return LongJobStateEvent.suspend;
        } else {
            return LongJobStateEvent.fail;
        }
    }

    /**
     * Check if an error is marked as recoverable in its opaque field.
     * Any business module can mark an error as recoverable by setting
     * {@link #OPAQUE_KEY_LONG_JOB_RECOVERABLE} to true in the error code's opaque field.
     * This allows the long job framework to automatically suspend instead of fail
     * for recoverable errors, enabling automatic retry after service restart.
     *
     * @param errorCode the error code to check, may be null
     * @return true if the error is marked as recoverable, false otherwise
     */
    private static boolean isRecoverableError(ErrorCode errorCode) {
        if (errorCode == null) {
            return false;
        }

        Object recoverable = errorCode.getFromOpaque(OPAQUE_KEY_LONG_JOB_RECOVERABLE);
        return recoverable instanceof Boolean && (Boolean) recoverable;
    }

    static void setExecuteTimeIfNeed(LongJobVO job) {
        if (job.getExecuteTime() == null) {
            long startTime = job.getCreateDate() == null ? System.currentTimeMillis() : job.getCreateDate().getTime();
            long time = (System.currentTimeMillis() - startTime) / 1000;
            job.setExecuteTime(Long.max(time, 1));
            logger.info(String.format("longjob [uuid:%s] set execute time:%d.", job.getUuid(), time));
        }
    }

    @ExceptionSafe
    private static void cleanProgress(LongJobVO job) {
        ProgressReportService progRpt = Platform.getComponentLoader().getComponent(ProgressReportService.class);
        progRpt.cleanTaskProgress(job.getApiId());
    }
}
