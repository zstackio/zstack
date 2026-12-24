package org.zstack.test.integration.longjob

import com.google.gson.Gson
import org.zstack.core.Platform
import org.zstack.core.cloudbus.CloudBus
import org.zstack.core.db.DatabaseFacade
import org.zstack.core.db.Q
import org.zstack.core.db.SQL
import org.zstack.header.image.APICreateDataVolumeTemplateFromVolumeMsg
import org.zstack.header.image.APIAddImageMsg
import org.zstack.header.image.ImageDeletionMsg
import org.zstack.header.longjob.LongJobConstants
import org.zstack.header.longjob.LongJobState
import org.zstack.header.longjob.LongJobVO
import org.zstack.header.longjob.LongJobVO_
import org.zstack.header.longjob.SubmitLongJobMsg
import org.zstack.header.message.Message
import org.zstack.header.message.MessageReply
import org.zstack.longjob.LongJobManager
import org.zstack.longjob.LongJobManagerImpl
import org.zstack.sdk.*
import org.zstack.test.integration.ZStackTest
import org.zstack.test.integration.storage.Env
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase

import javax.persistence.EntityManager
import java.sql.SQLNonTransientConnectionException

/**
 * Created by kayo on 2018/4/23.
 */
class LoadLongJobCase extends SubCase {
    EnvSpec env
    Gson gson
    VolumeInventory dataVolume
    BackupStorageInventory bs
    LongJobInventory jobInv
    LongJobManager longJobManager

    @Override
    void clean() {
        env.delete()
    }

    @Override
    void setup() {
        useSpring(ZStackTest.springSpec)
    }

    @Override
    void environment() {
        env = Env.localStorageOneVmEnv()
    }

    @Override
    void test() {
        env.create {
            gson = new Gson()
            longJobManager = bean(LongJobManager.class)
            testSubmitLongJobCase()
            testUserSuspendedJobIsNotResumedOnLoad()
            testLoadCancelingJob()
            testLoadWaitingJob()
            testJobGoesOnWhenTheConnectionIsLostWhileItIsClaimed()
            testUnexpectedErrorAtTheStartOfAJobIsLogged()
        }
    }

    static class ConnectionLostOnce implements DatabaseFacade {
        @Delegate
        DatabaseFacade dbf
        Closure before
        boolean lost

        @Override
        EntityManager getEntityManager() {
            if (!lost) {
                lost = true
                before()
                throw new SQLNonTransientConnectionException("connection lost")
            }
            return dbf.getEntityManager()
        }
    }

    // a job of its own: the one of the tests before may still end
    LongJobVO persistRunningJob(DatabaseFacade dbf) {
        APIAddImageMsg addImage = new APIAddImageMsg()
        addImage.setResourceUuid(Platform.getUuid())

        LongJobVO job = new LongJobVO()
        job.setUuid(Platform.getUuid())
        job.setName("add-image")
        job.setApiId(Platform.getUuid())
        job.setJobName(APIAddImageMsg.simpleName)
        job.setJobData(gson.toJson(addImage))
        job.setState(LongJobState.Running)
        job.setAccountUuid(currentEnvSpec.session.accountUuid)
        return dbf.persistAndRefresh(job)
    }

    // whether the claim was stored before the connection was lost or not, the job is resumed, and only once
    void testJobGoesOnWhenTheConnectionIsLostWhileItIsClaimed() {
        LongJobManagerImpl manager = longJobManager as LongJobManagerImpl
        DatabaseFacade dbf = manager.@dbf
        String node = Platform.getManagementServerId()

        int resumeCalls = 0
        env.message(ImageDeletionMsg.class) { ImageDeletionMsg msg, CloudBus bus ->
            resumeCalls++
            bus.reply(msg, new MessageReply())
        }

        for (boolean stored in [true, false]) {
            resumeCalls = 0
            String jobUuid = persistRunningJob(dbf).uuid

            manager.@dbf = new ConnectionLostOnce(dbf: dbf, before: {
                if (stored) {
                    // in a thread of its own, the transaction of the claim is rolled back
                    Thread.start {
                        SQL.New(LongJobVO.class).eq(LongJobVO_.uuid, jobUuid)
                                .set(LongJobVO_.managementNodeUuid, node)
                                .update()
                    }.join()
                }
            })
            try {
                longJobManager.loadLongJob()
            } finally {
                manager.@dbf = dbf
            }

            retryInSecs() {
                LongJobVO job = dbFindByUuid(jobUuid, LongJobVO.class)
                assert resumeCalls == 1
                assert job.state == LongJobState.Failed
                assert job.managementNodeUuid == node
            }
            SQL.New(LongJobVO.class).eq(LongJobVO_.uuid, jobUuid).delete()
        }

        env.cleanSimulatorAndMessageHandlers()
    }

    static class ListeningBus implements CloudBus {
        @Delegate
        CloudBus bus
        List<Throwable> logged = Collections.synchronizedList([])

        @Override
        void logExceptionWithMessageDump(Message msg, Throwable e) {
            logged.add(e)
            bus.logExceptionWithMessageDump(msg, e)
        }
    }

    void testUnexpectedErrorAtTheStartOfAJobIsLogged() {
        LongJobManagerImpl manager = longJobManager as LongJobManagerImpl
        LongJobVO job = persistRunningJob(manager.@dbf)
        CloudBus bus = manager.@bus
        ListeningBus listening = new ListeningBus(bus: bus)

        // submitted again, but without the uuid of the job to start
        SubmitLongJobMsg msg = new SubmitLongJobMsg()
        msg.setResourceUuid(job.uuid)
        msg.setJobName(job.jobName)
        msg.setAccountUuid(job.accountUuid)
        bus.makeLocalServiceId(msg, LongJobConstants.SERVICE_ID)

        manager.@bus = listening
        try {
            assert !bus.call(msg).success
        } finally {
            manager.@bus = bus
        }
        assert listening.logged.size() == 1
        assert listening.logged[0] instanceof NullPointerException
        SQL.New(LongJobVO.class).eq(LongJobVO_.uuid, job.uuid).delete()
    }

