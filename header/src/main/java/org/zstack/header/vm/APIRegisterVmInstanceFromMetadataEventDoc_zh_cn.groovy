package org.zstack.header.vm


import org.zstack.header.errorcode.ErrorCode

doc {

	title "从元数据注册虚拟机返回"

	ref {
		name "inventory"
		path "org.zstack.header.vm.APIRegisterVmInstanceFromMetadataEvent.inventory"
		desc "虚拟机详情"
		type "VmInstanceInventory"
		since "5.7.10"
		clz VmInstanceInventory.class
	}
	field {
		name "success"
		desc "操作是否成功"
		type "boolean"
		since "5.7.10"
	}
	ref {
		name "error"
		path "org.zstack.header.vm.APIRegisterVmInstanceFromMetadataEvent.error"
		desc "错误码，若不为null，则表示操作失败, 操作成功时该字段为null"
		type "ErrorCode"
		since "5.7.10"
		clz ErrorCode.class
	}
}
