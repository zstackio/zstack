package org.zstack.kvm.memory

import org.zstack.header.errorcode.ErrorCode
import org.zstack.header.longjob.LongJobInventory

doc {

	title "释放磁盘转存设备的长任务"

	field {
		name "success"
		desc "请求是否已作为长任务提交；磁盘转存设备是否释放完成见长任务结果"
		type "boolean"
		since "5.7.10"
	}
	ref {
		name "error"
		path "org.zstack.kvm.memory.APIReleaseHostMemoryWritebackBackendEvent.error"
		desc "错误码，若不为null，则表示操作失败, 操作成功时该字段为null",false
		type "ErrorCode"
		since "5.7.10"
		clz ErrorCode.class
	}
	ref {
		name "inventory"
		path "org.zstack.kvm.memory.APIReleaseHostMemoryWritebackBackendEvent.inventory"
		desc "长任务信息"
		type "LongJobInventory"
		since "5.7.10"
		clz LongJobInventory.class
	}
}
