package org.zstack.header.vm

import org.zstack.header.vm.APIRegisterVmInstanceFromMetadataEvent

doc {
    title "从元数据注册虚拟机(RegisterVmInstanceFromMetadata)"

    category "虚拟机"

    desc """将主存储上的已有恢复盘注册为停止状态的虚拟机"""

    rest {
        request {
			url "POST /v1/vm-instances/from/metadata"
			url "POST /v1/vm-instances/metadata/register"

			header (Authorization: 'OAuth the-session-uuid')

            clz APIRegisterVmInstanceFromMetadataMsg.class

            desc """"""
            
			params {

				column {
					name "metadata"
					enclosedIn "params"
					desc "恢复点的内联 JSON 元数据。每块卷的 vo 必须包含同一目标主存储的 primaryStorageUuid 和该卷的最终 installPath。虚拟机区域取自主存储。"
					location "body"
					type "String"
					optional false
					since "5.7.10"
				}
				column {
					name "clusterUuid"
					enclosedIn "params"
					desc "集群UUID"
					location "body"
					type "String"
					optional false
					since "5.7.10"
				}
				column {
					name "hostUuid"
					enclosedIn "params"
					desc "目标物理机 UUID，本地存储需指定实际持盘主机"
					location "body"
					type "String"
					optional true
					since "5.7.10"
				}
				column {
					name "name"
					enclosedIn "params"
					desc "虚拟机名称"
					location "body"
					type "String"
					optional true
					since "5.7.10"
				}
				column {
					name "systemTags"
					enclosedIn ""
					desc "系统标签"
					location "body"
					type "List"
					optional true
					since "5.7.10"
				}
				column {
					name "userTags"
					enclosedIn ""
					desc "用户标签"
					location "body"
					type "List"
					optional true
					since "5.7.10"
				}
			}
        }

        response {
            clz APIRegisterVmInstanceFromMetadataEvent.class
        }
    }
}