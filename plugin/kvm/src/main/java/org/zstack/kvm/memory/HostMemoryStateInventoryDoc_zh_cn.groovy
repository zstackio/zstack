package org.zstack.kvm.memory

import java.sql.Timestamp

doc {
    title "物理机内存优化状态"
    field { name "hostUuid"; desc "物理机UUID。"; type "String"; since "5.7.0" }
    field { name "status"; desc "配置下发状态：Applied（已生效）、Applying（已下发待返回）、Converging（等待条件或重发中）或Failed（连续失败或被拒绝，reason为原因码）；它不表示内存压缩池是否正在回收。"; type "String"; since "5.7.0" }
    field { name "featureState"; desc "内存同页合并、内存压缩或磁盘交换的总体状态：Active、Disabled、Paused、Drained、Unknown或Unsupported；观测过期时为Unknown。配置为启用且回收后端为磁盘交换的物理机，不因内存压缩池已排空而显示Drained：交换盘在用或内存同页合并开启时为Active，否则为Disabled；管理员暂停或排空后仍为Paused或Drained。内存压缩自身的压缩池和回收状态见zramState。"; type "String"; since "5.7.0" }
    field { name "zramState"; desc "内存压缩池与回收的状态，不表示内存同页合并状态：Active（正在回收）、Inactive（压缩池在但未回收）、Preparing（压缩池未建好）、Paused、Drained、Disabled（配置关闭）、Unsupported、Failed或Unknown（无观测或服务未运行）。Failed不是运行实况，表示平台最近一次向该物理机下发配置失败（与status为Failed一致）；其余取值为运行实况。非Active时原因见reason。"; type "String"; since "5.7.0" }
    field { name "reason"; desc "阻塞或失败原因；物理机不能运行内存压缩时为ZRAM_UNSUPPORTED: 原因码（如HOST_PSI_UNAVAILABLE），与内存压缩开关是否打开无关；磁盘转存盘无法确认（如已被拔出）时为内存优化服务给出的原因码（如BACKEND_IDENTITY_NOT_CONFIRMED）。"; type "String"; since "5.7.0" }
    field { name "allowedActions"; desc "当前可执行的操作，前端据此显示按钮。"; type "List"; since "5.7.0" }
    field { name "activeJobUuid"; desc "正在该物理机上执行的内存优化长任务UUID；没有时为空。"; type "String"; since "5.7.0" }
    field { name "swapDirectCapability"; desc "冷页直传能力，取自最近一次有效观测：sourceRead（能否源端直读）、targetInstall（能否作为目的端直接装入）、sourceReasonCode/targetReasonCode/reasonCode（不具备时的原因码）、backend（回收后端 zram 或 swap）、protocol（直传协议版本）。观测过期、物理机代理未上报时为空，表示未知。不可作为查询条件。"; type "LinkedHashMap"; since "5.7.10" }
    field { name "lastObservedAt"; desc "最近一次观测时间，Unix epoch毫秒。"; type "Long"; since "5.7.0" }
    field { name "createDate"; desc "创建时间"; type "Timestamp"; since "5.7.0" }
    field { name "lastOpDate"; desc "最后一次修改时间"; type "Timestamp"; since "5.7.0" }
}