    void testUserSuspendedJobIsNotResumedOnLoad() {
        LongJobVO original = dbFindByUuid(jobInv.uuid, LongJobVO.class)
        APIAddImageMsg addImage = new APIAddImageMsg()
        addImage.setResourceUuid(Platform.getUuid())
        SQL.New(LongJobVO.class).eq(LongJobVO_.uuid, jobInv.uuid)
                .set(LongJobVO_.jobName, APIAddImageMsg.simpleName)
                .set(LongJobVO_.jobData, gson.toJson(addImage))
                .set(LongJobVO_.state, LongJobState.Running)
                .update()

        LongJobInventory suspended = suspendLongJob {
            uuid = jobInv.uuid
        } as LongJobInventory
        assert suspended.state == org.zstack.sdk.LongJobState.Suspended
        assert dbFindByUuid(jobInv.uuid, LongJobVO.class).state == LongJobState.Suspended

        int resumeCalls = 0
        env.message(ImageDeletionMsg.class) { ImageDeletionMsg msg, CloudBus bus ->
            resumeCalls++
            bus.reply(msg, new MessageReply())
        }

        SQL.New(LongJobVO.class).eq(LongJobVO_.uuid, jobInv.uuid)
                .set(LongJobVO_.managementNodeUuid, null)
                .update()
        longJobManager.loadLongJob()

        assert dbFindByUuid(jobInv.uuid, LongJobVO.class).state == LongJobState.Suspended
        assert resumeCalls == 0

        resumeLongJob {
            uuid = jobInv.uuid
        }
        retryInSecs() {
            assert resumeCalls == 1
            assert dbFindByUuid(jobInv.uuid, LongJobVO.class).state == LongJobState.Failed
        }

        SQL.New(LongJobVO.class).eq(LongJobVO_.uuid, jobInv.uuid)
                .set(LongJobVO_.state, LongJobState.Suspended)
                .set(LongJobVO_.managementNodeUuid, null)
                .update()
        longJobManager.loadLongJob()
        retryInSecs() {
            assert resumeCalls == 2
            assert dbFindByUuid(jobInv.uuid, LongJobVO.class).state == LongJobState.Failed
        }

        env.cleanSimulatorAndMessageHandlers()
        SQL.New(LongJobVO.class).eq(LongJobVO_.uuid, jobInv.uuid)
                .set(LongJobVO_.jobName, original.jobName)
                .set(LongJobVO_.jobData, original.jobData)
                .update()
    }

    void testSubmitLongJobCase() {
        bs = env.inventoryByName("sftp") as BackupStorageInventory
        def ps = env.inventoryByName("local") as PrimaryStorageInventory
        def disk = env.inventoryByName("diskOffering") as DiskOfferingInventory
        def kvm = env.inventoryByName("kvm") as KVMHostInventory

        dataVolume = createDataVolume {
            name = "1G"
            diskOfferingUuid = disk.uuid
            primaryStorageUuid = ps.uuid
            systemTags = Arrays.asList("localStorage::hostUuid::" + kvm.uuid)
        } as VolumeInventory

        // check jobName
        APICreateDataVolumeTemplateFromVolumeMsg msg = new APICreateDataVolumeTemplateFromVolumeMsg()
        msg.name = "data-volume"
        msg.volumeUuid = dataVolume.uuid
        msg.backupStorageUuids = [bs.uuid]

        jobInv = submitLongJob {
            jobName = msg.getClass().getSimpleName()
            jobData = gson.toJson(msg)
        } as LongJobInventory

        retryInSecs() {
            LongJobVO job = dbFindByUuid(jobInv.getUuid(), LongJobVO.class)
            assert job.state.toString() == LongJobState.Succeeded.toString()
        }

        SQL.New(LongJobVO.class)
                .set(LongJobVO_.state, LongJobState.Running)
                .update()

        SQL.New(LongJobVO.class)
                .set(LongJobVO_.managementNodeUuid, null)
                .update()

        longJobManager.loadLongJob()

        List<LongJobVO> vos = Q.New(LongJobVO.class).notNull(LongJobVO_.managementNodeUuid).list()

        assert vos.size() == 1

        for (LongJobVO vo : vos) {
            assert vo.getState() == LongJobState.Failed
        }
    }

    void testLoadCancelingJob() {
        SQL.New(LongJobVO.class).eq(LongJobVO_.uuid, jobInv.uuid)
                .set(LongJobVO_.managementNodeUuid, null)
                .set(LongJobVO_.state, LongJobState.Canceling)
                .update()

        longJobManager.loadLongJob()

        List<LongJobVO> vos = Q.New(LongJobVO.class).notNull(LongJobVO_.managementNodeUuid).list()

        assert vos.size() == 1

        for (LongJobVO vo : vos) {
            assert vo.getState() == LongJobState.Canceled
        }
    }

    void testLoadWaitingJob() {
        SQL.New(LongJobVO.class).eq(LongJobVO_.uuid, jobInv.uuid)
                .set(LongJobVO_.managementNodeUuid, null)
                .set(LongJobVO_.state, LongJobState.Waiting)
                .update()

        longJobManager.loadLongJob()

        List<LongJobVO> vos = Q.New(LongJobVO.class).notNull(LongJobVO_.managementNodeUuid).list()

        assert vos.size() == 1

        for (LongJobVO vo : vos) {
            assert vo.getState() == LongJobState.Running
        }
    }
}
