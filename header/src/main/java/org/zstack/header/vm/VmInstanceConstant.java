package org.zstack.header.vm;

import org.zstack.header.configuration.PythonClass;

@PythonClass
public interface VmInstanceConstant {
    String SERVICE_ID = "vmInstance";
    String SECURE_BOOT_SERVICE_ID = "secureBoot";
    String ACTION_CATEGORY = "instance";
    @PythonClass
    String USER_VM_TYPE = "UserVm";
    String APPLIANCE_VM_TYPE = "ApplianceVm";
    Integer VM_MONITOR_NUMBER = 1;

    // System limit
    int MAXIMUM_CDROM_NUMBER = 3;
    int MAXIMUM_NIC_DNS_NUMBER = 3;

    String KVM_HYPERVISOR_TYPE = "KVM";
    String XDRAGON_HYPERVISOR_TYPE = "xdragon";

    String VIRTUAL_NIC_TYPE = "VNIC";
    String ZNS_NIC_MODE_DPDK = "dpdk";
    String ZNS_NIC_MODE_KERNEL = "kernel";

    String VM_SYNC_SIGNATURE_PREFIX = "Vm-";

    String L2_TF_VSWITCH_TYPE = "TfL2Network";
    String TF_VIRTUAL_NIC_TYPE = "TFVNIC";

    String SHUTDOWN_DETAIL_BY_HOST = "by host";
    String SHUTDOWN_DETAIL_BY_GUEST = "by guest";
    String SHUTDOWN_DETAIL_FINISHED = "finished";

    enum Params {
        VmInstanceSpec,
        AttachingVolumeInventory,
        AttachedDataVolumeInventories,
        DestPrimaryStorageInventoryForAttachingVolume,
        AttachNicInventory,
        AbnormalLifeCycleStruct,
        DeletionPolicy,
        AttachingIsoInventory,
        DetachingIsoUuid,
        ReleaseNicAfterDetachNic,
        VmNicInventory,
        L3NetworkInventory,
        UsedIPInventory,
        vmInventory,
        vmInstanceUuid,
        VmAllocateNicFlow_ips,
        VmAllocateNicFlow_nics,
        VmAllocateNicFlow_allowDuplicatedAddress,
        VmAllocateNicFlow_nicNetworkInfo,
        ApplianceVmSyncHaConfig_applianceVm,
        ApplianceVmSyncHaConfig_haUuid,
        AllocatedUrlForAttachingVolume,

        VmInstanceUuid,
        RequestedSecurityGroupUuids,
        InheritedSecurityGroupUuids,
    }

    enum VmOperation {
        NewCreate,
        Start,
        Stop,
        Pause,
        Resume,
        Reboot,
        Destroy,
        Migrate,
        MigrateVolume,
        AttachVolume,
        AttachNic,
        ChangeNicNetwork,
        ChangeNicIp,
        DetachNic,
        ChangeNicState,
        AttachIso,
        DetachIso,
        Expunge,
        ChangeImage,
        ChangePassword,
        SetBootMode,
        Update,
        SetConsolePassword,
        SetVmQga
    }

    String USER_VM_REGEX_PASSWORD = "[\\da-zA-Z-`=\\\\\\[\\];',./~!@#$%^&*()_+|{}:\"<>?]{1,}";

    enum Capability {
        LiveMigration,
        VolumeMigration,
        Reimage,
        MemorySnapshot
    }

    String EMPTY_CDROM = "empty";
    String NONE_CDROM = "none";

    String MEMORY_ACCESS_MODE_SHARED = "shared";
    String MEMORY_ACCESS_MODE_PRIVATE = "private";

    Long VM_NIC_QOS_MIN = 8000L;
    Long VM_NIC_QOS_MAX = 30000000000L;
}
