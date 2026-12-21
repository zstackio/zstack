package org.zstack.kvm.memory

import org.zstack.header.errorcode.ErrorCode

doc {
    title "批量交换盘查询响应"

    field {
        name "success"
        desc "API调用是否成功。"
        type "boolean"
        since "5.7.10"
    }
    ref {
        name "error"
        path "org.zstack.kvm.memory.APIGetMemorySwapDisksReply.error"
        desc "错误码，若不为null，则表示操作失败，操作成功时该字段为null。", false
        type "ErrorCode"
        since "5.7.10"
        clz ErrorCode.class
    }
    ref {
        name "inventories"
        path "org.zstack.kvm.memory.APIGetMemorySwapDisksReply.inventories"
        desc "查询成功的物理机的交换盘及候选盘，按物理机UUID排序，容量单位为字节。"
        type "List"
        since "5.7.10"
        clz MemorySwapDiskInventory.class
    }
    ref {
        name "hostErrors"
        path "org.zstack.kvm.memory.APIGetMemorySwapDisksReply.hostErrors"
        desc "查询失败的物理机UUID及其错误码，例如物理机未连接、Agent超时、API超时前未返回或返回内容无效；该字段非空不表示整个API失败。"
        type "Map"
        since "5.7.10"
        clz ErrorCode.class
    }
}
