package org.zstack.compute.vm;

import org.zstack.core.db.GLock;
import org.zstack.core.db.Q;
import org.zstack.core.defer.Defer;
import org.zstack.core.defer.Deferred;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.message.Message;
import org.zstack.header.vm.VmInstanceVO;
import org.zstack.header.vm.VmInstanceVO_;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import static org.zstack.core.Platform.operr;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_COMPUTE_VM_10375;

/**
 * Writes the name of a vm so that only one of several requests at the same moment gets it, while the global setting
 * vm.uniqueVmName is on. Looking for the name and writing it happen under one database lock, which all management nodes
 * share: two requests that both looked before either wrote would both find the name free. While the setting is off the
 * write runs at once, with no lock and no lookup.
 */
class UniqueVmNameGuard {
    private static final CLogger logger = Utils.getLogger(UniqueVmNameGuard.class);

    // one lock for all names: the database takes "VM1" and "vm1" for the same name, a lock per name would not
    private static final String LOCK = "unique-vm-name";
    private static final long LOCK_TIMEOUT_SECONDS = 60;
    private static final String NAME_CHECKED_HEADER = "unique-vm-name-checked";

    static final UniqueVmNameGuard instance = new UniqueVmNameGuard(LOCK_TIMEOUT_SECONDS);

    private final long timeoutSeconds;
    // GLock waits for another thread of this node without a limit, so they queue here first; none of them holds a
    // database connection while it waits
    private final ReentrantLock queue = new ReentrantLock(true);

    UniqueVmNameGuard(long timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }

    /**
     * Marks a create request whose name was checked when it came in: the write checks it again. The other ways to a new
     * vm (clone, restore from a backup, auto scaling group, appliance and so on) have no check and are not marked.
     */
    static void markNameChecked(Message msg) {
        msg.putHeaderEntry(NAME_CHECKED_HEADER, true);
    }

    static boolean isNameChecked(Message msg) {
        return Boolean.TRUE.equals(msg.getHeaderEntry(NAME_CHECKED_HEADER));
    }

    /**
     * @param name  null if the write sets no name that has to be unique
     * @param taken the error if another vm has the name
     * @param write writes the name, committed when it returns
     */
    @Deferred
    <T> T write(String vmUuid, String name, Supplier<ErrorCode> taken, Supplier<T> write) {
        if (name == null || !isEnabled()) {
            return write.get();
        }

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        try {
            if (!queue.tryLock(timeoutSeconds, TimeUnit.SECONDS)) {
                throw busy(name);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw busy(name);
        }
        Defer.defer(queue::unlock);

        Runnable release;
        try {
            release = lockDatabase(Math.max(1, TimeUnit.NANOSECONDS.toSeconds(deadline - System.nanoTime())));
        } catch (CloudRuntimeException e) {
            logger.warn(String.format("cannot lock the vm names to check the name[%s]", name), e);
            throw busy(name);
        }
        Defer.defer(release);

        if (isTaken(name, vmUuid)) {
            throw new OperationFailureException(taken.get());
        }
        return write.get();
    }

    private OperationFailureException busy(String name) {
        return new OperationFailureException(error(ORG_ZSTACK_COMPUTE_VM_10375,
                "cannot check whether a vm with the name [%s] already exists: the lock of the vm names was not free within %s seconds, please try again later",
                name, timeoutSeconds));
    }

    // the methods below are overridden by tests, which have no database and no error facade

    boolean isEnabled() {
        return VmGlobalConfig.UNIQUE_VM_NAME.value(Boolean.class);
    }

    boolean isTaken(String name, String exceptVmUuid) {
        return Q.New(VmInstanceVO.class).eq(VmInstanceVO_.name, name).notEq(VmInstanceVO_.uuid, exceptVmUuid).isExists();
    }

    // returns what releases the lock
    Runnable lockDatabase(long seconds) {
        GLock lock = new GLock(LOCK, seconds);
        lock.lock();
        return lock::unlock;
    }

    ErrorCode error(String globalErrorCode, String fmt, Object... args) {
        return operr(globalErrorCode, fmt, args);
    }
}
