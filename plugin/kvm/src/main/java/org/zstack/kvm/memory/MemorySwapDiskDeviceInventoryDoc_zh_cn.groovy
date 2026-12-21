package org.zstack.kvm.memory

doc {
    title "交换盘或候选盘"
    field { name "id"; desc "候选盘ID，用于PrepareHostMemorySwapDisk；交换盘本身没有此字段。"; type "String"; since "5.7.10" }
    field { name "device"; desc "设备路径。"; type "String"; since "5.7.10" }
    field { name "byIdPath"; desc "带序列号的/dev/disk/by-id路径。"; type "String"; since "5.7.10" }
    field { name "model"; desc "型号。"; type "String"; since "5.7.10" }
    field { name "serial"; desc "序列号。"; type "String"; since "5.7.10" }
    field { name "wwn"; desc "WWN。"; type "String"; since "5.7.10" }
    field { name "size"; desc "容量，字节。"; type "Long"; since "5.7.10" }
    field { name "state"; desc "Available：可作为交换盘；NeedsOverwriteConfirmation：盘上有数据，确认覆盖后可用；Ineligible：不可用，见reasons；Preparing：正在准备；Active：正在作为交换盘使用；Fault：交换盘有问题，见reasons。"; type "String"; since "5.7.10" }
    field { name "reasons"; desc "原因代码，例如NOT_LOCAL_NVME_DEVICE、SYSTEM_OR_MOUNTED_DEVICE、ZRAM_WRITEBACK_BACKEND、CAPACITY_BELOW_MINIMUM、SWAP_DISK_NOT_FOUND、SWAP_DISK_IO_ERROR、DATA_FOUND_AT_DISK_START（盘起始10MiB有非零数据，例如曾作为ZRAM转存盘，确认覆盖后可用）。"; type "List"; since "5.7.10" }
    field { name "swapUuid"; desc "交换签名UUID，仅交换盘有。"; type "String"; since "5.7.10" }
    field { name "usedSize"; desc "已换出到交换盘的数据量，字节，仅启用中的交换盘有。"; type "Long"; since "5.7.10" }
    field { name "tuningState"; desc "物理机保护配置是否生效，仅启用中的交换盘有。Applied：已生效；NotApplied：未全部生效，见tuningReasons。"; type "String"; since "5.7.10" }
    field { name "tuningReasons"; desc "未生效的配置项，格式为原因代码:配置项，例如SWAP_TUNING_CHANGED:min_free_kbytes表示该项已被管理员改动，平台不覆盖。"; type "List"; since "5.7.10" }
}
