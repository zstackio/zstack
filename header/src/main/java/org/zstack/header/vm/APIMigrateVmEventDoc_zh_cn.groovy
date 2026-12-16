package org.zstack.header.vm

import org.zstack.header.errorcode.ErrorCode

doc {

    title "云主机清单"

	field {
		name "success"
		desc ""
		type "boolean"
		since "0.6"
	}
    ref {
        name "error"
        path "org.zstack.header.vm.APIMigrateVmEvent.error"
        desc "错误码，若不为null，则表示操作失败, 操作成功时该字段为null", false
        type "ErrorCode"
        since "0.6"
        clz ErrorCode.class
    }
    ref {
        name "inventory"
        path "org.zstack.header.vm.APIMigrateVmEvent.inventory"
        desc "null"
        type "VmInstanceInventory"
        since "0.6"
        clz VmInstanceInventory.class
    }
	field {
		name "memoryMigrationMethod"
		desc "内存迁移方式：cold-page-direct（冷页直传）、source-direct-read（源端直读）或ordinary（普通迁移）；内存优化未参与选择时为空"
		type "String"
		since "5.7.10"
	}
	field {
		name "memoryMigrationFallbackReason"
		desc "未采用冷页直传的原因；采用冷页直传或内存优化未参与选择时为空"
		type "String"
		since "5.7.10"
	}
}
